package io.heckel.ntfy.ui

import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.SubscriptionGroup

/**
 * Rows rendered by [MainAdapter]. A group (or the "Ungrouped" section) is drawn as a single
 * rounded card: the header has rounded top corners, the last item rounded bottom corners, and
 * everything in between is a plain rectangle.
 *
 * When no groups exist, the list consists only of [Item] rows with [Item.insideCard] = false and
 * looks exactly like the ungrouped list used before groups were introduced.
 */
sealed class MainRow {
    abstract val key: String

    data class Header(
        val groupId: Long?, // null = "Ungrouped" section
        val name: String,
        val topicCount: Int,
        val newCount: Int,
        val collapsed: Boolean
    ) : MainRow() {
        override val key: String
            get() = if (groupId == null) "header-ungrouped" else "header-$groupId"
    }

    data class Item(
        val subscription: Subscription,
        val firstInSection: Boolean,
        val lastInSection: Boolean,
        val insideCard: Boolean
    ) : MainRow() {
        override val key: String
            get() = "subscription-${subscription.id}"
    }
}

/**
 * Turns the flat subscription list and the user-defined groups into the rows of the main list.
 *
 * Kept free of Android dependencies so it can be unit tested on the JVM.
 */
object MainRowBuilder {
    const val UNGROUPED_KEY = "ungrouped"

    fun groupKey(groupId: Long?): String = if (groupId == null) UNGROUPED_KEY else "group:$groupId"

    fun build(
        subscriptions: List<Subscription>,
        groups: List<SubscriptionGroup>,
        ungroupedLabel: String,
        collapsedKeys: Set<String>,
        ungroupedPosition: Int = Int.MAX_VALUE
    ): List<MainRow> {
        // Without groups the list is flat, exactly like before groups were introduced.
        if (groups.isEmpty()) {
            return subscriptions.mapIndexed { index, subscription ->
                MainRow.Item(
                    subscription,
                    firstInSection = index == 0,
                    lastInSection = index == subscriptions.size - 1,
                    insideCard = false
                )
            }
        }

        val knownGroupIds = groups.map { it.id }.toSet()
        val subscriptionsByGroup = subscriptions.groupBy { it.groupId }

        // Subscriptions whose group was deleted (or that never had one) go into "Ungrouped".
        val ungrouped = subscriptions.filter { subscription ->
            val groupId = subscription.groupId
            groupId == null || groupId !in knownGroupIds
        }

        // The "Ungrouped" section can be placed anywhere between (or after) the real groups.
        val position = ungroupedPosition.coerceIn(0, groups.size)
        val rows = mutableListOf<MainRow>()
        groups.forEachIndexed { index, group ->
            if (index == position) {
                appendSection(rows, null, ungroupedLabel, ungrouped, collapsedKeys)
            }
            val groupSubscriptions = subscriptionsByGroup[group.id].orEmpty()
            if (groupSubscriptions.isNotEmpty()) {
                appendSection(rows, group.id, group.name, groupSubscriptions, collapsedKeys)
            }
        }
        if (position == groups.size) {
            appendSection(rows, null, ungroupedLabel, ungrouped, collapsedKeys)
        }
        return rows
    }

    private fun appendSection(
        rows: MutableList<MainRow>,
        groupId: Long?,
        name: String,
        subscriptions: List<Subscription>,
        collapsedKeys: Set<String>
    ) {
        if (subscriptions.isEmpty()) {
            return
        }
        val collapsed = collapsedKeys.contains(groupKey(groupId))
        rows.add(MainRow.Header(groupId, name, subscriptions.size, subscriptions.sumOf { it.newCount }, collapsed))
        if (!collapsed) {
            subscriptions.forEachIndexed { index, subscription ->
                rows.add(
                    MainRow.Item(
                        subscription,
                        firstInSection = index == 0,
                        lastInSection = index == subscriptions.size - 1,
                        insideCard = true
                    )
                )
            }
        }
    }
}
