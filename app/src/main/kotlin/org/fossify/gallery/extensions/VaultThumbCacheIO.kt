package org.fossify.gallery.extensions

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.database.sqlite.SQLiteDatabase
import org.fossify.gallery.databases.VaultThumbsDatabase
import java.io.File

// Export/import of the vault tile cache (vault_thumbs.db) so a session warmed up on good
// Wi-Fi survives reinstalls or can be prepared on another device. Both run off the main
// thread and answer on it.

private const val TAG = "VaultDbg"
private const val DB_NAME = "vault_thumbs.db"

fun exportVaultThumbDb(context: Context, uri: Uri, onResult: (Boolean) -> Unit) {
    val appContext = context.applicationContext
    Thread {
        var ok = false
        try {
            // fold the WAL back into the main file so the exported single file is complete.
            // Room's SupportSQLiteDatabase wrapper exposes neither rawQuery nor the inner
            // framework db, and execSQL rejects result-returning statements, so checkpoint
            // through a throwaway second connection (legal in WAL mode).
            val file = appContext.getDatabasePath(DB_NAME)
            if (file.exists()) {
                try {
                    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
                        .use { it.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c -> c.moveToFirst() } }
                } catch (e: Exception) {
                    // a stale-but-valid snapshot is still worth copying
                    Log.d(TAG, "thumb db checkpoint skipped", e)
                }
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    ok = true
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "thumb db export failed", e)
        }
        Handler(Looper.getMainLooper()).post { onResult(ok) }
    }.apply { name = "vault-thumb-export" }.start()
}

fun importVaultThumbDb(context: Context, uri: Uri, onResult: (Boolean) -> Unit) {
    val appContext = context.applicationContext
    Thread {
        var ok = false
        try {
            val temp = File(appContext.cacheDir, "vault_thumbs_import.db")
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { input.copyTo(it) }
            }
            if (temp.exists() && isValidThumbDb(temp)) {
                VaultThumbsDatabase.destroyInstance()
                val target = appContext.getDatabasePath(DB_NAME)
                File("${target.path}-wal").delete()
                File("${target.path}-shm").delete()
                target.delete()
                temp.copyTo(target, overwrite = true)
                ok = true
            }
            temp.delete()
        } catch (e: Exception) {
            Log.d(TAG, "thumb db import failed", e)
        }
        if (!ok) {
            // the swap may have been interrupted after destroy: the next loader needs a live db
            try {
                VaultThumbsDatabase.getInstance(appContext)
            } catch (ignored: Exception) {
            }
        }
        Handler(Looper.getMainLooper()).post { onResult(ok) }
    }.apply { name = "vault-thumb-import" }.start()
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
