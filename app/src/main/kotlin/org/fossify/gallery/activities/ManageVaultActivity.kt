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
import org.fossify.gallery.adapters.VaultRootsAdapter
import org.fossify.gallery.databinding.ActivityManageVaultBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.directoryDB
import org.fossify.gallery.extensions.mediaDB
import org.fossify.gallery.helpers.VaultManager
import org.fossify.gallery.helpers.VaultRoot

// Settings > Manage vaults: shows which SAF trees (Cryptomator vault folders) are
// connected, lets you add one (system tree picker) or disconnect them. The row label
// is the provider's display name for the picked document ("Foto", or the vault name
// like "mycloud" when the whole Cryptomator root was picked).
class ManageVaultActivity : SimpleActivity(), RefreshRecyclerViewListener {

    private val binding by viewBinding(ActivityManageVaultBinding::inflate)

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
        updateVaults()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        updateVaults()
        setupOptionsMenu()
        binding.manageVaultToolbar.title = getString(R.string.manage_vaults)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.manageVaultAppbar),
            padBottomSystem = listOf(binding.manageVaultList)
        )
        setupMaterialScrollListener(binding.manageVaultList, binding.manageVaultAppbar)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageVaultAppbar, NavigationIcon.Arrow)
    }

    private fun updateVaults() {
        val roots = ArrayList(config.vaultRoots)
        binding.manageVaultPlaceholder.apply {
            beVisibleIf(roots.isEmpty())
            setTextColor(getProperTextColor())
        }

        val adapter = VaultRootsAdapter(this, roots, this, binding.manageVaultList) { removed ->
            disconnectVaults(removed)
        }
        binding.manageVaultList.adapter = adapter
    }

    private fun setupOptionsMenu() {
        binding.manageVaultToolbar.inflateMenu(R.menu.menu_manage_vault)
        binding.manageVaultToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_vault -> vaultPicker.launch(null)
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun refreshItems() {
        updateVaults()
    }

    // releasing the persisted uri permission is enough to cut the vault off; the cached
    // fake-path rows are dropped too so nothing dangles until the tree is re-added
    private fun disconnectVaults(roots: ArrayList<VaultRoot>) {
        val vaultManager = VaultManager(this)
        roots.forEach { root ->
            vaultManager.releasePersistedPermission(root)
            config.removeVaultRoot(root.treeUri)
        }

        ensureBackgroundThread {
            roots.forEach { root ->
                mediaDB.deleteMediaUnderPath("${root.basePath}/%")
                directoryDB.deleteDirPath(root.basePath)
                directoryDB.deleteDirsUnderPath("${root.basePath}/%")
                VaultManager(this).clearPersistedStatsUnder(root.basePath)
            }
        }
        VaultManager.clearCache()
        vaultManager.clearTreeObservers()
        updateVaults()
    }
}
