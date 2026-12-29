package org.fossify.gallery.activities

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.gallery.R
import org.fossify.gallery.adapters.ManageFoldersAdapter
import org.fossify.gallery.databinding.ActivityManageFoldersBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.directoryDB
import org.fossify.gallery.extensions.mediaDB
import org.fossify.gallery.helpers.VAULT_PATH_PREFIX
import org.fossify.gallery.helpers.VaultManager

class IncludedFoldersActivity : SimpleActivity(), RefreshRecyclerViewListener {

    private val binding by viewBinding(ActivityManageFoldersBinding::inflate)

    // SAF tree picker: Cryptomator (and any other document provider) shows its unlocked
    // vaults here. The uri permission is persisted, browsing happens through VaultManager.
    private val vaultPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e2: Exception) {
                toast(R.string.vault_connect_failed)
                return@registerForActivityResult
            }
        }

        val vaultManager = VaultManager(this)
        val root = vaultManager.createRoot(uri)
        if (root == null) {
            toast(R.string.vault_connect_failed)
            return@registerForActivityResult
        }

        // avoid two roots sharing the same fake base path (multiple trees on one provider)
        val takenPaths = config.vaultRoots.map { it.basePath }.toSet()
        val uniqueRoot = if (root.basePath in takenPaths) {
            var i = 2
            var candidate = "${root.basePath}$i"
            while (candidate in takenPaths) {
                i++
                candidate = "${root.basePath}$i"
            }
            root.copy(basePath = candidate)
        } else {
            root
        }

        config.addVaultRoot(uniqueRoot)
        VaultManager.clearCache()
        vaultManager.clearTreeObservers()
        toast(R.string.vault_connected)
        updateFolders()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        updateFolders()
        setupOptionsMenu()
        binding.manageFoldersToolbar.title = getString(R.string.include_folders)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.manageFoldersAppbar),
            padBottomSystem = listOf(binding.manageFoldersList)
        )
        setupMaterialScrollListener(binding.manageFoldersList, binding.manageFoldersAppbar)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageFoldersAppbar, NavigationIcon.Arrow)
    }

    private fun updateFolders() {
        val folders = ArrayList<String>()
        config.includedFolders.mapTo(folders) { it }
        binding.manageFoldersPlaceholder.apply {
            text = getString(R.string.included_activity_placeholder)
            beVisibleIf(folders.isEmpty())
            setTextColor(getProperTextColor())
        }

        val adapter = ManageFoldersAdapter(this, folders, false, this, binding.manageFoldersList) {}
        binding.manageFoldersList.adapter = adapter
    }

    private fun setupOptionsMenu() {
        binding.manageFoldersToolbar.inflateMenu(R.menu.menu_included_folders)
        binding.manageFoldersToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_folder -> addFolder()
                R.id.add_vault -> vaultPicker.launch(null)
                R.id.disconnect_vaults -> disconnectVaults()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun refreshItems() {
        updateFolders()
    }

    private fun addFolder() {
        showAddIncludedFolderDialog {
            updateFolders()
        }
    }

    private fun disconnectVaults() {
        val roots = config.vaultRoots
        if (roots.isEmpty()) {
            return
        }

        val vaultManager = VaultManager(this)
        roots.forEach { root ->
            vaultManager.releasePersistedPermission(root)
        }
        ensureBackgroundThread {
            mediaDB.deleteMediaUnderPath("$VAULT_PATH_PREFIX/%")
            directoryDB.deleteDirsUnderPath("$VAULT_PATH_PREFIX/%")
        }
        config.vaultRoots = ArrayList()
        VaultManager.clearCache()
        vaultManager.clearTreeObservers()
        updateFolders()
    }
}
