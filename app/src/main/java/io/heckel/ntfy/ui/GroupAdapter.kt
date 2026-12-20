package io.heckel.ntfy.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.heckel.ntfy.R
import io.heckel.ntfy.db.SubscriptionGroup

/**
 * One row of the "Manage groups" screen. Besides the real groups, the screen also lists the
 * "Ungrouped" section so that its position in the main list can be chosen.
 */
sealed class ManageItem {
    abstract val key: String

    data class Group(val group: SubscriptionGroup) : ManageItem() {
        override val key: String
            get() = "group-${group.id}"
    }

    object Ungrouped : ManageItem() {
        override val key: String
            get() = "ungrouped"
    }
}

class GroupAdapter(
    private val onRename: (SubscriptionGroup) -> Unit,
    private val onDelete: (SubscriptionGroup) -> Unit,
    private val onMoveUp: (ManageItem) -> Unit,
    private val onMoveDown: (ManageItem) -> Unit
) : ListAdapter<ManageItem, GroupAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.fragment_group_item, parent, false)
        return ViewHolder(view, onRename, onDelete, onMoveUp, onMoveDown)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position), position, itemCount)
    }

    class ViewHolder(
        itemView: View,
        private val onRename: (SubscriptionGroup) -> Unit,
        private val onDelete: (SubscriptionGroup) -> Unit,
        private val onMoveUp: (ManageItem) -> Unit,
        private val onMoveDown: (ManageItem) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {
        private val nameView: TextView = itemView.findViewById(R.id.group_item_name)
        private val summaryView: TextView = itemView.findViewById(R.id.group_item_summary)
        private val upButton: ImageButton = itemView.findViewById(R.id.group_item_up)
        private val downButton: ImageButton = itemView.findViewById(R.id.group_item_down)
        private val deleteButton: ImageButton = itemView.findViewById(R.id.group_item_delete)

        fun bind(item: ManageItem, position: Int, count: Int) {
            when (item) {
                is ManageItem.Group -> {
                    nameView.text = item.group.name
                    summaryView.visibility = View.GONE
                    itemView.isClickable = true
                    itemView.setOnClickListener { onRename(item.group) }
                    deleteButton.visibility = View.VISIBLE
                    deleteButton.setOnClickListener { onDelete(item.group) }
                }
                ManageItem.Ungrouped -> {
                    nameView.text = itemView.context.getString(R.string.main_group_ungrouped)
                    summaryView.text = itemView.context.getString(R.string.manage_groups_ungrouped_summary)
                    summaryView.visibility = View.VISIBLE
                    itemView.isClickable = false
                    itemView.setOnClickListener(null)
                    deleteButton.visibility = View.GONE
                }
            }

            val canMoveUp = position > 0
            val canMoveDown = position < count - 1
            upButton.isEnabled = canMoveUp
            upButton.alpha = if (canMoveUp) 1f else 0.3f
            downButton.isEnabled = canMoveDown
            downButton.alpha = if (canMoveDown) 1f else 0.3f

            upButton.setOnClickListener { onMoveUp(item) }
            downButton.setOnClickListener { onMoveDown(item) }
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<ManageItem>() {
        override fun areItemsTheSame(oldItem: ManageItem, newItem: ManageItem): Boolean {
            return oldItem.key == newItem.key
        }

        override fun areContentsTheSame(oldItem: ManageItem, newItem: ManageItem): Boolean {
            return oldItem == newItem
        }
    }
}
