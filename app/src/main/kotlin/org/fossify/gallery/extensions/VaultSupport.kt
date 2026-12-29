package org.fossify.gallery.extensions

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.getDoesFilePathExist as commonsGetDoesFilePathExist
import org.fossify.commons.extensions.getIsPathDirectory as commonsGetIsPathDirectory
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX
import org.fossify.gallery.helpers.VaultManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

// Vault-aware shadow of the Commons extension: same signature, lives in the app package so
// call sites opt in by switching their import. Paths under VAULT_PATH_PREFIX are resolved
// through the granted SAF tree instead of java.io.File, which would always answer "missing"
// and make the periodic DB cleanup erase all vault rows.
fun Context.getDoesFilePathExist(path: String, otgPathToUse: String? = null): Boolean {
    if (path.startsWith(VAULT_PATH_PREFIX)) {
        return VaultManager(this).vaultPathExists(path)
    }
    return commonsGetDoesFilePathExist(path, otgPathToUse)
}

fun Context.getIsPathDirectory(path: String): Boolean {
    if (path.startsWith(VAULT_PATH_PREFIX)) {
        // slice 1: vault items are only ever media files or fetched albums, and every row
        // still in the DB was just verified by the fetcher; a precise dir probe would need
        // the child doc id which is only known for listed entries
        return true
    }
    return commonsGetIsPathDirectory(path)
}

// Converts fake vault paths to content URIs for anything that loads by path string
// (Glide, Picasso, the video fragment). Non-vault paths pass through untouched.
fun Context.resolveVaultPath(path: String): String {
    if (path.startsWith(VAULT_PATH_PREFIX)) {
        return VaultManager(this).uriForPath(path)?.toString() ?: path
    }
    return path
}

fun Context.isPathOnVault(path: String) = path.startsWith(VAULT_PATH_PREFIX) && VaultManager(this).isVaultPath(path)

fun Context.vaultLabelForPath(path: String): String? = VaultManager(this).rootForPath(path)?.label

fun Context.vaultUriForPath(path: String): Uri? = VaultManager(this).uriForPath(path)

// Thumbnails for grid tiles: the SAF provider's own (Cryptomator generates and caches them
// while browsing the vault), so a tile costs a tiny local read instead of downloading the
// full-size original. Returned as a Future because bind happens on the main thread; Glide
// knows how to await Future models off-thread. Falls back to null (full uri load) on older
// APIs, unresolvable paths or providers without thumbnail support.
private val vaultThumbExecutor: ExecutorService by lazy {
    Executors.newCachedThreadPool { runnable -> Thread(runnable, "vault-thumb").apply { isDaemon = true } }
}

fun Context.vaultThumbnailFuture(path: String, sizePx: Int): Future<Drawable>? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !path.startsWith(VAULT_PATH_PREFIX)) {
        return null
    }
    val uri = vaultUriForPath(path) ?: return null
    val appContext = applicationContext
    val res = resources
    return vaultThumbExecutor.submit<Drawable> {
        try {
            val bitmap = appContext.contentResolver.loadThumbnail(uri, android.util.Size(sizePx, sizePx), null)
            android.util.Log.d("VaultDbg", "provider thumb OK $sizePx px for $path (${bitmap.width}x${bitmap.height})")
            android.graphics.drawable.BitmapDrawable(res, bitmap)
        } catch (e: Exception) {
            android.util.Log.d("VaultDbg", "provider thumb FAIL $path", e)
            // rethrow: Glide will then fail this request; the plain-uri fallback path is a
            // separate load, silently failing here is better than a double download storm
            throw e
        }
    }
}

// Commons' ensurePublicUri passes content:// uris through untouched, so resolving vault
// paths to their content uri before handing them to share/setAs/open intents just works.
fun Context.resolveVaultPaths(paths: Collection<String>): List<String> = paths.map { resolveVaultPath(it) }

fun Activity.warnVaultReadOnly() {
    toast(org.fossify.gallery.R.string.vault_read_only)
}

// Read-only slice policy: any write-ish operation whose source OR destination touches a
// vault is refused as a whole, with one clear toast (no partial execution).
fun Activity.containsVaultPaths(paths: Collection<String>): Boolean = paths.any { isPathOnVault(it) }
