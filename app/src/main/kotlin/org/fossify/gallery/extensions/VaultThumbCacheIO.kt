package org.fossify.gallery.extensions

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.database.sqlite.SQLiteDatabase
import org.fossify.gallery.databases.VaultThumbsDatabase
import org.fossify.gallery.models.VaultAlbumCover
import org.fossify.gallery.models.VaultDocId
import org.fossify.gallery.models.VaultFolderStat
import org.fossify.gallery.models.VaultThumb
import java.io.File

// Export/import of the vault tile cache (vault_thumbs.db) so a session warmed up on good
// Wi-Fi survives reinstalls or can be prepared on another device. Both run off the main
// thread and answer on it.

private const val TAG = "VaultDbg"
private const val DB_NAME = "vault_thumbs.db"

// A live-file copy of the WAL database can tear (found 30-12: integrity_check reported
// "rowid out of order" + rows missing from the doc_ids index on a naive checkpoint+copy).
// Android exposes no sqlite backup API, so the export VERIFIES each snapshot and retries.
fun exportVaultThumbDb(context: Context, uri: Uri, onResult: (Boolean) -> Unit) {
    val appContext = context.applicationContext
    Thread {
        var ok = false
        val file = appContext.getDatabasePath(DB_NAME)
        val tmp = File(appContext.cacheDir, "vault_thumbs_export.db")
        for (attempt in 1..3) {
            if (!file.exists()) {
                break
            }
            try {
                // fold the WAL back into the main file so a plain copy is complete: Room's
                // wrapper exposes neither rawQuery nor the inner db and execSQL rejects
                // result-returning pragmas, hence the throwaway second connection.
                try {
                    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
                        .use { it.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c -> c.moveToFirst() } }
                } catch (e: Exception) {
                    Log.d(TAG, "thumb db checkpoint skipped", e)
                }
                tmp.delete()
                file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                val live = VaultThumbsDatabase.getInstance(appContext)
                if (snapshotValid(tmp, live.vaultThumbDao().getCount(), live.vaultDocIdDao().getCount())) {
                    appContext.contentResolver.openOutputStream(uri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                        ok = true
                    }
                    break
                }
                Log.d(TAG, "thumb db export attempt $attempt torn, retrying")
            } catch (e: Exception) {
                Log.d(TAG, "thumb db export attempt $attempt failed", e)
            }
        }
        tmp.delete()
        Handler(Looper.getMainLooper()).post { onResult(ok) }
    }.apply { name = "vault-thumb-export" }.start()
}

// a torn copy fails here: integrity_check walks every b-tree and the counts must match the
// live database the snapshot was taken from
private fun snapshotValid(snapshot: File, liveThumbs: Int, liveDocIds: Int): Boolean {
    var db: SQLiteDatabase? = null
    return try {
        db = SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        db.rawQuery("PRAGMA integrity_check", null).use { c ->
            if (!(c.moveToFirst() && c.getString(0) == "ok")) {
                return false
            }
        }
        db.rawQuery("SELECT COUNT(*) FROM vault_thumbs", null).use { c ->
            if (!(c.moveToFirst() && c.getInt(0) == liveThumbs)) {
                return false
            }
        }
        db.rawQuery("SELECT COUNT(*) FROM doc_ids", null).use { c ->
            c.moveToFirst() && c.getInt(0) == liveDocIds
        }
    } catch (e: Exception) {
        Log.d(TAG, "thumb db snapshot check failed", e)
        false
    } finally {
        try {
            db?.close()
        } catch (ignored: Exception) {
        }
    }
}

// Import REPLACES THE ROWS of the live db (upsert from the snapshot), it does not swap the
// file: with a file swap any other thread that called getInstance() in the destroy/copy gap
// reopened the OLD file and the imported bytes ended up on an inode nobody read (field
// 30-12: after import the live db showed a 25/714/0 mix of old and new tables). Upserting
// through Room keeps every existing connection valid; stale rows of removed albums simply
// stay as harmless cache misses.
fun importVaultThumbDb(context: Context, uri: Uri, onResult: (Boolean) -> Unit) {
    val appContext = context.applicationContext
    Thread {
        var ok = false
        try {
            val temp = File(appContext.cacheDir, "vault_thumbs_import.db")
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { input.copyTo(it) }
            }
            if (!temp.exists() || !isValidThumbDb(temp)) {
                Log.d(TAG, "thumb db import rejected: not a valid cache db")
            } else {
                val live = VaultThumbsDatabase.getInstance(appContext)
                var snapshot: SQLiteDatabase? = null
                try {
                    snapshot = SQLiteDatabase.openDatabase(
                        temp.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    )
                    live.runInTransaction { restoreTable(snapshot, live) }
                    ok = true
                } finally {
                    try {
                        snapshot?.close()
                    } catch (ignored: Exception) {
                    }
                    temp.delete()
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "thumb db import failed", e)
        }
        Handler(Looper.getMainLooper()).post { onResult(ok) }
    }.apply { name = "vault-thumb-import" }.start()
}

// one db transaction for the whole restore, run through Room so every live connection stays valid
private fun restoreTable(snapshot: SQLiteDatabase, live: VaultThumbsDatabase) {
    val thumbs = ArrayList<VaultThumb>()
    snapshot.rawQuery("SELECT key, blob, bytes, last_used FROM vault_thumbs", null).use { c ->
        while (c.moveToNext()) {
            thumbs.add(VaultThumb(c.getString(0), c.getBlob(1), c.getInt(2), c.getLong(3)))
            if (thumbs.size >= 2000) {
                live.vaultThumbDao().insertAll(thumbs)
                thumbs.clear()
            }
        }
    }
    if (thumbs.isNotEmpty()) {
        live.vaultThumbDao().insertAll(thumbs)
    }

    snapshot.rawQuery("SELECT path, media_count, media_bytes FROM folder_stats", null).use { c ->
        while (c.moveToNext()) {
            live.vaultFolderStatDao().insert(VaultFolderStat(c.getString(0), c.getInt(1), c.getLong(2)))
        }
    }

    val ids = ArrayList<VaultDocId>()
    snapshot.rawQuery("SELECT path, doc_id FROM doc_ids", null).use { c ->
        while (c.moveToNext()) {
            ids.add(VaultDocId(c.getString(0), c.getString(1)))
            if (ids.size >= 5000) {
                live.vaultDocIdDao().insertAll(ids)
                ids.clear()
            }
        }
    }
    if (ids.isNotEmpty()) {
        live.vaultDocIdDao().insertAll(ids)
    }

    snapshot.rawQuery("SELECT album_path, cover_path FROM vault_covers", null).use { c ->
        while (c.moveToNext()) {
            live.vaultCoverDao().insert(VaultAlbumCover(c.getString(0), c.getString(1)))
        }
    }
    Log.d(
        TAG,
        "thumb db imported: thumbs=${live.vaultThumbDao().getCount()} stats=${live.vaultFolderStatDao().getCount()} " +
            "docids=${live.vaultDocIdDao().getCount()}"
    )
}

private fun isValidThumbDb(file: File): Boolean {
    var db: SQLiteDatabase? = null
    return try {
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        db.rawQuery("SELECT COUNT(*) FROM vault_thumbs", null).use { cursor ->
            cursor.moveToFirst() && cursor.getLong(0) >= 0
        }
    } catch (e: Exception) {
        false
    } finally {
        db?.close()
    }
}
