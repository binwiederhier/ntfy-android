package io.heckel.ntfy.ui

import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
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
    private val onMoveDown: (ManageItem) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
) : RecyclerView.Adapter<GroupAdapter.ViewHolder>() {

    var items: List<ManageItem> = emptyList()
        private set

    fun submitRows(rows: List<ManageItem>) {
        items = rows
        notifyDataSetChanged()
    }

    /**
     * Moves a row while dragging. The list is kept in sync locally so that the adapter can be
     * persisted once the drag ends.
     */
    fun moveRow(from: Int, to: Int): Boolean {
        if (from == to) return false
        if (from !in items.indices || to !in items.indices) return false
        val rows = items.toMutableList()
        rows.add(to, rows.removeAt(from))
        items = rows
        notifyItemMoved(from, to)
        return true
    }

    /** Re-binds all rows so position-dependent state (move buttons) is refreshed. */
    fun refreshPositions() {
        notifyItemRangeChanged(0, itemCount)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.fragment_group_item, parent, false)
        return ViewHolder(view, onRename, onDelete, onMoveUp, onMoveDown, onStartDrag)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], position, itemCount)
    }

    class ViewHolder(
        itemView: View,
        private val onRename: (SubscriptionGroup) -> Unit,
        private val onDelete: (SubscriptionGroup) -> Unit,
        private val onMoveUp: (ManageItem) -> Unit,
        private val onMoveDown: (ManageItem) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {
        private val nameView: TextView = itemView.findViewById(R.id.group_item_name)
        private val summaryView: TextView = itemView.findViewById(R.id.group_item_summary)
        private val dragHandle: ImageView = itemView.findViewById(R.id.group_item_drag)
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

            dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(this)
                }
                false
            }
        }
    }
}
