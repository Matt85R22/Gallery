package org.fossify.gallery.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.extensions.updateDirectoryPath
import org.fossify.gallery.helpers.MediaFetcher
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        android.util.Log.d("VaultDbg", "BOOTRX action=${intent.action}")
        ensureBackgroundThread {
            // vault folders are skipped on purpose: their change detection is the gated
            // folder-grid scan (stats + discovery gates); updateDirectoryPath would do one
            // full provider listing per album here
            val folders = MediaFetcher(context).getFoldersToScan().filterNot { it.startsWith(VAULT_PATH_PREFIX) }
            android.util.Log.d("VaultDbg", "BOOTRX ${folders.size} local folders")
            folders.forEach {
                context.updateDirectoryPath(it)
            }
        }
    }
}
