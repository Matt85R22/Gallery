package org.fossify.gallery.extensions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import com.radzivon.bartoshyk.avif.coder.Coder
import org.fossify.gallery.databases.VaultThumbsDatabase
import org.fossify.gallery.interfaces.VaultThumbDao
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX
import org.fossify.gallery.helpers.VaultManager
import org.fossify.gallery.models.VaultThumb
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Grid tiles for vault media are served by OUR OWN thumbnail cache (vault_thumbs.db, a
// single SQLite file with lookup by key): on a hit the tile costs nothing; on a miss we
// download the original through the SAF provider (throttled by one shared semaphore),
// decode it downscaled (software path for HEIF/AVIF via avif-coder: the Main10 heic coming
// out of older libheif builds are rejected by the system decoder) and store the tile as a
// WEBP blob.
//
// We deliberately do NOT ask the provider for thumbnails anymore: Cryptomator generates
// them with the system decoder (fails on those same heic) and serializes generation behind
// its metadata lock, so requests hang in "being made" and starve full-size reads.
//
// Opt-in is encoded in the model itself: fake paths (/vault/...) are intercepted here, while
// everything else (including the viewer, which pre-resolves to content uris and gets full
// resolution from the standard pipeline) keeps Glide untouched.

const val VAULT_WARMUP_MAX_ITEMS = 300

private const val WEBP_QUALITY = 75
private const val MAX_TILE_ENTRIES = 5000
private const val MAX_TILE_BYTES = 300L * 1024 * 1024
private const val EVICT_CHECK_EVERY = 64
private const val WARMUP_ITEM_PAUSE_MS = 150L

private val vaultGlideRegistered = AtomicBoolean(false)

// max original downloads (and warm-up generations) in flight. 4, not 12: every tile is a
// full original download now, and saturating the cloud link starves the provider listings
// the scans depend on (they answer empty under pressure and albums looked deleted)
private val vaultTileSemaphore = java.util.concurrent.Semaphore(4)
private val insertsSinceEvict = AtomicInteger(0)

// bump makes the running warm-up pass bail out as soon as it notices (folder changed)
private val warmupGeneration = AtomicInteger(0)

fun ensureVaultGlideLoaderRegistered(context: Context) {
    if (vaultGlideRegistered.compareAndSet(false, true)) {
        try {
            Glide.get(context.applicationContext).registry.prepend(
                String::class.java,
                Bitmap::class.java,
                VaultTileLoaderFactory(context.applicationContext)
            )
            Log.d("VaultDbg", "vault tile loader registered")
        } catch (e: Exception) {
            Log.d("VaultDbg", "loader registration FAILED", e)
            vaultGlideRegistered.set(false)
        }
    }
}

// tile sizes vary per scroll/layout; bucket so the same tile does not decode once per pixel
private fun tileKey(path: String, sizePx: Int): String {
    val bucket = ((sizePx + 127) / 128) * 128
    return "v2:$path:$bucket"
}

private fun resolveVaultUri(appContext: Context, path: String): Uri? =
    VaultManager(appContext).uriForPath(path)

private fun compressWebp(bitmap: Bitmap): ByteArray {
    val out = ByteArrayOutputStream()
    val format =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    bitmap.compress(format, WEBP_QUALITY, out)
    return out.toByteArray()
}

private fun decodeSampledBytes(bytes: ByteArray, targetPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        return null
    }
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
        sample *= 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

sealed class TileOutcome {
    class Ready(val bitmap: Bitmap) : TileOutcome()
    class Failed(val fetchError: Boolean) : TileOutcome()  // fetchError = network/uri, worth retrying
}

// one tile: db lookup, else download + downscaled decode + store. Caller holds no permits.
private fun ensureVaultTile(appContext: Context, path: String, sizePx: Int, allowFetch: Boolean): TileOutcome {
    val dao = VaultThumbsDatabase.getInstance(appContext).vaultThumbDao()
    val key = tileKey(path, sizePx)
    try {
        dao.getByKey(key)?.let { cached ->
            BitmapFactory.decodeByteArray(cached.blob, 0, cached.blob.size)?.let { bitmap ->
                dao.touch(key, System.currentTimeMillis())
                return TileOutcome.Ready(bitmap)
            }
        }
    } catch (e: Exception) {
        Log.d("VaultDbg", "tile db read failed $path: ${e.message}")
    }
    if (!allowFetch) {
        return TileOutcome.Failed(fetchError = true)
    }

    var acquired = false
    try {
        acquired = vaultTileSemaphore.tryAcquire(30, TimeUnit.SECONDS)
        if (!acquired) {
            return TileOutcome.Failed(fetchError = true)
        }
        val uri = resolveVaultUri(appContext, path)
            ?: return TileOutcome.Failed(fetchError = true)
        val bytes = try {
            appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            Log.d("VaultDbg", "tile fetch FAILED $path: ${e.message}")
            return TileOutcome.Failed(fetchError = true)
        }
        if (bytes == null || bytes.size < 12) {
            return TileOutcome.Failed(fetchError = true)
        }
        val bucket = ((sizePx + 127) / 128) * 128
        val coder = Coder()
        val bitmap = try {
            if (coder.isHeif(bytes) || coder.isAvif(bytes)) {
                coder.decodeSampled(bytes, bucket, bucket)
            } else {
                decodeSampledBytes(bytes, bucket)
            }
        } catch (e: Exception) {
            Log.d("VaultDbg", "tile decode FAILED $path: ${e.message}")
            null
        } ?: return TileOutcome.Failed(fetchError = false)

        val blob = compressWebp(bitmap)
        try {
            dao.insert(VaultThumb(key, blob, blob.size, System.currentTimeMillis()))
            if (insertsSinceEvict.incrementAndGet() >= EVICT_CHECK_EVERY) {
                insertsSinceEvict.set(0)
                evictOldest(dao)
            }
        } catch (e: Exception) {
            Log.d("VaultDbg", "tile db write failed $path: ${e.message}")
        }
        Log.d("VaultDbg", "tile generated ${bucket}px ${blob.size / 1024}KB ${bytes.size / 1024}KB src $path")
        return TileOutcome.Ready(bitmap)
    } catch (e: InterruptedException) {
        return TileOutcome.Failed(fetchError = true)
    } finally {
        if (acquired) {
            vaultTileSemaphore.release()
        }
    }
}

private fun evictOldest(dao: VaultThumbDao) {
    try {
        while (dao.getCount() > MAX_TILE_ENTRIES || dao.getTotalBytes() > MAX_TILE_BYTES) {
            dao.deleteOldest(500)
        }
    } catch (e: Exception) {
    }
}

// Background pass while reading a SMALL vault album: fill the tile cache ahead of scrolling.
// Min priority, paced, gives up the moment another folder becomes current (generation).
fun warmVaultThumbnails(context: Context, paths: List<String>, sizePx: Int) {
    if (paths.isEmpty() || paths.size > VAULT_WARMUP_MAX_ITEMS) {
        return
    }
    val appContext = context.applicationContext
    ensureVaultGlideLoaderRegistered(appContext)
    val generation = warmupGeneration.incrementAndGet()
    Thread {
        var warmed = 0
        for (path in paths) {
            if (warmupGeneration.get() != generation) {
                Log.d("VaultDbg", "warmup aborted after $warmed/${paths.size} items")
                return@Thread
            }
            val outcome = ensureVaultTile(appContext, path, sizePx, allowFetch = true)
            if (outcome is TileOutcome.Ready) {
                warmed++
            }
            try {
                Thread.sleep(WARMUP_ITEM_PAUSE_MS)
            } catch (e: InterruptedException) {
                return@Thread
            }
        }
        Log.d("VaultDbg", "warmup finished: $warmed/${paths.size} tiles ready")
    }.apply {
        name = "vault-warmup"
        priority = Thread.MIN_PRIORITY
        isDaemon = true
    }.start()
}

private class VaultTileLoaderFactory(val appContext: Context) : ModelLoaderFactory<String, Bitmap> {
    override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<String, Bitmap> {
        return VaultTileLoader(appContext)
    }

    override fun teardown() {}
}

private class VaultTileLoader(val appContext: Context) : ModelLoader<String, Bitmap> {

    override fun handles(model: String): Boolean {
        return model.startsWith(VAULT_PATH_PREFIX)
    }

    override fun buildLoadData(
        model: String,
        width: Int,
        height: Int,
        options: Options
    ): ModelLoader.LoadData<Bitmap> {
        val bucket = ((maxOf(width, height).coerceIn(64, 1024) + 127) / 128) * 128
        return ModelLoader.LoadData(
            ObjectKey(tileKey(model, bucket)),
            VaultTileFetcher(appContext, model, bucket)
        )
    }
}

private class VaultTileFetcher(
    val appContext: Context,
    val path: String,
    val tilePx: Int
) : DataFetcher<Bitmap> {

    @Volatile
    private var cancelled = false

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        when (val outcome = ensureVaultTile(appContext, path, tilePx, allowFetch = true)) {
            is TileOutcome.Ready -> callback.onDataReady(outcome.bitmap)
            is TileOutcome.Failed -> {
                callback.onLoadFailed(IllegalStateException("vault tile failed $path"))
                if (outcome.fetchError) {
                    // transient (locked provider, network, semaphore timeout): rebind the
                    // visible grid in a moment instead of leaving a permanent triangle
                    VaultManager.scheduleThumbRetry()
                }
            }
        }
    }

    override fun cleanup() {}

    override fun cancel() {
        cancelled = true
    }

    override fun getDataClass() = Bitmap::class.java

    override fun getDataSource() = DataSource.REMOTE
}
