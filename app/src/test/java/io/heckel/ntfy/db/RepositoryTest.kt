package io.heckel.ntfy.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationParser
import kotlinx.coroutines.flow.first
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
    fun migrationCutsLongMessages() = runBlocking {
        // A row larger than Android's CursorWindow (2 MB) can't be read, so a topic with such a message crashed
        // as soon as its message list was opened (ntfy#2424). The migration cuts messages stored before the fix.
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null))
        database.notificationDao().add(newNotification(id = "a", subscriptionId = 1).copy(message = "a".repeat(3_000_000)))
        Database.MIGRATION_18_19.migrate(database.openHelper.writableDatabase)
        val notifications = database.notificationDao().listFlow(1).first()
        assertEquals(NotificationParser.MESSAGE_MAX_LENGTH, notifications.single().message.length)
    }

    @Test
    fun addNotificationDedupesById() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null))
        assertTrue(repository.addNotification(newNotification(id = "b", subscriptionId = 1)))
        assertFalse(repository.addNotification(newNotification(id = "b", subscriptionId = 1)))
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

    @Test
    fun searchMatchesWildcardCharactersLiterally() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null))
        repository.addNotification(newNotification(id = "a", subscriptionId = 1).copy(message = "Weekly report 2026-12"))
        repository.addNotification(newNotification(id = "b", subscriptionId = 1).copy(message = "100% done"))
        repository.addNotification(newNotification(id = "c", subscriptionId = 1).copy(title = "backup_test_1"))
        repository.addNotification(newNotification(id = "d", subscriptionId = 1).copy(tags = "path\\to"))

        assertEquals(listOf("b"), search(1, "%"))
        assertEquals(listOf("b"), search(1, "100%"))
        assertEquals(listOf("c"), search(1, "_"))
        assertEquals(listOf("c"), search(1, "backup_test"))
        assertEquals(listOf("d"), search(1, "\\"))
        assertEquals(listOf("d"), search(1, "path\\to"))
        assertEquals(emptyList<String>(), search(1, "backup%test"))
    }

    @Test
    fun searchIsStillCaseInsensitiveSubstringMatch() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null))
        repository.addNotification(newNotification(id = "a", subscriptionId = 1, timestamp = 1000).copy(message = "Weekly report"))
        repository.addNotification(newNotification(id = "b", subscriptionId = 1, timestamp = 2000).copy(title = "Backup done"))

        assertEquals(listOf("a"), search(1, "REPORT"))
        assertEquals(listOf("b"), search(1, "backup"))
        assertEquals(listOf("b", "a"), search(1, ""))
    }

    @Test
    fun escapeLikeEscapesWildcardsAndEscapeCharacter() {
        assertEquals("plain text", Repository.escapeLike("plain text"))
        assertEquals("100\\%", Repository.escapeLike("100%"))
        assertEquals("a\\_b", Repository.escapeLike("a_b"))
        assertEquals("c:\\\\temp\\\\\\%", Repository.escapeLike("c:\\temp\\%"))
    }

    private suspend fun search(subscriptionId: Long, query: String): List<String> {
        return repository.getNotificationsFilteredFlow(subscriptionId, query).first().map { it.id }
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
