package io.heckel.ntfy.ui

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.ConnectionState
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.displayName
import io.heckel.ntfy.util.readBitmapFromUriOrNull
import java.text.DateFormat
import java.util.*

class MainAdapter(
    private val repository: Repository,
    private val onClick: (Subscription) -> Unit,
    private val onLongClick: (Subscription) -> Unit,
    private val onHeaderClick: (Long?) -> Unit,
    private val countDrawable: Drawable,
    private val onPrimaryColor: Int
) :
    ListAdapter<MainRow, RecyclerView.ViewHolder>(TopicDiffCallback) {
    val selected = mutableSetOf<Long>() // Subscription IDs

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is MainRow.Header -> TYPE_HEADER
            is MainRow.Item -> TYPE_ITEM
        }
    }

    /* Creates and inflates view and returns the matching view holder. */
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            val view = inflater.inflate(R.layout.fragment_main_group_header, parent, false)
            GroupHeaderViewHolder(view, onHeaderClick)
        } else {
            val view = inflater.inflate(R.layout.fragment_main_item, parent, false)
            SubscriptionViewHolder(view, repository, selected, onClick, onLongClick, countDrawable, onPrimaryColor)
        }
    }

    /* Gets current row and uses it to bind view. */
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is MainRow.Header -> (holder as GroupHeaderViewHolder).bind(row)
            is MainRow.Item -> (holder as SubscriptionViewHolder).bind(row)
        }
    }

    fun toggleSelection(subscriptionId: Long) {
        if (selected.contains(subscriptionId)) {
            selected.remove(subscriptionId)
        } else {
            selected.add(subscriptionId)
        }

        if (selected.isNotEmpty()) {
            val subscriptionPosition = currentList.indexOfFirst { row ->
                row is MainRow.Item && row.subscription.id == subscriptionId
            }
            if (subscriptionPosition >= 0) {
                notifyItemChanged(subscriptionPosition)
            }
        }
    }

    /* ViewHolder for group headers, with expand/collapse arrow. */
    class GroupHeaderViewHolder(
        itemView: View,
        private val onHeaderClick: (Long?) -> Unit
    ) : RecyclerView.ViewHolder(itemView) {
        private val nameView: TextView = itemView.findViewById(R.id.main_group_header_text)
        private val countView: TextView = itemView.findViewById(R.id.main_group_header_count)
        private val arrowView: ImageView = itemView.findViewById(R.id.main_group_header_arrow)

        fun bind(row: MainRow.Header) {
            val context: Context = itemView.context
            nameView.text = row.name
            val count = context.resources.getQuantityString(
                R.plurals.main_group_header_count,
                row.topicCount,
                row.topicCount
            )
            countView.text = if (row.newCount > 0) {
                context.getString(
                    R.string.main_group_header_count_with_new,
                    count,
                    context.resources.getQuantityString(
                        R.plurals.main_group_header_new_count,
                        row.newCount,
                        row.newCount
                    )
                )
            } else {
                count
            }
            arrowView.rotation = if (row.collapsed) 180f else 0f

            // The header is the top of the card; a collapsed header is the whole card.
            applyCardBackground(
                itemView,
                topRounded = true,
                bottomRounded = row.collapsed,
                insideCard = true,
                selected = false
            )
            itemView.setOnClickListener { onHeaderClick(row.groupId) }
        }
    }

    /* ViewHolder for Topic, takes in the inflated view and the onClick behavior. */
    class SubscriptionViewHolder(
        itemView: View,
        private val repository: Repository,
        private val selected: Set<Long>,
        val onClick: (Subscription) -> Unit,
        val onLongClick: (Subscription) -> Unit,
        private val countDrawable: Drawable,
        private val onPrimaryColor: Int
    ) :
        RecyclerView.ViewHolder(itemView) {
        private var subscription: Subscription? = null
        private val context: Context = itemView.context
        private val imageView: ImageView = itemView.findViewById(R.id.main_item_image)
        private val nameView: TextView = itemView.findViewById(R.id.main_item_text)
        private val statusView: TextView = itemView.findViewById(R.id.main_item_status)
        private val dateView: TextView = itemView.findViewById(R.id.main_item_date)
        private val dividerView: View = itemView.findViewById(R.id.main_item_divider)
        private val connectionErrorImageView: View = itemView.findViewById(R.id.main_item_connection_error_image)
        private val notificationDisabledUntilImageView: View = itemView.findViewById(R.id.main_item_notification_disabled_until_image)
        private val notificationDisabledForeverImageView: View = itemView.findViewById(R.id.main_item_notification_disabled_forever_image)
        private val instantImageView: View = itemView.findViewById(R.id.main_item_instant_image)
        private val newItemsView: TextView = itemView.findViewById(R.id.main_item_new)
        private val appBaseUrl = context.getString(R.string.app_base_url)

        fun bind(row: MainRow.Item) {
            val subscription = row.subscription
            this.subscription = subscription
            val isUnifiedPush = subscription.upAppId != null
            var statusMessage = if (isUnifiedPush) {
                context.getString(R.string.main_item_status_unified_push, subscription.upAppId)
            } else if (subscription.totalCount == 1) {
                context.getString(R.string.main_item_status_text_one, subscription.totalCount)
            } else {
                context.getString(R.string.main_item_status_text_not_one, subscription.totalCount)
            }
            if (subscription.instant && subscription.connectionDetails.state == ConnectionState.CONNECTING) {
                statusMessage += ", " + context.getString(R.string.main_item_status_reconnecting)
            }
            val date = Date(subscription.lastActive * 1000)
            val dateStr = DateFormat.getDateInstance(DateFormat.SHORT).format(date)
            val moreThanOneDay = System.currentTimeMillis()/1000 - subscription.lastActive > 24 * 60 * 60
            val sameDay = dateStr == DateFormat.getDateInstance(DateFormat.SHORT).format(Date()) // Omg this is horrible
            val dateText = if (subscription.lastActive == 0L) {
                ""
            } else if (sameDay) {
                DateFormat.getTimeInstance(DateFormat.SHORT).format(date)
            } else if (!moreThanOneDay) {
                context.getString(R.string.main_item_date_yesterday)
            } else {
                dateStr
            }
            val globalMutedUntil = repository.getGlobalMutedUntil()
            val showMutedForeverIcon = (subscription.mutedUntil == 1L || globalMutedUntil == 1L) && !isUnifiedPush
            val showMutedUntilIcon = !showMutedForeverIcon && (subscription.mutedUntil > 1L || globalMutedUntil > 1L) && !isUnifiedPush
            if (subscription.icon != null) {
                imageView.setImageBitmap(subscription.icon.readBitmapFromUriOrNull(context))
            } else {
                imageView.setImageResource(R.drawable.ic_sms_gray_24dp)
            }
            nameView.text = displayName(appBaseUrl, subscription)
            statusView.text = statusMessage
            dateView.text = dateText
            dateView.visibility = View.VISIBLE
            val showConnectionError = subscription.instant && subscription.connectionDetails.hasError()
            connectionErrorImageView.visibility = if (showConnectionError) View.VISIBLE else View.GONE
            notificationDisabledUntilImageView.visibility = if (showMutedUntilIcon) View.VISIBLE else View.GONE
            notificationDisabledForeverImageView.visibility = if (showMutedForeverIcon) View.VISIBLE else View.GONE
            instantImageView.visibility = if (subscription.instant && BuildConfig.FIREBASE_AVAILABLE) View.VISIBLE else View.GONE
            if (isUnifiedPush || subscription.newCount == 0) {
                newItemsView.visibility = View.GONE
            } else {
                newItemsView.visibility = View.VISIBLE
                newItemsView.text = if (subscription.newCount <= 99) subscription.newCount.toString() else "99+"
                newItemsView.setTextColor(onPrimaryColor)
                newItemsView.background = countDrawable
            }
            itemView.setOnClickListener { onClick(subscription) }
            itemView.setOnLongClickListener { onLongClick(subscription); true }

            dividerView.visibility = if (row.insideCard && !row.firstInSection) View.VISIBLE else View.GONE
            applyCardBackground(
                itemView,
                topRounded = false,
                bottomRounded = row.lastInSection,
                insideCard = row.insideCard,
                selected = selected.contains(subscription.id)
            )
        }
    }

    object TopicDiffCallback : DiffUtil.ItemCallback<MainRow>() {
        override fun areItemsTheSame(oldItem: MainRow, newItem: MainRow): Boolean {
            return oldItem.key == newItem.key
        }

        override fun areContentsTheSame(oldItem: MainRow, newItem: MainRow): Boolean {
            return oldItem == newItem
        }
    }

    companion object {
        const val TAG = "NtfyMainAdapter"
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
        private const val CARD_RADIUS_DP = 16f
        private const val CARD_HORIZONTAL_MARGIN_DP = 12f

        /**
         * Rows of a group are drawn as one continuous rounded card: the header rounds the top,
         * the last item rounds the bottom, and everything in between stays square.
         */
        private fun applyCardBackground(
            view: View,
            topRounded: Boolean,
            bottomRounded: Boolean,
            insideCard: Boolean,
            selected: Boolean
        ) {
            val context = view.context
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (params != null) {
                val margin = if (insideCard) dp(context, CARD_HORIZONTAL_MARGIN_DP) else 0
                params.marginStart = margin
                params.marginEnd = margin
                view.layoutParams = params
            }

            if (!insideCard) {
                view.clipToOutline = false
                view.background = if (selected) {
                    ColorDrawable(Colors.itemSelectedBackground(context))
                } else {
                    null
                }
                return
            }

            val radius = dp(context, CARD_RADIUS_DP).toFloat()
            val color = if (selected) {
                Colors.groupCardSelectedBackgroundColor(context)
            } else {
                Colors.groupCardBackgroundColor(context)
            }
            val background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color)
                cornerRadii = floatArrayOf(
                    if (topRounded) radius else 0f,
                    if (topRounded) radius else 0f,
                    if (topRounded) radius else 0f,
                    if (topRounded) radius else 0f,
                    if (bottomRounded) radius else 0f,
                    if (bottomRounded) radius else 0f,
                    if (bottomRounded) radius else 0f,
                    if (bottomRounded) radius else 0f
                )
            }
            view.background = background
            view.clipToOutline = true
        }

        private fun dp(context: Context, value: Float): Int {
            return (value * context.resources.displayMetrics.density).toInt()
        }
    }
}
