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

class GroupAdapter(
    private val onRename: (SubscriptionGroup) -> Unit,
    private val onDelete: (SubscriptionGroup) -> Unit,
    private val onMoveUp: (SubscriptionGroup) -> Unit,
    private val onMoveDown: (SubscriptionGroup) -> Unit
) : ListAdapter<SubscriptionGroup, GroupAdapter.ViewHolder>(DiffCallback) {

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
        private val onMoveUp: (SubscriptionGroup) -> Unit,
        private val onMoveDown: (SubscriptionGroup) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {
        private val nameView: TextView = itemView.findViewById(R.id.group_item_name)
        private val upButton: ImageButton = itemView.findViewById(R.id.group_item_up)
        private val downButton: ImageButton = itemView.findViewById(R.id.group_item_down)
        private val deleteButton: ImageButton = itemView.findViewById(R.id.group_item_delete)

        fun bind(group: SubscriptionGroup, position: Int, count: Int) {
            nameView.text = group.name

            val canMoveUp = position > 0
            val canMoveDown = position < count - 1
            upButton.isEnabled = canMoveUp
            upButton.alpha = if (canMoveUp) 1f else 0.3f
            downButton.isEnabled = canMoveDown
            downButton.alpha = if (canMoveDown) 1f else 0.3f

            itemView.setOnClickListener { onRename(group) }
            upButton.setOnClickListener { onMoveUp(group) }
            downButton.setOnClickListener { onMoveDown(group) }
            deleteButton.setOnClickListener { onDelete(group) }
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<SubscriptionGroup>() {
        override fun areItemsTheSame(oldItem: SubscriptionGroup, newItem: SubscriptionGroup): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: SubscriptionGroup, newItem: SubscriptionGroup): Boolean {
            return oldItem == newItem
        }
    }
}
