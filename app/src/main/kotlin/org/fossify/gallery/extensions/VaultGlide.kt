package org.fossify.gallery.extensions

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.util.Size
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX
import org.fossify.gallery.helpers.VaultManager
import java.util.concurrent.atomic.AtomicBoolean

// Grid tiles for vault media are served by the SAF provider's own thumbnails: Cryptomator
// generates them while browsing (tiny local reads) instead of Glide downloading every
// full-size original from the cloud just to downsample it. While a thumbnail is still being
// generated the provider throws FileNotFoundException("... is being made"), so the fetcher
// retries a few times with backoff before giving up; the next bind/scroll usually hits the
// ready one.
//
// Opt-in is encoded in the model itself: fake paths (/vault/...) are intercepted here, while
// everything else (including the viewer, which pre-resolves to content uris) keeps Glide's
// standard pipeline untouched.

private val vaultGlideRegistered = AtomicBoolean(false)

fun ensureVaultGlideLoaderRegistered(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        return
    }
    if (vaultGlideRegistered.compareAndSet(false, true)) {
        try {
            Glide.get(context.applicationContext).registry.prepend(
                String::class.java,
                Bitmap::class.java,
                VaultThumbnailLoaderFactory(context.applicationContext)
            )
            Log.d("VaultDbg", "vault thumbnail loader registered")
        } catch (e: Exception) {
            Log.d("VaultDbg", "loader registration FAILED", e)
            vaultGlideRegistered.set(false)
        }
    }
}

private class VaultThumbnailLoaderFactory(val appContext: Context) : ModelLoaderFactory<String, Bitmap> {
    override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<String, Bitmap> {
        return VaultThumbnailLoader(appContext)
    }

    override fun teardown() {}
}

private class VaultThumbnailLoader(val appContext: Context) : ModelLoader<String, Bitmap> {

    override fun handles(model: String): Boolean {
        return model.startsWith(VAULT_PATH_PREFIX)
    }

    override fun buildLoadData(
        model: String,
        width: Int,
        height: Int,
        options: Options
    ): ModelLoader.LoadData<Bitmap> {
        val thumbSize = maxOf(width, height).coerceIn(64, 1024)
        return ModelLoader.LoadData(
            ObjectKey("vault-thumb-v1:$model:$thumbSize"),
            VaultThumbFetcher(appContext, model, thumbSize)
        )
    }
}

private class VaultThumbFetcher(
    val appContext: Context,
    val path: String,
    val thumbSize: Int
) : DataFetcher<Bitmap> {

    companion object {
        private const val MAX_ATTEMPTS = 4
        private const val RETRY_BASE_DELAY_MS = 350L

        // throttling per Cryptomator (scelta di Matt, 30-12): massimo 12 generazioni di
        // thumbnail in parallelo, cosi il provider non affoga e le aperture a piena
        // risoluzione dei file non restano schiacciate dietro la coda delle griglie
        private val thumbSemaphore = java.util.concurrent.Semaphore(12)
    }

    private var cancelled = false

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        val uri = VaultManager(appContext).uriForPath(path)
        if (uri == null) {
            Log.d("VaultDbg", "thumb no-docid $path")
            callback.onLoadFailed(IllegalStateException("no document id for $path"))
            return
        }
        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            if (cancelled) {
                return
            }
            try {
                thumbSemaphore.acquire()
                try {
                    if (cancelled) {
                        return
                    }
                    val bitmap = appContext.contentResolver.loadThumbnail(uri, Size(thumbSize, thumbSize), null)
                    Log.d("VaultDbg", "provider thumb OK ${bitmap.width}x${bitmap.height} attempt=$attempt $path")
                    callback.onDataReady(bitmap)
                    return
                } finally {
                    thumbSemaphore.release()
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                lastError = e
                val generating = e.message?.contains("being made") == true
                Log.d("VaultDbg", "thumb attempt=$attempt generating=$generating $path: ${e.message}")
                if (!generating || attempt == MAX_ATTEMPTS) {
                    break
                }
                try {
                    Thread.sleep(RETRY_BASE_DELAY_MS * attempt)
                } catch (ie: InterruptedException) {
                    break
                }
            }
        }
        callback.onLoadFailed(lastError ?: IllegalStateException("vault thumbnail failed $path"))
        if (lastError?.message?.contains("being made") == true) {
            VaultManager.scheduleThumbRetry()
        }
    }

    override fun cleanup() {}

    override fun cancel() {
        cancelled = true
    }

    override fun getDataClass() = Bitmap::class.java

    override fun getDataSource() = DataSource.LOCAL
}
