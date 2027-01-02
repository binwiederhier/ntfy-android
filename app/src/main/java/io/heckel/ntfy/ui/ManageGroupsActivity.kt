package io.heckel.ntfy.ui

import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.SubscriptionGroup
import io.heckel.ntfy.util.isDarkThemeOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Lets the user create, rename, reorder and delete subscription groups. The "Ungrouped" section is
 * listed here as well, so its position in the main list can be chosen.
 */
class ManageGroupsActivity : AppCompatActivity() {
    private lateinit var repository: Repository
    private lateinit var adapter: GroupAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manage_groups)

        repository = Repository.getInstance(this)

        val toolbarLayout = findViewById<AppBarLayout>(R.id.app_bar_drawer)
        val dynamicColors = repository.getDynamicColorsEnabled()
        val darkMode = isDarkThemeOn(this)
        val statusBarColor = Colors.statusBarNormal(this, dynamicColors, darkMode)
        val toolbarTextColor = Colors.toolbarTextColor(this, dynamicColors, darkMode)
        toolbarLayout.setBackgroundColor(statusBarColor)

        val toolbar = toolbarLayout.findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setTitleTextColor(toolbarTextColor)
        toolbar.setNavigationIconTint(toolbarTextColor)
        toolbar.overflowIcon?.setTint(toolbarTextColor)
        setSupportActionBar(toolbar)

        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars =
            Colors.shouldUseLightStatusBar(dynamicColors, darkMode)

        title = getString(R.string.manage_groups_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val groupList = findViewById<RecyclerView>(R.id.group_list)
        val noGroups = findViewById<View>(R.id.group_no_groups)
        adapter = GroupAdapter(
            onRename = { showRenameDialog(it) },
            onDelete = { showDeleteDialog(it) },
            onMoveUp = { move(it, -1) },
            onMoveDown = { move(it, 1) },
            onStartDrag = { holder -> itemTouchHelper.startDrag(holder) }
        )
        groupList.adapter = adapter
        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) {
                    return false
                }
                return adapter.moveRow(from, to)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.let { view ->
                        view.alpha = 0.7f
                        view.elevation = 6f * resources.displayMetrics.density
                    }
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1f
                viewHolder.itemView.elevation = 0f
                persistOrder()
            }
        })
        itemTouchHelper.attachToRecyclerView(groupList)

        findViewById<FloatingActionButton>(R.id.group_add_fab).setOnClickListener {
            showCreateDialog()
        }

        repository.getGroupsLiveData().observe(this) { groups ->
            val list = groups ?: emptyList()
            val rows = buildRows(list)
            adapter.submitRows(rows)
            val noRealGroups = rows.none { it is ManageItem.Group }
            noGroups.visibility = if (noRealGroups) View.VISIBLE else View.GONE
            groupList.visibility = if (noRealGroups) View.GONE else View.VISIBLE
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /**
     * Interleaves the "Ungrouped" row with the real groups. The stored position is clamped to the
     * current number of groups, so it stays valid when groups are added or deleted.
     */
    private fun buildRows(groups: List<SubscriptionGroup>): List<ManageItem> {
        // Never hide the Ungrouped row in the manager, even if there are no ungrouped topics.
        val position = repository.getUngroupedPosition().coerceIn(0, groups.size)
        val rows = mutableListOf<ManageItem>()
        groups.forEachIndexed { index, group ->
            if (index == position) {
                rows.add(ManageItem.Ungrouped)
            }
            rows.add(ManageItem.Group(group))
        }
        if (position == groups.size) {
            rows.add(ManageItem.Ungrouped)
        }
        return rows
    }

    private fun showCreateDialog() {
        GroupDialogs.showNameDialog(
            context = this,
            titleRes = R.string.group_dialog_title_new,
            initialName = null,
            existingNames = adapter.items.filterIsInstance<ManageItem.Group>().map { it.group.name }
        ) { name ->
            lifecycleScope.launch(Dispatchers.IO) {
                val groupCount = adapter.items.count { it is ManageItem.Group }
                val ungroupedWasLast = repository.getUngroupedPosition() >= groupCount
                repository.addGroup(name)
                // Keep the Ungrouped section at the bottom if it was there before.
                if (ungroupedWasLast) {
                    repository.setUngroupedPosition(groupCount + 1)
                }
            }
        }
    }

    private fun showRenameDialog(group: SubscriptionGroup) {
        val otherNames = adapter.items
            .filterIsInstance<ManageItem.Group>()
            .filter { it.group.id != group.id }
            .map { it.group.name }
        GroupDialogs.showNameDialog(
            context = this,
            titleRes = R.string.group_dialog_title_rename,
            initialName = group.name,
            existingNames = otherNames
        ) { name ->
            lifecycleScope.launch(Dispatchers.IO) {
                repository.renameGroup(group.id, name)
            }
        }
    }

    private fun showDeleteDialog(group: SubscriptionGroup) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.group_delete_title)
            .setMessage(getString(R.string.group_delete_message, group.name))
            .setPositiveButton(R.string.group_delete_confirm) { _, _ ->
                val groupIndex = adapter.items.indexOfFirst { item ->
                    item is ManageItem.Group && item.group.id == group.id
                }
                val ungroupedIndex = adapter.items.indexOfFirst { it is ManageItem.Ungrouped }
                val deletedBeforeUngrouped = groupIndex in 0 until ungroupedIndex
                lifecycleScope.launch(Dispatchers.IO) {
                    repository.removeGroup(group.id)
                    if (deletedBeforeUngrouped) {
                        repository.setUngroupedPosition(ungroupedIndex - 1)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun move(item: ManageItem, delta: Int) {
        val rows = adapter.items
        val index = rows.indexOfFirst { it.key == item.key }
        val target = index + delta
        if (index < 0 || target < 0 || target >= rows.size) {
            return
        }
        adapter.moveRow(index, target)
        persistOrder()
    }

    /** Persists both the real group order and the position of the Ungrouped section. */
    private fun persistOrder() {
        adapter.refreshPositions()
        val rows = adapter.items
        val ungroupedIndex = rows.indexOfFirst { it is ManageItem.Ungrouped }
        val groups = rows.filterIsInstance<ManageItem.Group>()
            .mapIndexed { order, row -> row.group.copy(sortOrder = order) }
        lifecycleScope.launch(Dispatchers.IO) {
            repository.setUngroupedPosition(ungroupedIndex)
            repository.reorderGroups(groups)
        }
    }

    companion object {
        const val TAG = "NtfyManageGroups"
    }
}
