package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Notification
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PollerTest {
    private fun notif(
        id: String,
        sequenceId: String = "seq-1",
        timestamp: Long = 1000L,
        event: String = ApiService.EVENT_MESSAGE
    ) = Notification(
        id = id,
        subscriptionId = 1L,
        timestamp = timestamp,
        sequenceId = sequenceId,
        title = "",
        message = "msg-$id",
        contentType = "",
        encoding = "",
        notificationId = 10,
        priority = 3,
        tags = "",
        click = "",
        icon = null,
        actions = null,
        attachment = null,
        deleted = false,
        event = event
    )

    @Test
    fun latestNotificationsBySequenceId_sameSecondMessageAndClear_keepsClear() {
        val message = notif(id = "m1", sequenceId = "seq-1", timestamp = 1700000000L, event = ApiService.EVENT_MESSAGE)
        val clear = notif(id = "c1", sequenceId = "seq-1", timestamp = 1700000000L, event = ApiService.EVENT_MESSAGE_CLEAR)

        val latest = Poller.latestNotificationsBySequenceId(listOf(message, clear))

        assertEquals(1, latest.size)
        assertEquals("c1", latest.single().id)
        assertEquals(ApiService.EVENT_MESSAGE_CLEAR, latest.single().event)
    }

    @Test
    fun latestNotificationsBySequenceId_sameSecondMessageAndDelete_keepsDelete() {
        val message = notif(id = "m1", sequenceId = "seq-1", timestamp = 1700000000L, event = ApiService.EVENT_MESSAGE)
        val delete = notif(id = "d1", sequenceId = "seq-1", timestamp = 1700000000L, event = ApiService.EVENT_MESSAGE_DELETE)

        val latest = Poller.latestNotificationsBySequenceId(listOf(message, delete))

        assertEquals(1, latest.size)
        assertEquals("d1", latest.single().id)
        assertEquals(ApiService.EVENT_MESSAGE_DELETE, latest.single().event)
    }

    @Test
    fun latestNotificationsBySequenceId_sameSecondMessageUpdate_keepsLaterMessage() {
        val first = notif(id = "m1", sequenceId = "seq-1", timestamp = 1700000000L)
        val second = notif(id = "m2", sequenceId = "seq-1", timestamp = 1700000000L)

        val latest = Poller.latestNotificationsBySequenceId(listOf(first, second))

        assertEquals(listOf("m2"), latest.map { it.id })
    }

    @Test
    fun latestNotificationsBySequenceId_higherTimestampWinsRegardlessOfStreamOrder() {
        val newer = notif(id = "m2", sequenceId = "seq-1", timestamp = 1700000005L)
        val older = notif(id = "m1", sequenceId = "seq-1", timestamp = 1700000000L)

        val latest = Poller.latestNotificationsBySequenceId(listOf(newer, older))

        assertEquals(listOf("m2"), latest.map { it.id })
    }

    @Test
    fun applyPolledNotifications_preservesStreamOrderAndReturnsOnlyAddedMessages() = runBlocking {
        val events = listOf(
            notif(id = "m1", sequenceId = "seq-1", timestamp = 1000L, event = ApiService.EVENT_MESSAGE),
            notif(id = "m2", sequenceId = "seq-2", timestamp = 1000L, event = ApiService.EVENT_MESSAGE),
            notif(id = "c1", sequenceId = "seq-1", timestamp = 1000L, event = ApiService.EVENT_MESSAGE_CLEAR)
        )
        val appliedOrder = mutableListOf<String>()
        val dispatchedOrder = mutableListOf<String>()

        val added = Poller.applyPolledNotifications(
            notifications = events,
            applyNotification = { n ->
                appliedOrder.add("${n.event}:${n.id}")
                true
            },
            onEventApplied = { n ->
                dispatchedOrder.add("${n.event}:${n.id}")
            }
        )

        // seq-2 (index 1) comes before seq-1's winning clear (index 2) so lastNotificationId ends on c1
        assertEquals(listOf("message:m2", "message_clear:c1"), appliedOrder)
        assertEquals(listOf("message:m2", "message_clear:c1"), dispatchedOrder)
        assertEquals(listOf("m2"), added.map { it.id })
        assertTrue(added.all { it.event == ApiService.EVENT_MESSAGE })
    }
}
