package io.heckel.ntfy.msg

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.db.Database
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.RepositoryTest.Companion.newNotification
import io.heckel.ntfy.db.RepositoryTest.Companion.newSubscription
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PollerTest {
    private lateinit var database: Database
    private lateinit var repository: Repository
    private lateinit var poller: Poller

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, Database::class.java)
            .allowMainThreadQueries()
            .build()
        val sharedPrefs = context.getSharedPreferences("PollerTest", Context.MODE_PRIVATE)
        repository = Repository(sharedPrefs, database)
        poller = Poller(ApiService(context), repository)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun pollMovesCursorToNewestEvenIfAlreadyStoredByPush() = runBlocking {
        // B arrived by push (cursor stays at x), A was dropped; the poll returns A and B
        val subscription = newSubscription(id = 1, lastNotificationId = "x")
        repository.addSubscription(subscription)
        repository.addNotification(newNotification(id = "b", subscriptionId = 1, timestamp = 1002))

        val added = poller.processNotifications(subscription.id, listOf(
            newNotification(id = "a", subscriptionId = 1, timestamp = 1001),
            newNotification(id = "b", subscriptionId = 1, timestamp = 1002)
        ))

        assertEquals(listOf("a"), added.map { it.id })
        assertEquals("b", repository.getSubscription(1)?.lastNotificationId)
    }

    @Test
    fun pollMovesCursorOnDeleteEvents() = runBlocking {
        val subscription = newSubscription(id = 1, lastNotificationId = "x")
        repository.addSubscription(subscription)

        poller.processNotifications(subscription.id, listOf(
            newNotification(id = "d", subscriptionId = 1, event = ApiService.EVENT_MESSAGE_DELETE)
        ))

        assertEquals("d", repository.getSubscription(1)?.lastNotificationId)
    }

    @Test
    fun emptyPollKeepsCursor() = runBlocking {
        val subscription = newSubscription(id = 1, lastNotificationId = "x")
        repository.addSubscription(subscription)

        poller.processNotifications(subscription.id, emptyList())

        assertEquals("x", repository.getSubscription(1)?.lastNotificationId)
    }
}
