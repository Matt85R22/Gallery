package org.fossify.gallery.helpers

import android.app.AuthenticationRequiredException
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import org.fossify.commons.extensions.isMediaFile
import org.fossify.gallery.databases.VaultThumbsDatabase
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.directoryDB
import org.fossify.gallery.models.VaultAlbumCover
import org.fossify.gallery.models.VaultDocId
import org.fossify.gallery.models.VaultFolderStat
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        // the set of vault roots changes.
        private val docIdMap: MutableMap<String, String> = ConcurrentHashMap()

        // file sizes collected by every listing (queryChildrenOnce): the tile loader uses them
        // to skip auto-downloading originals bigger than the cap, without extra provider calls
        private val pathSizes: MutableMap<String, Long> = ConcurrentHashMap()

        // per-folder media count and total bytes, computed from listing METADATA only (no
        // downloads): cover-only scans store one row per album, so the grid count/size cannot
        // come from the stored rows anymore and reads them here instead
        private val folderStats: MutableMap<String, Pair<Int, Long>> = ConcurrentHashMap()

        // album path -> user-picked cover image path (detail-menu "use as album cover"),
        // persisted in vault_covers; overrides the automatic newest-eligible choice
        private val customCovers: MutableMap<String, String> = ConcurrentHashMap()
        private val customCoversLoaded = AtomicBoolean(false)

        // bumped on every user cover pick: MainActivity reloads its directory rows when it
        // resumes and finds the counter moved (the rows it holds would stay stale otherwise)
        val coverChanges = AtomicInteger(0)

        // set while a scan is running; listChildren() records folders whose cursor came back
        // empty (legit with lazy providers) so a retry/rescan policy can act on it
        private val scanActive = AtomicBoolean(false)
        private val lazilyEmptyPaths: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val observedUris: MutableMap<String, ContentObserver> = ConcurrentHashMap()

        // one full vault scan at a time: overlapping passes doubled the provider load on
        // slow devices (S7/Oreo) and listed the same albums twice. A full scan claims this
        // slot; concurrent passes reuse loaded rows instead. A claim older than the stale
        // threshold belonged to an abandoned pipeline (rotation, stop-fetch) and is taken
        // over, so a leak can never freeze scanning.
        private val fullScanSince = AtomicLong(0)
        const val FULL_SCAN_STALE_MS = 8L * 60 * 1000

        // paths with a listing in flight (single-flight, see listChildren)
        private val listedPathsInFlight: MutableMap<String, CountDownLatch> = ConcurrentHashMap()

        // counts known BEFORE the current scan pass (primed from the db at scan start): an
        // album known to hold media never believes an empty listing right away. On Oreo a
        // locked provider answers with a silent empty cursor instead of the API-34 exception.
        private val trustedPaths: MutableMap<String, Int> = ConcurrentHashMap()

        // authorities of providers currently reporting "authentication required" (locked vault)
        // with the PendingIntent that unlocks them (Cryptomator developer guidance)
        private val lockedAuthorities: MutableMap<String, android.app.PendingIntent?> = ConcurrentHashMap()

        // one tree observer per connected authority: notifyForDescendants=true makes it fire
        // for every document/children uri below the granted tree, which is what bumps
        // vaultRevision (and so the onResume refresh of visible screens)
        private val treeObservers: MutableMap<String, ContentObserver> = ConcurrentHashMap()

        // bumped whenever a provider pushes a change notification: screens remember the value
        // at load time and refresh themselves on resume when it moved (vault got unlocked,
        // lazy metadata arrived, files changed in Cryptomator)
        val vaultRevision = AtomicInteger(0)

        const val QUERY_RETRIES = 3
        const val RETRY_DELAY_MS = 700L
        const val LAZY_NOTIFY_WAIT_MS = 1500L
        const val THUMB_RETRY_DELAY_MS = 6000L

        // an album with a trusted count keeps retrying a lazy-empty listing up to this budget
        // (the S7 provider can take >10s for one big album, and a locked-vault silent-empty
        // deserves the same patience before anything is recorded)
        const val LAZY_EXTENDED_DEADLINE_MS = 20_000L

        // Hard cap for EVERY provider query: a hung provider (S7: a 2025 cloud-backed album
        // froze the whole scan for >5 minutes) must never hijack a scanning thread. The
        // CancellationSignal asks the provider to stop; the budget detaches us regardless.
        // Slowest legitimate lazy query measured on the S7: ~33s (Subiaco, 607 files).
        const val PROVIDER_QUERY_TIMEOUT_MS = 45_000L

        // Timed-query workers (s17e): a CACHED pool — idle threads die after 60s and a worker
        // lost forever in an uncancellable provider call gets REPLACED by a fresh thread
        // instead of draining a fixed pool (observed on the S7: with the old fixed pool of 3,
        // one Cryptomator freeze left the gallery permanently timeout-blind even after the
        // provider recovered — all slots stayed stuck in abandoned binder calls).
        // A slot semaphore is the real bound: slots are released only when a worker FINISHES,
        // so permanently stuck workers hold their slots; after 8 of them new queries get a
        // fast "inconclusive" verdict instead of piling up 45s timeouts or spawning threads
        // without end. Cooperative providers (cancellation works) cycle slots freely.
        private val querySlots = java.util.concurrent.Semaphore(8)
        private val queryExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "vault-query").apply { isDaemon = true }
        }

        // originals bigger than this never fetch an automatic grid/cover preview (per Matt):
        // they keep the black placeholder until the detail is opened, which generates it
        const val MAX_AUTO_PREVIEW_BYTES = 10L * 1024 * 1024

        fun clearCache() {
            docIdMap.clear()
            pathSizes.clear()
            folderStats.clear()
            trustedPaths.clear()
            customCovers.clear()
            customCoversLoaded.set(false)
            observedUris.values.forEach {
                try {
                    // unregister needs the resolver, done opportunistically; observers die with the process
                } catch (e: Exception) {
                }
            }
            observedUris.clear()
        }

        fun beginScan() {
            scanActive.set(true)
            lazilyEmptyPaths.clear()
        }

        fun endScan() {
            scanActive.set(false)
        }

        // true when this caller may run a full vault scan: takes the process-wide slot.
        // A claim older than FULL_SCAN_STALE_MS came from an abandoned pipeline and is taken over.
        fun tryBeginFullScan(): Boolean {
            val now = System.currentTimeMillis()
            val prev = fullScanSince.get()
            if (prev != 0L && now - prev < FULL_SCAN_STALE_MS) {
                return false
            }
            return fullScanSince.compareAndSet(prev, now)
        }

        fun releaseFullScan() {
            fullScanSince.set(0L)
        }

        // heartbeat: a full scan this long without ONE provider query is abandoned, while
        // a legitimately slow scan (S7 cold: minutes per batch) renews its claim on every
        // listing, so a running scan can never be taken over as "stale"
        fun touchFullScanClaim() {
            if (fullScanSince.get() != 0L) {
                fullScanSince.set(System.currentTimeMillis())
            }
        }

        fun takeLazyPendingPaths(): Set<String> = lazilyEmptyPaths.toSet()

        fun isAuthorityLocked(authority: String) = lockedAuthorities.containsKey(authority)

        // one vault tree walk (rebuild of the opaque docId map + DB rows) per process: the map
        // is memory-only and dies with it, while screens render from the DB cache
        private val hydratedThisProcess = AtomicBoolean(false)

        fun shouldHydrateThisProcess() = hydratedThisProcess.compareAndSet(false, true)

        // While Cryptomator generates a thumbnail ("... is being made") the tile keeps its
        // neutral placeholder and the visible screen rebinds itself after a delay, so the
        // picture appears on its own without user interaction
        private val mainHandler = Handler(Looper.getMainLooper())
        private val thumbRetryScheduled = AtomicBoolean(false)

        var gridRefresher: (() -> Unit)? = null

        // one tree walk at a time: concurrent probeDocument walks (commons runs them on a
        // 7-thread pool) were a stampede that made the lazy provider answer with empty
        // cursors; whoever waits is usually resolved by the walk that beat him
        private val docIdWalkLock = Any()

        fun scheduleThumbRetry() {
            if (thumbRetryScheduled.compareAndSet(false, true)) {
                mainHandler.postDelayed({
                    thumbRetryScheduled.set(false)
                    try {
                        gridRefresher?.invoke()
                    } catch (e: Exception) {
                    }
                }, THUMB_RETRY_DELAY_MS)
            }
        }
    }

    private val roots: List<VaultRoot>
        get() = context.config.vaultRoots

    fun rootsNotEmpty() = roots.isNotEmpty()

    // Keep a live ContentObserver on every granted tree, so provider-side changes (unlock,
    // lazy metadata, files created/deleted in Cryptomator) bump vaultRevision for watchers.
    fun ensureTreeObservers() {
        val handler = Handler(Looper.getMainLooper())
        roots.forEach { root ->
            if (!treeObservers.containsKey(root.authority)) {
                val observer = object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        val rev = vaultRevision.incrementAndGet()
                        android.util.Log.d("VaultDbg", "tree observer bump ${root.authority} rev=$rev")
                    }
                }
                try {
                    context.contentResolver.registerContentObserver(Uri.parse(root.treeUri), true, observer)
                    treeObservers[root.authority] = observer
                } catch (e: Exception) {
                }
            }
        }
    }

    fun clearTreeObservers() {
        treeObservers.values.forEach {
            try {
                context.contentResolver.unregisterContentObserver(it)
            } catch (e: Exception) {
            }
        }
        treeObservers.clear()
    }

    fun isVaultPath(path: String) = roots.any { path == it.basePath || path.startsWith("${it.basePath}/") }

    fun rootForPath(path: String): VaultRoot? =
        roots.firstOrNull { path == it.basePath || path.startsWith("${it.basePath}/") }

    fun documentIdForPath(path: String): String? {
        docIdMap[path]?.let { return it }
        val root = rootForPath(path) ?: return null
        if (path == root.basePath) {
            return root.treeDocumentId
        }
        // slice12: fall back to the persisted map, cold starts do not re-walk the tree
        return try {
            VaultThumbsDatabase.getInstance(context).vaultDocIdDao().getDocId(path)?.let {
                docIdMap[path] = it
                it
            }
        } catch (e: Exception) {
            null
        }
    }

    // forget a possibly stale id (ENOENT during open): the next lookup re-resolves it
    fun invalidateDocId(path: String) {
        docIdMap.remove(path)
        try {
            VaultThumbsDatabase.getInstance(context).vaultDocIdDao().deletePath(path)
        } catch (e: Exception) {
        }
    }

    // persisted ids present -> hydrateVaultOnce can skip the discovery walk
    fun hasPersistedDocIds(): Boolean =
        try {
            VaultThumbsDatabase.getInstance(context).vaultDocIdDao().getCount() > 0
        } catch (e: Exception) {
            false
        }

    // s17f: every album path with persisted counts (folder_stats), for bootstrapping the
    // grid straight from the imported cache — hundreds of provider listings become one
    // local db read. Only leaf albums (count > 0) are returned: empty intermediate folders
    // have nothing to show and would still hit the provider. Pair: path to (count, bytes).
    fun bootstrappableAlbums(): List<Pair<String, Pair<Int, Long>>> {
        return try {
            VaultThumbsDatabase.getInstance(context).vaultFolderStatDao().getAll()
                .filter { it.path.startsWith(VAULT_PATH_PREFIX) && it.mediaCount > 0 }
                .map { it.path to (it.mediaCount to it.mediaBytes) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // size recorded by the last listing of the parent folder, null if never listed
    fun sizeForPath(path: String): Long? = pathSizes[path]

    // (media count, total media bytes) recorded by the last listing of this folder
    fun statsForFolder(folder: String): Pair<Int, Long>? = folderStats[folder]

    // load persisted folder counts into the in-memory map (slice9): scans skip listing
    // albums that already have stats, so launches do not re-query 500+ folders
    fun loadPersistedFolderStats() {
        try {
            VaultThumbsDatabase.getInstance(context).vaultFolderStatDao().getAll().forEach {
                folderStats.putIfAbsent(it.path, it.mediaCount to it.mediaBytes)
                trustedPaths[it.path] = it.mediaCount
            }
        } catch (e: Exception) {
        }
    }

    // drop persisted counts of one disconnected vault root, no stale totals can resurface
    fun clearPersistedStatsUnder(basePath: String) {
        try {
            VaultThumbsDatabase.getInstance(context).vaultFolderStatDao().deleteUnderPath(basePath, "$basePath/%")
        } catch (e: Exception) {
        }
        try {
            VaultThumbsDatabase.getInstance(context).vaultDocIdDao().deleteUnderPath(basePath, "$basePath/%")
        } catch (e: Exception) {
        }
        folderStats.keys.filter { it == basePath || it.startsWith("$basePath/") }.forEach { folderStats.remove(it) }
        trustedPaths.keys.filter { it == basePath || it.startsWith("$basePath/") }.forEach { trustedPaths.remove(it) }
        pathSizes.keys.filter { it.startsWith("$basePath/") }.forEach { pathSizes.remove(it) }
        docIdMap.keys.filter { it == basePath || it.startsWith("$basePath/") }.forEach { docIdMap.remove(it) }
        try {
            VaultThumbsDatabase.getInstance(context).vaultCoverDao().getAll()
                .map { it.albumPath }
                .filter { it == basePath || it.startsWith("$basePath/") }
                .forEach { album ->
                    VaultThumbsDatabase.getInstance(context).vaultCoverDao().deleteAlbum(album)
                    customCovers.remove(album)
                }
        } catch (e: Exception) {
        }
    }

    // ---- user-picked album covers (persisted in vault_covers, mirrored in RAM) ----

    fun ensureCustomCoversLoaded() {
        if (!customCoversLoaded.compareAndSet(false, true)) {
            return
        }
        try {
            VaultThumbsDatabase.getInstance(context).vaultCoverDao().getAll().forEach {
                customCovers[it.albumPath] = it.coverPath
            }
        } catch (e: Exception) {
            customCoversLoaded.set(false)
        }
    }

    fun customCoverFor(albumPath: String): String? {
        ensureCustomCoversLoaded()
        return customCovers[albumPath]
    }

    // true when this media path is the chosen cover of the album it lives in (the tile
    // loader then ignores the auto-preview size cap: a chosen cover always renders)
    fun isCustomAlbumCover(path: String): Boolean {
        val album = path.substringBeforeLast('/', "")
        return album.isNotEmpty() && customCoverFor(album) == path
    }

    // store the choice and point the gallery.db directory row at it right away, so the
    // folder grid shows the new cover on its next bind without waiting for a rescan.
    // Safe from any thread: RAM is updated synchronously (the grid refresher reads it),
    // the db writes hop off the caller thread because Room forbids main-thread access
    fun setCustomAlbumCover(albumPath: String, coverPath: String) {
        customCovers[albumPath] = coverPath
        coverChanges.incrementAndGet()
        Thread {
            try {
                VaultThumbsDatabase.getInstance(context).vaultCoverDao().insert(VaultAlbumCover(albumPath, coverPath))
            } catch (e: Exception) {
                android.util.Log.d("VaultDbg", "custom cover db insert FAILED $albumPath: ${e.message}")
            }
            try {
                val dir = context.directoryDB.getAll().firstOrNull { it.path == albumPath }
                if (dir != null) {
                    context.directoryDB.updateDirectory(albumPath, coverPath, dir.mediaCnt, dir.modified, dir.taken, dir.size, dir.types, dir.sortValue)
                    android.util.Log.d("VaultDbg", "custom cover set album=$albumPath cover=$coverPath dbTmb=${context.directoryDB.getDirectoryThumbnail(albumPath)}")
                } else {
                    android.util.Log.d("VaultDbg", "custom cover set but NO directory row album=$albumPath")
                }
            } catch (e: Exception) {
                android.util.Log.d("VaultDbg", "custom cover directory update FAILED: ${e.message}")
            }
        }.apply { name = "custom-cover-set" }.start()
    }

    // the chosen file vanished from the listing: forget it, the scan re-picks automatically
    fun clearCustomAlbumCover(albumPath: String) {
        customCovers.remove(albumPath)
        try {
            VaultThumbsDatabase.getInstance(context).vaultCoverDao().deleteAlbum(albumPath)
        } catch (e: Exception) {
        }
    }

    // Cheap layout check replacing the daily full re-list (per Matt, 30-12: vault contents
    // do not drift on their own; the only interesting surprise is an album appearing or
    // disappearing while the app was dead). Costs one listing per vault root. Container
    // folders whose children we already know never look "new", and a lazy-empty listing
    // never condemns an album as "gone".
    fun vaultLayoutChangedSince(knownPaths: Set<String>): Boolean {
        for (root in roots) {
            val prefix = "${root.basePath}/"
            val current = try {
                listChildren(root.basePath, null).filter { it.isDirectory }.map { it.path }.toHashSet()
            } catch (e: Exception) {
                continue
            }
            if (current.isEmpty()) {
                continue
            }
            val knownUnderRoot = knownPaths.filter { it.startsWith(prefix) }
            if (current.any { child ->
                    !knownUnderRoot.contains(child) && knownUnderRoot.none { it.startsWith("$child/") }
                }
            ) {
                android.util.Log.d("VaultDbg", "vault layout changed under ${root.basePath}: new top-level folder")
                return true
            }
            if (knownUnderRoot.any { path ->
                    !path.removePrefix(prefix).contains('/') && !current.contains(path)
                }
            ) {
                android.util.Log.d("VaultDbg", "vault layout changed under ${root.basePath}: album gone")
                return true
            }
        }
        return false
    }

    // The Uri Glide/the viewer must load: content URIs scoped through the granted tree.
    fun uriForPath(path: String): Uri? {
        val root = rootForPath(path) ?: return null
        val documentId = documentIdForPath(path) ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(Uri.parse(root.treeUri), documentId)
    }

    // True while any connected provider reports a locked vault.
    fun anyVaultLocked() = lockedAuthorities.isNotEmpty()

    fun lockedVaultLabels(): List<String> {
        val locked = lockedAuthorities.keys
        return roots.filter { locked.contains(it.authority) }.map { it.label }.distinct()
    }

    // Launches the provider's own unlock flow (Cryptomator unlock screen). Must be called
    // from the UI, never from background scans (Cryptomator guidance: unlock intent from
    // silent refreshes is a bad idea).
    fun requestUnlock(): Boolean {
        val pi = lockedAuthorities.values.firstOrNull() ?: return false
        return try {
            if (pi != null) {
                pi.intentSender.let {
                    (context as? android.app.Activity)?.startIntentSenderForResult(
                        it, REQUEST_CODE_UNLOCK, null, 0, 0, 0
                    )
                }
            } else {
                // no PendingIntent available: at least bring Cryptomator to front
                val launch = context.packageManager.getLaunchIntentForPackage(lockedAuthorities.keys.first())
                launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch?.let { context.startActivity(it) }
            }
            true
        } catch (e: Exception) {
            try {
                val launch = context.packageManager.getLaunchIntentForPackage(lockedAuthorities.keys.first())
                launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch?.let { context.startActivity(it) }
                true
            } catch (e2: Exception) {
                false
            }
        }
    }

    // Returns true when the fake path resolves to a real, still-existing vault document.
    // Used to shield vault media/directories from the File.exists() based DB cleanup.
    // The in-memory docId map dies with the process, so on a miss the tree is WALKED from
    // the root (one query per level, filling siblings' ids as a side effect). A locked vault
    // or an inconclusive (cold/lazy, still-loading) listing never deletes: only a successful
    // non-empty parent listing that lacks the child counts as MISSING.
    fun vaultPathExists(path: String): Boolean {
        val root = rootForPath(path) ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // main thread: never run provider queries here, fail open (cleanup always runs
            // on background threads, the real verdict happens there)
            return true
        }
        return probeDocument(root, path) != Probe.MISSING
    }

    private enum class Probe { FOUND, MISSING, UNKNOWN }

    private fun probeDocument(root: VaultRoot, path: String): Probe {
        documentIdForPath(path)?.let { directId ->
            val exists = queryWithUnlockHandling(
                DocumentsContract.buildDocumentUriUsingTree(Uri.parse(root.treeUri), directId),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            ) { cursor -> cursor.moveToFirst() }
            return when {
                exists == true -> Probe.FOUND
                isAuthorityLocked(root.authority) -> Probe.UNKNOWN
                else -> walkFromRoot(root, path) // stale cached id: verify by walking
            }
        }
        return walkFromRoot(root, path)
    }

    // Rebuilds the docId chain for a path level by level from the tree root.
    private fun walkFromRoot(root: VaultRoot, path: String): Probe {
        if (isAuthorityLocked(root.authority)) {
            return Probe.UNKNOWN   // locked vault: the chain cannot be walked, do not even start
        }
        android.util.Log.d("VaultDbg", "walkFromRoot START for '$path'")
        val relative = path.removePrefix(root.basePath).trim('/')
        if (relative.isEmpty()) {
            return Probe.FOUND
        }
        synchronized(docIdWalkLock) {
            // the walk that just finished may have filled the chain for us
            documentIdForPath(path)?.let { return Probe.FOUND }
            val segments = relative.split('/')
            var currentPath = root.basePath
            for ((index, segment) in segments.withIndex()) {
                val children = listChildren(currentPath, null)
                if (isAuthorityLocked(root.authority)) {
                    return Probe.UNKNOWN
                }
                val child = children.firstOrNull { it.name == segment }
                if (child == null) {
                    // an EMPTY listing means nothing (cold/lazy/locked provider): only a
                    // non-empty listing without the child proves it is gone
                    return if (children.isEmpty()) Probe.UNKNOWN else Probe.MISSING
                }
                if (index == segments.lastIndex) {
                    return Probe.FOUND
                }
                currentPath = child.path
            }
            return Probe.UNKNOWN
        }
    }

    // Lists direct children of a vault folder, recording their opaque doc ids.
    // Lazy providers (Cryptomator 3.x) answer the FIRST query of a cold folder with an empty
    // cursor while they build metadata in background, then notify through the children uri:
    // an observer is registered BEFORE querying (so no notification is lost), the first empty
    // result waits on it, then retries. Without this an album would look empty until the
    // next full scan.
    fun listChildren(path: String, onNeedRescan: (() -> Unit)?): List<VaultEntry> {
        // single-flight per path: on slow devices duplicate queries of the same album double
        // the provider latency for both callers; a joining caller waits for the listing in
        // flight and then runs its own (the provider cache answers fast by then)
        val running = listedPathsInFlight[path]
        if (running != null) {
            try {
                running.await(LAZY_EXTENDED_DEADLINE_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
            }
            return listChildrenInner(path, onNeedRescan)
        }

        val latch = CountDownLatch(1)
        val lost = listedPathsInFlight.putIfAbsent(path, latch)
        if (lost != null) {
            // lost the race by a hair: join the winner, then proceed normally
            try {
                lost.await(LAZY_EXTENDED_DEADLINE_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
            }
            return listChildrenInner(path, onNeedRescan)
        }
        try {
            return listChildrenInner(path, onNeedRescan)
        } finally {
            listedPathsInFlight.remove(path)
            latch.countDown()
        }
    }

    private fun listChildrenInner(path: String, onNeedRescan: (() -> Unit)?): List<VaultEntry> {
        // heartbeat for the full-scan slot (see touchFullScanClaim)
        VaultManager.touchFullScanClaim()
        val root = rootForPath(path) ?: return emptyList()
        val documentId = documentIdForPath(path) ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(root.treeUri), documentId)

        val latchRef = AtomicReference(CountDownLatch(1))
        val lazyObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // NOT a vaultRevision bump: lazy per-folder notifications happen while we
                // list, and feeding the full-scan trigger with them was a self-sustaining
                // rescan storm. The latch below is this caller's own retry signal.
                latchRef.get().countDown()
            }
        }
        var registered = false
        try {
            context.contentResolver.registerContentObserver(childrenUri, true, lazyObserver)
            registered = true
        } catch (e: Exception) {
        }

        try {
            for (attempt in 1..QUERY_RETRIES) {
                val entries = queryChildrenOnce(root, childrenUri, path)
                android.util.Log.d("VaultDbg", "listChildren[$path] attempt=$attempt size=${entries?.size} locked=${entries == null}")
                if (entries == null) {
                    // locked vault: report empty without wiping anything
                    return emptyList()
                }
                if (entries.isNotEmpty()) {
                    return entries
                }
                if (attempt == 1 && registered) {
                    // give the provider a moment to push its "metadata ready" notification
                    val notified = try {
                        latchRef.get().await(LAZY_NOTIFY_WAIT_MS, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        false
                    }
                    latchRef.set(CountDownLatch(1))
                    if (notified) {
                        continue
                    }
                }
                if (attempt < QUERY_RETRIES) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }

            // a count known before this pass says the album is not empty: an empty result is
            // lazy loading (or on Oreo a locked provider's silent-empty), not a fact — keep
            // trying on a longer budget before giving up
            if ((trustedPaths[path] ?: 0) > 0) {
                val deadline = System.currentTimeMillis() + LAZY_EXTENDED_DEADLINE_MS
                while (System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS * 2)
                    } catch (e: InterruptedException) {
                        break
                    }
                    val late = queryChildrenOnce(root, childrenUri, path)
                    if (late != null && late.isNotEmpty()) {
                        return late
                    }
                }
            }

            // still empty after retries: may be truly empty or still loading; keep a ContentObserver
            // so a later notification can trigger the caller-provided rescan
            if (scanActive.get() && onNeedRescan != null) {
                lazilyEmptyPaths.add(path)
                attachObserver(childrenUri, onNeedRescan)
            }
            return emptyList()
        } finally {
            if (registered) {
                try {
                    context.contentResolver.unregisterContentObserver(lazyObserver)
                } catch (e: Exception) {
                }
            }
        }
    }

    // null = locked (auth required); empty list = genuinely empty (or unreadable)
    private fun queryChildrenOnce(root: VaultRoot, childrenUri: Uri, parentPath: String): List<VaultEntry>? {
        val entries = ArrayList<VaultEntry>()
        return try {
            queryWithUnlockHandling(childrenUri, childProjection()) { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx) ?: continue
                    val childId = cursor.getString(idIdx)
                    val mimeType = cursor.getString(mimeIdx) ?: ""
                    val childPath = "$parentPath/$name"
                    docIdMap[childPath] = childId
                    val childSize = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType)) {
                        pathSizes[childPath] = childSize
                    }
                    entries.add(
                        VaultEntry(
                            documentId = childId,
                            path = childPath,
                            name = name,
                            isDirectory = DocumentsContract.Document.MIME_TYPE_DIR == mimeType,
                            size = childSize,
                            lastModified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L,
                        )
                    )
                }
                var mediaCount = 0
                var mediaBytes = 0L
                for (entry in entries) {
                    if (!entry.isDirectory && entry.size > 0L && entry.name.isMediaFile()) {
                        mediaCount++
                        mediaBytes += entry.size
                    }
                }
                // a zero for an album known (pre-scan counts) to hold media is suspect: lazy
                // providers fake it and Oreo locked providers answer with an empty cursor
                // instead of the API-34 exception — keep the trusted numbers in memory and db,
                // zeros get recorded by a later successful listing
                val trustedKnown = trustedPaths[parentPath] ?: 0
                val fakeEmpty = mediaCount == 0 && trustedKnown > 0
                if (!fakeEmpty) {
                    folderStats[parentPath] = mediaCount to mediaBytes
                }
                // persist the count (slice9): a zero during a scan may be a lazy fake-empty,
                // so those are kept in memory only and re-listed next scan
                if (!fakeEmpty && (mediaCount > 0 || !scanActive.get())) {
                    try {
                        VaultThumbsDatabase.getInstance(context).vaultFolderStatDao()
                            .insert(VaultFolderStat(parentPath, mediaCount, mediaBytes))
                    } catch (e: Exception) {
                    }
                }
                // persist the path->docId translations of everything listed (slice12): the
                // provider's ids survive lock/unlock, so a cold start resolves from the db
                // instead of walking the tree. An empty (lazy) listing stores nothing.
                if (entries.isNotEmpty()) {
                    try {
                        VaultThumbsDatabase.getInstance(context).vaultDocIdDao().insertAll(
                            entries.map { VaultDocId(it.path, it.documentId) }
                        )
                    } catch (e: Exception) {
                    }
                }
                entries
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun childProjection() = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )

    // Runs a query translating AuthenticationRequiredException into the shared locked-state
    // (with the unlock PendingIntent). Returns null when authentication is required.
    // Every call runs on the shared timed executor: on timeout the CancellationSignal asks
    // the provider to stop and the caller detaches anyway, with null — the same
    // non-destructive "inconclusive" verdict the locked path produces (nothing is recorded)
    private fun <T> queryWithUnlockHandling(uri: Uri, projection: Array<String>, read: (Cursor) -> T?): T? {
        // the slot is released by the WORKER on completion, not by the caller: an abandoned
        // stuck worker keeps its slot, so permanent hangs hit the cap and answer fast
        val haveSlot = try {
            querySlots.tryAcquire(10, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            false
        }
        if (!haveSlot) {
            android.util.Log.d("VaultDbg", "provider query SLOT EXHAUSTED for ${uri.lastPathSegment}")
            return null
        }
        val signal = CancellationSignal()
        val future = try {
            queryExecutor.submit<T?> {
                try {
                    var cursor: Cursor? = null
                    try {
                        cursor = context.contentResolver.query(uri, projection, null, null, null, signal)
                        val result = cursor?.let { read(it) }
                        // successful query clears the locked flag of this provider (it answered)
                        uri.authority?.let { lockedAuthorities.remove(it) }
                        result
                    } catch (e: Exception) {
                        if (isAuthenticationRequired(e)) {
                            registerLocked(uri.authority ?: "", extractPendingIntent(e))
                            null
                        } else {
                            throw e
                        }
                    } finally {
                        try {
                            cursor?.close()
                        } catch (e: Exception) {
                        }
                    }
                } finally {
                    querySlots.release()
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            querySlots.release()
            return null
        }
        return try {
            future.get(PROVIDER_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            signal.cancel()   // ask the provider to stop; detach even if it ignores
            android.util.Log.d(
                "VaultDbg",
                "provider query TIMEOUT ${uri.lastPathSegment} after ${PROVIDER_QUERY_TIMEOUT_MS}ms"
            )
            null
        } catch (e: InterruptedException) {
            future.cancel(true)
            null
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Exception) throw cause else throw e
        }
    }

    private fun registerLocked(authority: String, unlockIntent: android.app.PendingIntent?) {
        if (!lockedAuthorities.containsKey(authority) || unlockIntent != null) {
            lockedAuthorities[authority] = unlockIntent
        }
    }

    // AuthenticationRequiredException is a subclass of AccessControlException; across Android
    // versions it may also arrive wrapped in IllegalStateException/RemoteException chains.
    // The instanceof checks are SDK-guarded: the class only exists on API 34+, older devices
    // fall back to matching the class name of the propagated exception.
    private fun isAuthenticationRequired(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && cur is AuthenticationRequiredException) {
                return true
            }
            if (cur.javaClass.simpleName.contains("AuthenticationRequired", ignoreCase = true)) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun extractPendingIntent(e: Throwable): android.app.PendingIntent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return null
        }
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is AuthenticationRequiredException) {
                try {
                    return cur.userAction
                } catch (e2: Exception) {
                    return null
                }
            }
            cur = cur.cause
        }
        return null
    }

    // keeps openFile-based flows (viewer, share) informed: the edges call this when a load
    // fails and pass the exception here; returns true when it was a locked-vault failure
    fun reportLoadFailure(e: Throwable, authority: String? = null): Boolean {
        if (!isAuthenticationRequired(e)) {
            return false
        }
        if (authority != null) {
            registerLocked(authority, extractPendingIntent(e))
        }
        return true
    }

    private fun attachObserver(uri: Uri, onNeedRescan: () -> Unit) {
        val key = uri.toString()
        if (observedUris.containsKey(key)) {
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                // per-uri change notifications (lazy metadata): refresh via callback only,
                // do not bump vaultRevision (see the lazy observer above)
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
    fun discoverFolders(maxDepth: Int = 4): ArrayList<String> {
        val folders = ArrayList<String>()
        roots.forEach { root ->
            folders.add(root.basePath)
            discoverRecursive(root.basePath, maxDepth, folders)
        }
        return folders
    }

    private fun discoverRecursive(path: String, remainingDepth: Int, out: ArrayList<String>) {
        if (remainingDepth <= 0) {
            return
        }
        try {
            listChildren(path, null).filter { it.isDirectory }.forEach {
                if (!it.name.startsWith(".") || context.config.shouldShowHidden) {
                    out.add(it.path)
                    discoverRecursive(it.path, remainingDepth - 1, out)
                }
            }
        } catch (e: Exception) {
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

private const val REQUEST_CODE_UNLOCK = 47771

fun fakeBasePathFor(treeUri: Uri): String {
    val authority = treeUri.authority ?: "unknown"
    val compact = authority.replace(".", "")
    return "$VAULT_PATH_PREFIX/$compact"
}
