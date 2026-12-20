package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Subscription
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class NotificationEventProcessorTest {
    private val subscription = Subscription(
        id = 1L,
        baseUrl = "https://ntfy.sh",
        topic = "alerts",
        instant = true,
        mutedUntil = 0L,
        minPriority = 0,
        autoDelete = -1L,
        insistent = -1,
        lastNotificationId = null,
        icon = null,
        upAppId = null,
        upConnectorToken = null,
        displayName = null,
        dedicatedChannels = false
    )

    private fun notif(
        id: String,
        sequenceId: String = "seq-1",
        timestamp: Long = 1000L,
        event: String = ApiService.EVENT_MESSAGE
    ) = Notification(
        id = id,
        subscriptionId = subscription.id,
        timestamp = timestamp,
        sequenceId = sequenceId,
        title = "Title $id",
        message = "Message $id",
        contentType = "",
        encoding = "",
        notificationId = 42,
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
    fun concurrentBurstSameSequenceId_serializedAndLeavesSingleNonDeletedRow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // Intentionally non-atomic store with a suspension gap between markAsDeleted and insert:
            // without serialization, concurrent callers interleave and leave multiple active rows.
            val rows = Collections.synchronizedList(mutableListOf<Notification>())
            val dispatched = CopyOnWriteArrayList<String>()

            val processor = NotificationEventProcessor(
                applyNotification = { incoming ->
                    val snapshot = rows.toList()
                    snapshot.forEachIndexed { idx, existing ->
                        if (existing.sequenceId == incoming.sequenceId) {
                            rows[idx] = existing.copy(deleted = true)
                        }
                    }
                    delay(5) // Widen the race window if callers were ever concurrent
                    rows.add(incoming)
                    true
                },
                dispatchNotification = { _, n -> dispatched.add(n.id) },
                scope = scope
            )

            // Mix concurrent process() calls from multiple threads (simulating FCM + WS bursts)
            val ids = (1..20).map { "msg-$it" }
            ids.map { id ->
                async(Dispatchers.Default) {
                    processor.process(subscription, notif(id = id, sequenceId = "fault-1", timestamp = 1000L))
                }
            }.awaitAll()

            val activeRows = rows.filter { !it.deleted }
            assertEquals(1, activeRows.size)
            assertEquals(20, dispatched.size)
            assertEquals(dispatched.last(), activeRows.single().id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enqueueFifoBurst_messageThenClear_dispatchesInStrictArrivalOrder() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val events = CopyOnWriteArrayList<String>()
            val done = CompletableDeferred<Unit>()
            val finallyCount = AtomicInteger(0)

            val processor = NotificationEventProcessor(
                applyNotification = { n ->
                    // Slow down the first message so an unserialized message_clear would overtake it
                    if (n.event == ApiService.EVENT_MESSAGE) {
                        delay(25)
                    }
                    events.add("apply:${n.event}:${n.id}")
                    true
                },
                dispatchNotification = { _, n ->
                    events.add("dispatch:${n.event}:${n.id}")
                },
                scope = scope
            )

            processor.enqueue(subscription, notif(id = "m1", timestamp = 1000L, event = ApiService.EVENT_MESSAGE)) {
                finallyCount.incrementAndGet()
            }
            processor.enqueue(subscription, notif(id = "c1", timestamp = 1000L, event = ApiService.EVENT_MESSAGE_CLEAR)) {
                finallyCount.incrementAndGet()
                done.complete(Unit)
            }

            done.await()

            assertEquals(
                listOf(
                    "apply:message:m1",
                    "dispatch:message:m1",
                    "apply:message_clear:c1",
                    "dispatch:message_clear:c1"
                ),
                events
            )
            assertEquals(2, finallyCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enqueue_exceptionInFirstEvent_stillRunsOnFinallyAndContinuesQueue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dispatched = CopyOnWriteArrayList<String>()
            val firstFinally = CompletableDeferred<Unit>()
            val secondFinally = CompletableDeferred<Unit>()

            val processor = NotificationEventProcessor(
                applyNotification = { n ->
                    if (n.id == "bad") throw RuntimeException("boom")
                    true
                },
                dispatchNotification = { _, n -> dispatched.add(n.id) },
                scope = scope
            )

            processor.enqueue(subscription, notif(id = "bad")) { firstFinally.complete(Unit) }
            processor.enqueue(subscription, notif(id = "good")) { secondFinally.complete(Unit) }

            firstFinally.await()
            secondFinally.await()

            assertEquals(listOf("good"), dispatched)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun serializedBatch_doesNotInterleaveWithLiveEvents() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val trace = CopyOnWriteArrayList<String>()
            val processor = NotificationEventProcessor(
                applyNotification = { n ->
                    trace.add("live:${n.id}")
                    true
                },
                dispatchNotification = { _, _ -> },
                scope = scope
            )

            val batchJob = async(Dispatchers.Default) {
                processor.serialized {
                    trace.add("batch:start")
                    delay(20)
                    trace.add("batch:end")
                }
            }
            val liveJob = async(Dispatchers.Default) {
                processor.process(subscription, notif(id = "m1"))
            }

            batchJob.await()
            liveJob.await()

            val startIdx = trace.indexOf("batch:start")
            val endIdx = trace.indexOf("batch:end")
            val liveIdx = trace.indexOf("live:m1")
            assertEquals(startIdx + 1, endIdx)
            assertTrue(liveIdx < startIdx || liveIdx > endIdx)
        } finally {
            scope.cancel()
        }
    }
}
