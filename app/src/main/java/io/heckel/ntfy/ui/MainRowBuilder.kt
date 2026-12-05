package io.heckel.ntfy.ui

import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.SubscriptionGroup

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
        collapsedKeys: Set<String>
    ): List<MainRow> {
        // Without groups the list is flat, exactly like before groups were introduced.
        if (groups.isEmpty()) {
            return subscriptions.map { MainRow.Item(it) }
        }

        val knownGroupIds = groups.map { it.id }.toSet()
        val subscriptionsByGroup = subscriptions.groupBy { it.groupId }
        val rows = mutableListOf<MainRow>()
        groups.forEach { group ->
            val groupSubscriptions = subscriptionsByGroup[group.id].orEmpty()
            if (groupSubscriptions.isNotEmpty()) {
                rows.appendGroupRows(group.id, group.name, groupSubscriptions, collapsedKeys)
            }
        }

        // Subscriptions whose group was deleted (or that never had one) go into "Ungrouped".
        val ungrouped = subscriptions.filter { subscription ->
            val groupId = subscription.groupId
            groupId == null || groupId !in knownGroupIds
        }
        if (ungrouped.isNotEmpty()) {
            rows.appendGroupRows(null, ungroupedLabel, ungrouped, collapsedKeys)
        }
        return rows
    }

    private fun MutableList<MainRow>.appendGroupRows(
        groupId: Long?,
        name: String,
        subscriptions: List<Subscription>,
        collapsedKeys: Set<String>
    ) {
        val collapsed = collapsedKeys.contains(groupKey(groupId))
        add(MainRow.Header(groupId, name, subscriptions.size, subscriptions.sumOf { it.newCount }, collapsed))
        if (!collapsed) {
            subscriptions.forEach { add(MainRow.Item(it)) }
        }
    }
}
