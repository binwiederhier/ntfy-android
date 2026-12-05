package io.heckel.ntfy.ui

import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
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
 * Lets the user create, rename, reorder and delete subscription groups.
 */
class ManageGroupsActivity : AppCompatActivity() {
    private lateinit var repository: Repository
    private lateinit var adapter: GroupAdapter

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
            onMoveDown = { move(it, 1) }
        )
        groupList.adapter = adapter

        findViewById<FloatingActionButton>(R.id.group_add_fab).setOnClickListener {
            showCreateDialog()
        }

        repository.getGroupsLiveData().observe(this) { groups ->
            val list = groups ?: emptyList()
            adapter.submitList(list)
            val empty = list.isEmpty()
            noGroups.visibility = if (empty) View.VISIBLE else View.GONE
            groupList.visibility = if (empty) View.GONE else View.VISIBLE
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun showCreateDialog() {
        GroupDialogs.showNameDialog(
            context = this,
            titleRes = R.string.group_dialog_title_new,
            initialName = null,
            existingNames = adapter.currentList.map { it.name }
        ) { name ->
            lifecycleScope.launch(Dispatchers.IO) {
                repository.addGroup(name)
            }
        }
    }

    private fun showRenameDialog(group: SubscriptionGroup) {
        val otherNames = adapter.currentList.filter { it.id != group.id }.map { it.name }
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
                lifecycleScope.launch(Dispatchers.IO) {
                    repository.removeGroup(group.id)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun move(group: SubscriptionGroup, delta: Int) {
        val groups = adapter.currentList.toMutableList()
        val index = groups.indexOfFirst { it.id == group.id }
        val target = index + delta
        if (index < 0 || target < 0 || target >= groups.size) {
            return
        }
        groups.add(target, groups.removeAt(index))
        val reordered = groups.mapIndexed { i, g -> g.copy(sortOrder = i) }
        lifecycleScope.launch(Dispatchers.IO) {
            repository.reorderGroups(reordered)
        }
    }

    companion object {
        const val TAG = "NtfyManageGroups"
    }
}
