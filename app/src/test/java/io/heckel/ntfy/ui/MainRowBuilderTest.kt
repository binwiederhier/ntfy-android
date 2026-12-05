package io.heckel.ntfy.ui

import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.SubscriptionGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainRowBuilderTest {
    private val ungroupedLabel = "Ungrouped"

    private fun subscription(id: Long, groupId: Long? = null, newCount: Int = 0): Subscription {
        return Subscription(
            id = id,
            baseUrl = "https://ntfy.sh",
            topic = "topic$id",
            instant = false,
            mutedUntil = 0,
            minPriority = Repository.MIN_PRIORITY_USE_GLOBAL,
            autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
            insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
            lastNotificationId = null,
            icon = null,
            upAppId = null,
            upConnectorToken = null,
            displayName = null,
            dedicatedChannels = false,
            groupId = groupId,
            totalCount = 1,
            newCount = newCount,
            lastActive = 0
        )
    }

    private fun group(id: Long, name: String, sortOrder: Int = 0) =
        SubscriptionGroup(id = id, name = name, sortOrder = sortOrder)

    @Test
    fun noGroups_keepsFlatListInOriginalOrder() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(subscription(1), subscription(2)),
            groups = emptyList(),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet()
        )

        assertEquals(listOf("subscription-1", "subscription-2"), rows.map { it.key })
        assertTrue(rows.all { row -> row is MainRow.Item && !row.insideCard })
    }

    @Test
    fun groups_areRenderedInOrderWithUngroupedLast() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(
                subscription(1, groupId = 20),
                subscription(2, groupId = 10, newCount = 2),
                subscription(3),
                subscription(4, groupId = 99) // Unknown group -> ungrouped
            ),
            groups = listOf(group(10, "Work"), group(20, "Home")),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet()
        )

        assertEquals(
            listOf(
                "header-10", "subscription-2",
                "header-20", "subscription-1",
                "header-ungrouped", "subscription-3", "subscription-4"
            ),
            rows.map { it.key }
        )
        val workHeader = rows.first() as MainRow.Header
        assertEquals("Work", workHeader.name)
        assertEquals(1, workHeader.topicCount)
        assertEquals(2, workHeader.newCount)
        assertFalse(workHeader.collapsed)
        assertEquals(ungroupedLabel, (rows[4] as MainRow.Header).name)
        assertEquals(2, (rows[4] as MainRow.Header).topicCount)

        // The whole section is one card: first item rounds the top via the header, last item the bottom.
        val workItem = rows[1] as MainRow.Item
        assertTrue(workItem.insideCard)
        assertTrue(workItem.firstInSection)
        assertTrue(workItem.lastInSection)
    }

    @Test
    fun ungroupedSection_canBePlacedBetweenGroups() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(
                subscription(1, groupId = 10),
                subscription(2),
                subscription(3, groupId = 20)
            ),
            groups = listOf(group(10, "Work", sortOrder = 0), group(20, "Home", sortOrder = 1)),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet(),
            ungroupedPosition = 1
        )

        assertEquals(
            listOf(
                "header-10", "subscription-1",
                "header-ungrouped", "subscription-2",
                "header-20", "subscription-3"
            ),
            rows.map { it.key }
        )
    }

    @Test
    fun ungroupedPosition_isClampedToNumberOfGroups() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(subscription(1, groupId = 10), subscription(2)),
            groups = listOf(group(10, "Work")),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet(),
            ungroupedPosition = 99
        )

        assertEquals(
            listOf("header-10", "subscription-1", "header-ungrouped", "subscription-2"),
            rows.map { it.key }
        )
    }

    @Test
    fun collapsedGroup_hidesItsSubscriptionsButKeepsHeader() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(subscription(1, groupId = 10), subscription(2)),
            groups = listOf(group(10, "Work")),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = setOf(MainRowBuilder.groupKey(10))
        )

        assertEquals(
            listOf("header-10", "header-ungrouped", "subscription-2"),
            rows.map { it.key }
        )
        assertTrue((rows.first() as MainRow.Header).collapsed)
    }

    @Test
    fun emptyGroups_areNotShown() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(subscription(1)),
            groups = listOf(group(10, "Work"), group(20, "Empty")),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet()
        )

        assertEquals(listOf("header-ungrouped", "subscription-1"), rows.map { it.key })
    }

    @Test
    fun itemsInSection_markFirstAndLastForCardCorners() {
        val rows = MainRowBuilder.build(
            subscriptions = listOf(subscription(1, groupId = 10), subscription(2, groupId = 10)),
            groups = listOf(group(10, "Work")),
            ungroupedLabel = ungroupedLabel,
            collapsedKeys = emptySet()
        )

        val first = rows[1] as MainRow.Item
        val last = rows[2] as MainRow.Item
        assertTrue(first.firstInSection)
        assertFalse(first.lastInSection)
        assertFalse(last.firstInSection)
        assertTrue(last.lastInSection)
        assertTrue(first.insideCard && last.insideCard)
    }
}
