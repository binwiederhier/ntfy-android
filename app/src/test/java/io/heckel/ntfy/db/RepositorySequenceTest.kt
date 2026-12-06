package io.heckel.ntfy.db

import io.heckel.ntfy.msg.ApiService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositorySequenceTest {
    private val subId = 42L

    private fun notif(
        id: String,
        sequenceId: String = "seq-1",
        timestamp: Long = 1000L,
        event: String = ApiService.EVENT_MESSAGE,
        notificationId: Int = 1234,
        deleted: Boolean = false
    ) = Notification(
        id = id,
        subscriptionId = subId,
        timestamp = timestamp,
        sequenceId = sequenceId,
        title = "Title $id",
        message = "Body $id",
        contentType = "",
        encoding = "",
        notificationId = notificationId,
        priority = 3,
        tags = "",
        click = "",
        icon = null,
        actions = null,
        attachment = null,
        deleted = deleted,
        event = event
    )

    @Test
    fun addNotification_newerUpdate_replacesOlderRowAndLeavesOneActive() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))
        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1005L)))

        val active = notifDao.activeRows(subId)
        assertEquals(listOf("m2"), active.map { it.id })
        assertTrue(notifDao.get(subId, "m1")!!.deleted)
        assertEquals("m2", subDao.lastNotificationIds[subId])
    }

    @Test
    fun addNotification_sameSecondUpdate_replacesOlderRowAndLeavesOneActive() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))
        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1000L)))

        val active = notifDao.activeRows(subId)
        assertEquals(listOf("m2"), active.map { it.id })
        assertTrue(notifDao.get(subId, "m1")!!.deleted)
        assertEquals("m2", subDao.lastNotificationIds[subId])
    }

    @Test
    fun addNotification_olderOutOfOrderMessage_doesNotOverwriteNewer() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1005L)))
        assertFalse(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))

        val active = notifDao.activeRows(subId)
        assertEquals(listOf("m2"), active.map { it.id })
        assertEquals(null, notifDao.get(subId, "m1"))
        assertEquals("m2", subDao.lastNotificationIds[subId])
    }

    @Test
    fun addNotification_olderOutOfOrderMessage_doesNotResurrectDeletedNewerSequence() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1005L)))
        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "d1", timestamp = 1006L, event = ApiService.EVENT_MESSAGE_DELETE)))
        assertFalse(applyNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))

        assertTrue(notifDao.activeRows(subId).isEmpty())
        assertEquals("d1", subDao.lastNotificationIds[subId])
    }

    @Test
    fun addNotification_duplicateId_ignored() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))
        assertFalse(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L)))

        assertEquals(listOf("m1"), notifDao.activeRows(subId).map { it.id })
    }

    @Test
    fun clearAndDelete_olderOutOfOrderEvent_doesNotAffectNewerMessage() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1005L, notificationId = 777)))
        assertFalse(applyNotificationInTransaction(notifDao, subDao, notif(id = "c1", timestamp = 1001L, event = ApiService.EVENT_MESSAGE_CLEAR)))
        assertFalse(applyNotificationInTransaction(notifDao, subDao, notif(id = "d1", timestamp = 1002L, event = ApiService.EVENT_MESSAGE_DELETE)))

        val stored = notifDao.get(subId, "m2")!!
        assertFalse(stored.deleted)
        assertEquals(777, stored.notificationId)
        assertEquals("m2", subDao.lastNotificationIds[subId])
    }

    @Test
    fun clearAndDelete_sameSecondOrMissingTimestamp_appliesAndUpdatesLastId() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1005L, notificationId = 777)))
        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "c1", timestamp = 1005L, event = ApiService.EVENT_MESSAGE_CLEAR)))
        assertEquals(0, notifDao.get(subId, "m1")!!.notificationId)
        assertEquals("c1", subDao.lastNotificationIds[subId])

        assertTrue(applyNotificationInTransaction(notifDao, subDao, notif(id = "d1", timestamp = 0L, event = ApiService.EVENT_MESSAGE_DELETE)))
        assertTrue(notifDao.get(subId, "m1")!!.deleted)
        assertEquals("d1", subDao.lastNotificationIds[subId])
    }

    @Test
    fun addNotification_backupRestoreDeletedRow_doesNotDeleteActiveSameSecondRow() {
        val notifDao = InMemoryNotificationDao()
        val subDao = InMemorySubscriptionDao()

        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m2", timestamp = 1000L, deleted = false)))
        assertTrue(addNotificationInTransaction(notifDao, subDao, notif(id = "m1", timestamp = 1000L, deleted = true)))

        assertEquals(listOf("m2"), notifDao.activeRows(subId).map { it.id })
        assertTrue(notifDao.get(subId, "m1")!!.deleted)
        assertEquals("m2", subDao.lastNotificationIds[subId])
    }

    private class InMemoryNotificationDao : NotificationDao {
        private val rows = LinkedHashMap<Pair<Long, String>, Notification>()

        fun activeRows(subscriptionId: Long): List<Notification> =
            rows.values.filter { it.subscriptionId == subscriptionId && !it.deleted }

        override suspend fun list(): List<Notification> = rows.values.toList()
        override fun listFlow(subscriptionId: Long): Flow<List<Notification>> = emptyFlow()
        override fun listFlowFiltered(subscriptionId: Long, query: String): Flow<List<Notification>> = emptyFlow()
        override fun listDeletedWithAttachments(): List<Notification> = emptyList()
        override fun listActiveIconUris(): List<String> = emptyList()
        override fun clearIconUri(uri: String) {}

        override fun add(notification: Notification) {
            rows.putIfAbsent(notification.subscriptionId to notification.id, notification)
        }

        override fun update(notification: Notification) {
            rows[notification.subscriptionId to notification.id] = notification
        }

        override fun get(notificationId: String): Notification? =
            rows.values.firstOrNull { it.id == notificationId }

        override fun get(subscriptionId: Long, notificationId: String): Notification? =
            rows[subscriptionId to notificationId]

        override fun getLatestTimestampBySequenceId(subscriptionId: Long, sequenceId: String): Long? =
            rows.values
                .filter { it.subscriptionId == subscriptionId && it.sequenceId == sequenceId }
                .maxOfOrNull { it.timestamp }

        override fun markAllAsRead(subscriptionId: Long) {
            rows.replaceAll { _, n -> if (n.subscriptionId == subscriptionId) n.copy(notificationId = 0) else n }
        }

        override fun markAsReadBySequenceId(subscriptionId: Long, sequenceId: String) {
            rows.replaceAll { _, n ->
                if (n.subscriptionId == subscriptionId && n.sequenceId == sequenceId) n.copy(notificationId = 0) else n
            }
        }

        override fun markAsDeleted(notificationId: String) {
            rows.replaceAll { _, n -> if (n.id == notificationId) n.copy(deleted = true) else n }
        }

        override fun markAsDeletedBySequenceId(subscriptionId: Long, sequenceId: String) {
            rows.replaceAll { _, n ->
                if (n.subscriptionId == subscriptionId && n.sequenceId == sequenceId) n.copy(deleted = true) else n
            }
        }

        override fun markAllAsDeleted(subscriptionId: Long) {
            rows.replaceAll { _, n -> if (n.subscriptionId == subscriptionId) n.copy(deleted = true) else n }
        }

        override fun markAsDeletedIfOlderThan(subscriptionId: Long, olderThanTimestamp: Long) {}
        override fun undelete(notificationId: String) {}
        override fun removeIfOlderThan(subscriptionId: Long, olderThanTimestamp: Long) {}
        override fun removeAll(subscriptionId: Long) {}
    }

    private class InMemorySubscriptionDao : SubscriptionDao {
        val lastNotificationIds = mutableMapOf<Long, String>()

        override fun listFlow(): Flow<List<SubscriptionWithMetadata>> = emptyFlow()
        override suspend fun list(): List<SubscriptionWithMetadata> = emptyList()
        override fun get(baseUrl: String, topic: String): SubscriptionWithMetadata? = null
        override fun get(subscriptionId: Long): SubscriptionWithMetadata? = null
        override fun getByConnectorToken(connectorToken: String): SubscriptionWithMetadata? = null
        override fun add(subscription: Subscription) {}
        override fun update(subscription: Subscription) {}
        override fun updateLastNotificationId(subscriptionId: Long, lastNotificationId: String) {
            lastNotificationIds[subscriptionId] = lastNotificationId
        }
        override fun getLastNotificationId(subscriptionIds: Collection<Long>): String? = null
        override fun updateSubscriptionIcon(subscriptionId: Long, icon: String?) {}
        override fun remove(subscriptionId: Long) {}
    }
}
