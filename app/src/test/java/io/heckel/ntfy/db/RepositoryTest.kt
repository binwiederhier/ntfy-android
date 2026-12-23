package io.heckel.ntfy.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.msg.ApiService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RepositoryTest {
    private lateinit var database: Database
    private lateinit var repository: Repository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, Database::class.java)
            .allowMainThreadQueries()
            .build()
        val sharedPrefs = context.getSharedPreferences("RepositoryTest", Context.MODE_PRIVATE)
        repository = Repository(sharedPrefs, database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun addNotificationDoesNotMoveLastNotificationId() = runBlocking {
        // A push (FCM) stores message B, but message A may have been dropped before it. The next poll
        // uses lastNotificationId as "since", so a push must never move it, or A would be skipped.
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = "a"))
        val added = repository.addNotification(newNotification(id = "b", subscriptionId = 1))
        assertTrue(added)
        assertEquals("a", repository.getSubscription(1)?.lastNotificationId)
    }

    @Test
    fun addNotificationDedupesById() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null))
        assertTrue(repository.addNotification(newNotification(id = "b", subscriptionId = 1)))
        assertFalse(repository.addNotification(newNotification(id = "b", subscriptionId = 1)))
    }

    @Test
    fun subscriptionLimitCountsOnlyAppBaseUrlTopicsWithoutUnifiedPush() = runBlocking {
        val appBaseUrl = "https://ntfy.sh"
        for (i in 1L..Repository.MAX_APP_BASE_URL_SUBSCRIPTIONS - 1) {
            repository.addSubscription(newSubscription(id = i, lastNotificationId = null))
        }
        repository.addSubscription(newSubscription(id = 1000, lastNotificationId = null, baseUrl = "https://ntfy.example.com"))
        repository.addSubscription(newSubscription(id = 1001, lastNotificationId = null).copy(topic = "up123", upAppId = "org.example.app"))
        assertFalse(repository.subscriptionLimitReached(appBaseUrl, appBaseUrl))

        // One more on the app base URL reaches the limit; other servers are never limited
        repository.addSubscription(newSubscription(id = 100, lastNotificationId = null))
        assertTrue(repository.subscriptionLimitReached(appBaseUrl, appBaseUrl))
        assertFalse(repository.subscriptionLimitReached("https://ntfy.example.com", appBaseUrl))
    }

    @Test
    fun updateLastNotificationIdMovesCursor() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = "a"))
        repository.updateLastNotificationId(1, "c")
        assertEquals("c", repository.getSubscription(1)?.lastNotificationId)
    }

    @Test
    fun deviceStateListenerFiresOnSubscriptionAndUserChanges() = runBlocking {
        var calls = 0
        repository.deviceStateListener = { calls++ }
        val subscription = newSubscription(id = 1, lastNotificationId = null)
        repository.addSubscription(subscription)
        repository.addUser(User("https://ntfy.sh", "phil", "secret"))
        repository.updateUser(User("https://ntfy.sh", "phil", "secret2"))
        repository.deleteUser("https://ntfy.sh")
        repository.removeSubscription(subscription)
        assertEquals(5, calls)

        // Not for anything the device registration doesn't contain
        repository.addSubscription(subscription)
        calls = 0
        repository.updateSubscription(subscription.copy(mutedUntil = Repository.MUTED_UNTIL_FOREVER))
        repository.addNotification(newNotification(id = "a", subscriptionId = 1))
        repository.updateLastNotificationId(1, "a")
        repository.setGlobalMutedUntil(Repository.MUTED_UNTIL_FOREVER)
        assertEquals(0, calls)
    }

    companion object {
        fun newSubscription(id: Long, lastNotificationId: String?, baseUrl: String = "https://ntfy.sh", topic: String = "topic$id"): Subscription {
            return Subscription(
                id = id,
                baseUrl = baseUrl,
                topic = topic,
                instant = false,
                mutedUntil = 0,
                minPriority = Repository.MIN_PRIORITY_USE_GLOBAL,
                autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
                insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
                lastNotificationId = lastNotificationId,
                icon = null,
                upAppId = null,
                upConnectorToken = null,
                displayName = null,
                dedicatedChannels = false
            )
        }

        fun newNotification(id: String, subscriptionId: Long, timestamp: Long = 1000, event: String = ApiService.EVENT_MESSAGE): Notification {
            return Notification(
                id = id,
                subscriptionId = subscriptionId,
                timestamp = timestamp,
                sequenceId = id,
                title = "",
                message = "message $id",
                contentType = "",
                encoding = "",
                notificationId = 0,
                priority = 3,
                tags = "",
                click = "",
                icon = null,
                actions = null,
                attachment = null,
                deleted = false,
                event = event
            )
        }
    }
}
