package io.heckel.ntfy.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.db.RepositoryTest.Companion.newSubscription
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests what the rest of the app sees of the ntfy account: its user and its sync topic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RepositoryAccountTest {
    private lateinit var database: Database
    private lateinit var repository: Repository
    private val account = FakeAccountSource()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, Database::class.java)
            .allowMainThreadQueries()
            .build()
        val sharedPrefs = context.getSharedPreferences("RepositoryAccountTest", Context.MODE_PRIVATE)
        repository = Repository(sharedPrefs, database, account)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun getUser_accountWinsOnItsServer() = runBlocking {
        repository.addUser(User(ACCOUNT_URL, "old-user", "old-pass"))
        repository.addUser(User(OTHER_URL, "jane", "jane-pass"))
        assertEquals("old-pass", repository.getUser(ACCOUNT_URL)?.password)

        account.login()
        assertEquals("tk_abc", repository.getUser(ACCOUNT_URL)?.token)
        assertEquals("sam", repository.getUser(ACCOUNT_URL)?.username)
        assertEquals("jane", repository.getUser(OTHER_URL)?.username)
        assertNull(repository.getUser(OTHER_URL)?.token)
        assertEquals(2, repository.getUsers().size) // "Manage users" still lists what the user added
    }

    @Test
    fun syncSubscription_isNeverListedOrStored() = runBlocking {
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null, baseUrl = ACCOUNT_URL))
        assertNull(repository.getSyncSubscription())
        assertFalse(repository.isSyncTopic(ACCOUNT_URL, "st_abc"))
        assertEquals(listOf("topic1"), repository.getSubscriptionsWithSync().map { it.topic })

        account.login()
        assertEquals(listOf("topic1"), repository.getSubscriptions().map { it.topic })
        assertEquals(listOf("topic1", "st_abc"), repository.getSubscriptionsWithSync().map { it.topic })
        assertEquals("st_abc", repository.getSubscription(Repository.SYNC_SUBSCRIPTION_ID)?.topic)
        assertNull(repository.getSubscription(ACCOUNT_URL, "st_abc"))
        assertTrue(repository.isSyncTopic(ACCOUNT_URL, "st_abc"))
        assertFalse(repository.isSyncTopic(OTHER_URL, "st_abc"))
        assertFalse(repository.isSyncTopic(ACCOUNT_URL, "topic1"))
        assertFalse(repository.isSyncTopic(ACCOUNT_URL, null))
    }

    @Test
    fun instantSubscriptionsWithSync_addsSyncTopicOnlyToAnExistingConnection() = runBlocking {
        // The sync topic rides along on the connection to the account's server. If there is none,
        // it must not open one (and with it, the foreground service) just for syncing.
        account.login()
        repository.addSubscription(newSubscription(id = 1, lastNotificationId = null, baseUrl = OTHER_URL).copy(instant = true))
        repository.addSubscription(newSubscription(id = 2, lastNotificationId = null, baseUrl = ACCOUNT_URL)) // Not instant
        assertEquals(listOf("topic1"), repository.getInstantSubscriptionsWithSync().map { it.topic })

        repository.addSubscription(newSubscription(id = 3, lastNotificationId = null, baseUrl = ACCOUNT_URL).copy(instant = true))
        assertEquals(listOf("topic1", "topic3", "st_abc"), repository.getInstantSubscriptionsWithSync().map { it.topic })

        account.logout()
        assertEquals(listOf("topic1", "topic3"), repository.getInstantSubscriptionsWithSync().map { it.topic })
    }

    private class FakeAccountSource : AccountSource {
        private var loggedIn = false

        fun login() {
            loggedIn = true
        }

        fun logout() {
            loggedIn = false
        }

        override fun user(baseUrl: String): User? {
            return if (loggedIn && baseUrl == ACCOUNT_URL) User(baseUrl, "sam", "", token = "tk_abc") else null
        }

        override fun syncSubscription(): Subscription? {
            return if (loggedIn) {
                newSubscription(id = Repository.SYNC_SUBSCRIPTION_ID, lastNotificationId = null, baseUrl = ACCOUNT_URL, topic = "st_abc").copy(instant = true)
            } else {
                null
            }
        }
    }

    companion object {
        private const val ACCOUNT_URL = "https://ntfy.example.com"
        private const val OTHER_URL = "https://other.example.com"
    }
}
