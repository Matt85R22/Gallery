package org.fossify.gallery.extensions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import org.fossify.commons.extensions.isRawFast
import org.fossify.commons.extensions.isVideoFast
import org.fossify.gallery.databases.VaultThumbsDatabase
import org.fossify.gallery.interfaces.VaultThumbDao
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX
import org.fossify.gallery.helpers.VaultManager
import org.fossify.gallery.models.VaultThumb
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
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
// Auto-preview rules (per Matt, for both folder covers and in-album tiles): videos are
// never downloaded just for a tile, RAW files cannot be decoded anyway, and originals over
// VaultManager.MAX_AUTO_PREVIEW_BYTES keep the black placeholder. Opening the detail is an
// explicit request: the viewer streams the original as always, and generateVaultTileNow()
// fills the tile so the grid shows it from then on.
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

// one tile per path (no size bucket): folder covers, album grids and the tap-generated
// preview all share a single blob; Glide scales it to the view. 512px covers a 3-4 column
// grid on a phone; the detail viewer never uses this (it streams the original).
private const val VAULT_TILE_PX = 512

private val vaultGlideRegistered = AtomicBoolean(false)

// max original downloads (and warm-up generations) in flight. 12 per Matt: with the fake-
// empty listings now non-destructive (single-flight walks, no delete-on-empty), saturating
// the cloud link only costs a tile retry, not lost albums. Raise scanActive guard if the
// first cold pass starts showing retry churn again.
private val vaultTileSemaphore = java.util.concurrent.Semaphore(12)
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

private fun tileKey(path: String): String = "v3:$path"

private fun resolveVaultUri(appContext: Context, path: String): Uri? =
    VaultManager(appContext).uriForPath(path)

// videos and RAW never become tiles at all: playback streams videos explicitly, and RAW
// cannot be decoded by BitmapFactory. Heavy originals keep the black placeholder until the
// detail is opened — a tap forces past the size rule only (force=true).
private fun isUndecodableAsTile(path: String): Boolean = path.isVideoFast() || path.isRawFast()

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
private fun ensureVaultTile(appContext: Context, path: String, allowFetch: Boolean, force: Boolean = false): TileOutcome {
    if (VaultManager(appContext).anyVaultLocked()) {
        return TileOutcome.Failed(fetchError = true)   // locked provider: no point trying, nor spamming Glide
    }
    val dao = VaultThumbsDatabase.getInstance(appContext).vaultThumbDao()
    val key = tileKey(path)
    try {
        dao.getByKey(key)?.let { cached ->
            BitmapFactory.decodeByteArray(cached.blob, 0, cached.blob.size)?.let { bitmap ->
                dao.touch(key, System.currentTimeMillis())
                return TileOutcome.Ready(bitmap)
            }
            Log.d("VaultDbg", "tile blob undecodable, regenerating $path")
        }
    } catch (e: Exception) {
        Log.d("VaultDbg", "tile db read failed $path: ${e.message}")
    }
    // after the db lookup, so a tap-generated preview always shows even when it breaks the rules
    if (isUndecodableAsTile(path)) {
        Log.d("VaultDbg", "tile skip RAW/undecodable $path")
        return TileOutcome.Failed(fetchError = false)
    }
    // a cover chosen by the user always renders, even beyond the auto-preview size cap
    val forceFetch = force || VaultManager(appContext).isCustomAlbumCover(path)
    if (!forceFetch) {
        val size = VaultManager(appContext).sizeForPath(path)
        if (size != null && size > VaultManager.MAX_AUTO_PREVIEW_BYTES) {
            Log.d("VaultDbg", "tile skip BIG size=$size $path")
            return TileOutcome.Failed(fetchError = false)
        }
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
        var bytes = try {
            appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {            if (e is java.io.FileNotFoundException) {
                // slice12 self-heal: a persisted document id can go stale (node deleted and
                // recreated, vault re-added). Forget the id, re-list the parent to re-resolve
                // it, retry the open once before giving up.
                Log.d("VaultDbg", "ENOENT on $path, healing via parent re-list")
                val vaultManager = VaultManager(appContext)
                vaultManager.invalidateDocId(path)
                val parent = path.substringBeforeLast('/', "")
                if (parent.isNotEmpty()) {
                    vaultManager.listChildren(parent, null)
                    try {
                        resolveVaultUri(appContext, path)?.let { retryUri ->
                            appContext.contentResolver.openInputStream(retryUri)?.use { it.readBytes() }
                        }
                    } catch (e2: Exception) {
                        null
                    }
                } else {
                    null
                }
            } else {
                Log.d("VaultDbg", "tile fetch FAILED $path: ${e.message}")
                null
            }
        }
        if (bytes == null || bytes.size < 12) {
            return TileOutcome.Failed(fetchError = true)
        }
        val coder = Coder()
        var firstError: Exception? = null
        var bitmap: Bitmap? = try {
            if (coder.isHeif(bytes) || coder.isAvif(bytes)) {
                coder.decodeSampled(bytes, VAULT_TILE_PX, VAULT_TILE_PX)
            } else {
                decodeSampledBytes(bytes, VAULT_TILE_PX)
            }
        } catch (e: Exception) {
            firstError = e
            null
        }
        if (bitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // software coder rejects some color tags (e.g. HEIC with Bt470Bg matrix
            // coefficients): the platform decoder handles them, use it as fallback
            bitmap = try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                    decoder.setTargetSampleSize(1)
                }
            } catch (e: Exception) {
                Log.d("VaultDbg", "tile platform decode FAILED too $path: ${e.message}")
                null
            }
            if (bitmap != null) {
                firstError = null
            }
        }
        bitmap ?: run {
            firstError?.let { Log.d("VaultDbg", "tile decode FAILED $path: ${it.message}") }
            return TileOutcome.Failed(fetchError = false)
        }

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
        Log.d("VaultDbg", "tile generated ${blob.size / 1024}KB ${bytes.size / 1024}KB src $path")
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

// The user opened the detail of a skipped (video/heavy) item: explicit request, generate
// the grid tile now so the album shows it from then on. Best effort, off the main thread.
fun generateVaultTileNow(context: Context, path: String) {
    if (!path.startsWith(VAULT_PATH_PREFIX)) {
        return
    }
    val appContext = context.applicationContext
    ensureVaultGlideLoaderRegistered(appContext)
    Thread {
        ensureVaultTile(appContext, path, allowFetch = true, force = true)
        Handler(Looper.getMainLooper()).post {
            VaultManager.scheduleThumbRetry()
        }
    }.apply {
        name = "vault-tile-now"
        priority = Thread.NORM_PRIORITY
    }.start()
}

// Background pass while reading a SMALL vault album: fill the tile cache ahead of scrolling.
// Min priority, paced, gives up the moment another folder becomes current (generation).
fun warmVaultThumbnails(context: Context, paths: List<String>) {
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
            val outcome = ensureVaultTile(appContext, path, allowFetch = true)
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
        return ModelLoader.LoadData(
            ObjectKey(tileKey(model)),
            VaultTileFetcher(appContext, model)
        )
    }
}

private class VaultTileFetcher(
    val appContext: Context,
    val path: String
) : DataFetcher<Bitmap> {

    @Volatile
    private var cancelled = false

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        when (val outcome = ensureVaultTile(appContext, path, allowFetch = true)) {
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
