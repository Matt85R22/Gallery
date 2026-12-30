package org.fossify.gallery.adapters

import android.view.*
import androidx.appcompat.widget.PopupMenu
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.adapters.MyRecyclerViewAdapter
import org.fossify.commons.extensions.getPopupMenuTheme
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupViewBackground
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.commons.views.MyRecyclerView
import org.fossify.gallery.databinding.ItemManageFolderBinding
import org.fossify.gallery.helpers.VaultRoot

// Connected SAF trees (Cryptomator vaults), shown by their provider display name
// (e.g. "Foto" or the vault name "mycloud"); the popup only offers removal, which
// the activity turns into a disconnect (release uri permission + drop cached rows).
class VaultRootsAdapter(
    activity: BaseSimpleActivity, var roots: ArrayList<VaultRoot>, val listener: RefreshRecyclerViewListener?,
    recyclerView: MyRecyclerView, val onRemove: (ArrayList<VaultRoot>) -> Unit
) : MyRecyclerViewAdapter(activity, recyclerView, {}) {

    init {
        setupDragListener(true)
    }

    override fun getActionMenuId() = org.fossify.commons.R.menu.cab_remove_only

    override fun prepareActionMode(menu: Menu) {}

    override fun actionItemPressed(id: Int) {
        when (id) {
            org.fossify.commons.R.id.cab_remove -> removeSelection()
        }
    }

    override fun getSelectableItemCount() = roots.size

    override fun getIsItemSelectable(position: Int) = true

    override fun getItemSelectionKey(position: Int) = roots.getOrNull(position)?.treeUri?.hashCode()

    override fun getItemKeyPosition(key: Int) = roots.indexOfFirst { it.treeUri.hashCode() == key }

    override fun onActionModeCreated() {}

    override fun onActionModeDestroyed() {}

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return createViewHolder(ItemManageFolderBinding.inflate(layoutInflater, parent, false).root)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val root = roots[position]
        holder.bindView(root, true, true) { itemView, adapterPosition ->
            setupView(itemView, root)
        }
        bindViewHolder(holder)
    }

    override fun getItemCount() = roots.size

    private fun getSelectedItems() = roots.filter { selectedKeys.contains(it.treeUri.hashCode()) } as ArrayList<VaultRoot>

    private fun setupView(view: View, vaultRoot: VaultRoot) {
        ItemManageFolderBinding.bind(view).apply {
            root.setupViewBackground(activity)
            manageFolderHolder.isSelected = selectedKeys.contains(vaultRoot.treeUri.hashCode())
            manageFolderTitle.apply {
                text = vaultRoot.label
                setTextColor(context.getProperTextColor())
            }

            overflowMenuIcon.drawable.apply {
                mutate()
                setTint(activity.getProperTextColor())
            }

            overflowMenuIcon.setOnClickListener {
                showPopupMenu(overflowMenuAnchor, vaultRoot)
            }
        }
    }

    private fun showPopupMenu(view: View, root: VaultRoot) {
        finishActMode()
        val theme = activity.getPopupMenuTheme()
        val contextTheme = ContextThemeWrapper(activity, theme)

        PopupMenu(contextTheme, view, Gravity.END).apply {
            inflate(getActionMenuId())
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    org.fossify.commons.R.id.cab_remove -> {
                        selectedKeys.clear()
                        selectedKeys.add(root.treeUri.hashCode())
                        removeSelection()
                    }
                }
                true
            }
            show()
        }
    }

    private fun removeSelection() {
        val removeRoots = getSelectedItems()
        val positions = getSelectedItemPositions()

        onRemove(removeRoots)

        roots.removeAll(removeRoots)
        removeSelectedItems(positions)
        if (roots.isEmpty()) {
            listener?.refreshItems()
        }
    }
}
