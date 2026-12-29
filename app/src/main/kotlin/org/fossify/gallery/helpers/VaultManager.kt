package org.fossify.gallery.helpers

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import org.fossify.gallery.extensions.config
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// A SAF tree granted to the gallery, typically a Cryptomator vault exposed by
// org.cryptomator.documents (DocumentsProvider since Cryptomator Android 3.0).
// Paths shown to the rest of the app are fake filesystem-like paths under VAULT_PATH_PREFIX,
// resolved back to content URIs only at the edges (Glide, viewer, streams).
data class VaultRoot(
    val treeUri: String,
    val authority: String,
    val treeDocumentId: String,
    val basePath: String,
    val label: String,
)

data class VaultEntry(
    val documentId: String,
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
)

class VaultManager(val context: Context) {

    companion object {
        // SAF document ids of providers like Cryptomator are opaque (e.g. "1:10196"), so the
        // path -> docId mapping must survive across fetches. Process-wide, cleared whenever
        // the set of vault roots changes or a full rescan starts.
        private val docIdMap: MutableMap<String, String> = ConcurrentHashMap()

        // set while a scan is running; listChildren() records folders whose cursor came back
        // empty (legit with lazy providers) so the scan can rescan them on provider notification
        private val scanActive = AtomicBoolean(false)
        private val lazilyEmptyPaths: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val observedUris: MutableMap<String, ContentObserver> = ConcurrentHashMap()

        fun clearCache() {
            docIdMap.clear()
        }

        fun beginScan() {
            scanActive.set(true)
            lazilyEmptyPaths.clear()
        }

        fun endScan() {
            scanActive.set(false)
        }

        fun takeLazyPendingPaths(): Set<String> {
            val copy = lazilyEmptyPaths.toSet()
            return copy
        }
    }

    private val roots: List<VaultRoot>
        get() = context.config.vaultRoots

    fun rootsNotEmpty() = roots.isNotEmpty()

    fun isVaultPath(path: String) = roots.any { path == it.basePath || path.startsWith("${it.basePath}/") }

    fun rootForPath(path: String): VaultRoot? =
        roots.firstOrNull { path == it.basePath || path.startsWith("${it.basePath}/") }

    fun documentIdForPath(path: String): String? {
        docIdMap[path]?.let { return it }
        val root = rootForPath(path) ?: return null
        return if (path == root.basePath) root.treeDocumentId else null
    }

    // The Uri Glide/the viewer must load: content URIs scoped through the granted tree.
    fun uriForPath(path: String): Uri? {
        val root = rootForPath(path) ?: return null
        val documentId = documentIdForPath(path) ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(Uri.parse(root.treeUri), documentId)
    }

    // Returns true when the fake path resolves to a real, still-existing vault document.
    // Used to shield vault media/directories from the File.exists() based DB cleanup.
    fun vaultPathExists(path: String): Boolean {
        val root = rootForPath(path) ?: return false
        val documentId = documentIdForPath(path) ?: return false
        var cursor: Cursor? = null
        return try {
            cursor = context.contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(Uri.parse(root.treeUri), documentId),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
            )
            cursor?.use { it.moveToFirst() } == true
        } catch (e: Exception) {
            false
        } finally {
            cursor?.close()
        }
    }

    // Lists direct children of a vault folder, recording their opaque doc ids.
    // Empty result while scanActive may mean "still loading" (Cryptomator lazy metadata):
    // the folder is added to lazilyEmptyPaths and a ContentObserver is attached on its
    // children uri, the provider notifies when metadata arrives (DocumentsProvider
    // setNotificationUriForId), the observer fires the given onNeedRescan callback.
    fun listChildren(path: String, onNeedRescan: (() -> Unit)?): List<VaultEntry> {
        val root = rootForPath(path) ?: return emptyList()
        val documentId = documentIdForPath(path) ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(root.treeUri), documentId)

        val entries = ArrayList<VaultEntry>()
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ),
                null,
                null,
                null,
            )
            cursor?.use {
                val idIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (it.moveToNext()) {
                    val name = it.getString(nameIdx) ?: continue
                    val childId = it.getString(idIdx)
                    val mimeType = it.getString(mimeIdx) ?: ""
                    val childPath = if (path == root.basePath) "$path/$name" else "$path/$name"
                    docIdMap[childPath] = childId
                    entries.add(
                        VaultEntry(
                            documentId = childId,
                            path = childPath,
                            name = name,
                            isDirectory = DocumentsContract.Document.MIME_TYPE_DIR == mimeType,
                            size = if (sizeIdx >= 0 && !it.isNull(sizeIdx)) it.getLong(sizeIdx) else 0L,
                            lastModified = if (modIdx >= 0 && !it.isNull(modIdx)) it.getLong(modIdx) else 0L,
                        )
                    )
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }

        if (entries.isEmpty() && scanActive.get() && onNeedRescan != null) {
            lazilyEmptyPaths.add(path)
            attachObserver(childrenUri, onNeedRescan)
        }
        return entries
    }

    private fun attachObserver(uri: Uri, onNeedRescan: () -> Unit) {
        val key = uri.toString()
        if (observedUris.containsKey(key)) {
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                onNeedRescan()
            }
        }
        try {
            context.contentResolver.registerContentObserver(uri, true, observer)
            observedUris[key] = observer
        } catch (e: Exception) {
        }
    }

    // Discovers vault folders for the folder list: the roots plus their directory subtree,
    // bounded so a huge vault cannot stall the scan.
    fun discoverFolders(maxDepth: Int = 4, onNeedRescan: (() -> Unit)? = null): ArrayList<String> {
        val folders = ArrayList<String>()
        roots.forEach { root ->
            folders.add(root.basePath)
            discoverRecursive(root.basePath, maxDepth, onNeedRescan, folders)
        }
        return folders
    }

    private fun discoverRecursive(path: String, remainingDepth: Int, onNeedRescan: (() -> Unit)?, out: ArrayList<String>) {
        if (remainingDepth <= 0) {
            return
        }
        listChildren(path, onNeedRescan).filter { it.isDirectory }.forEach {
            // skip hidden folders unless show hidden is on (dot-prefixed like .thumbnails)
            if (!it.name.startsWith(".") || context.config.shouldShowHidden) {
                out.add(it.path)
                discoverRecursive(it.path, remainingDepth - 1, onNeedRescan, out)
            }
        }
    }

    // Builds a VaultRoot from a freshly picked tree uri, resolving its display name.
    fun createRoot(treeUri: Uri): VaultRoot? {
        return try {
            val authority = treeUri.authority ?: return null
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            var displayName = authority
            var cursor: Cursor? = null
            try {
                cursor = context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )
                cursor?.use {
                    if (it.moveToFirst()) {
                        displayName = it.getString(0) ?: authority
                    }
                }
            } catch (e: Exception) {
            } finally {
                cursor?.close()
            }
            val safeLabel = displayName.ifBlank { authority }
            VaultRoot(
                treeUri = treeUri.toString(),
                authority = authority,
                treeDocumentId = treeDocId,
                basePath = fakeBasePathFor(treeUri),
                label = safeLabel,
            )
        } catch (e: Exception) {
            null
        }
    }

    fun releasePersistedPermission(root: VaultRoot) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(root.treeUri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: Exception) {
        }
    }
}

fun fakeBasePathFor(treeUri: Uri): String {
    val authority = treeUri.authority ?: "unknown"
    val compact = authority.replace(".", "")
    return "$VAULT_PATH_PREFIX/$compact"
}
