package io.heckel.ntfy.msg

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.ATTACHMENT_PROGRESS_DONE
import io.heckel.ntfy.db.Action
import io.heckel.ntfy.db.Attachment
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.RepositoryTest.Companion.newNotification
import io.heckel.ntfy.db.RepositoryTest.Companion.newSubscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Tests the action buttons of the notification popups, in particular the "Mark as read" button.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationServiceTest {
    private lateinit var repository: Repository
    private lateinit var notifier: NotificationService
    private lateinit var notificationManager: NotificationManager

    private val subscription = newSubscription(id = 1, lastNotificationId = null)

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        repository = app.repository
        notifier = NotificationService(app)
        notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    @Test
    fun markAsReadIsTheOnlyButtonOfPlainMessage() {
        notifier.display(subscription, newNotification(id = "plain", subscriptionId = 1).copy(notificationId = 100))

        assertEquals(listOf("Mark as read"), buttons(100))
    }

    @Test
    fun markAsReadComesAfterAttachmentButtonsAndUserActions() {
        // Android only shows the first three buttons, so "Mark as read" must not push out any of the others
        val attachment = Attachment(name = "file.txt", type = "text/plain", size = 1, expires = null,
            url = "https://ntfy.sh/file/a.txt", contentUri = "content://downloads/1", progress = ATTACHMENT_PROGRESS_DONE)
        notifier.display(subscription, newNotification(id = "full", subscriptionId = 1).copy(
            notificationId = 101,
            attachment = attachment,
            actions = listOf(newCopyAction("a", "Copy code"))
        ))

        assertEquals(listOf("Open", "Browse", "Copy code", "Mark as read"), buttons(101))
    }

    @Test
    fun markAsReadCancelsPopupAndOnlyMarksThatMessage() {
        val tapped = newNotification(id = "tapped", subscriptionId = 1).copy(notificationId = 102)
        val other = newNotification(id = "other", subscriptionId = 1).copy(notificationId = 103)
        runBlocking(Dispatchers.IO) {
            repository.addSubscription(subscription)
            listOf(tapped, other).forEach { assertTrue(repository.addNotification(it)) }
        }
        listOf(tapped, other).forEach { notifier.display(subscription, it) }

        popup(102).actions.single().actionIntent.send()
        shadowOf(Looper.getMainLooper()).idle() // Delivers the broadcast

        waitUntil { stored("tapped").notificationId == 0 }
        assertEquals(listOf(103), notificationManager.activeNotifications.map { it.id })
        assertEquals(103, stored("other").notificationId)
    }

    private fun popup(notificationId: Int) = notificationManager.activeNotifications.single { it.id == notificationId }.notification

    private fun buttons(notificationId: Int) = popup(notificationId).actions.map { it.title.toString() }

    private fun stored(id: String): Notification = runBlocking {
        withContext(Dispatchers.IO) { repository.getNotification(id)!! }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun newCopyAction(id: String, label: String) = Action(
        id = id,
        action = NotificationService.ACTION_COPY,
        label = label,
        clear = null,
        url = null,
        method = null,
        headers = null,
        body = null,
        intent = null,
        extras = null,
        value = "1234",
        progress = null,
        error = null
    )
}
