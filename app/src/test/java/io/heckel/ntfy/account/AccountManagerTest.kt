package io.heckel.ntfy.account

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.Database
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AccountManagerTest {
    private lateinit var server: FakeAccountServer
    private lateinit var database: Database
    private lateinit var repository: Repository
    private lateinit var session: Session
    private lateinit var effects: RecordingEffects
    private lateinit var manager: AccountManager
    private lateinit var baseUrl: String
    private var now = 1_800_000_000L // Unix seconds
    private var nextId = 1L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        server = FakeAccountServer(now = { now })
        baseUrl = server.baseUrl
        database = Room.inMemoryDatabaseBuilder(context, Database::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionPrefs = context.getSharedPreferences("AccountManagerTestSession", Context.MODE_PRIVATE)
        val mainPrefs = context.getSharedPreferences("AccountManagerTestMain", Context.MODE_PRIVATE)
        sessionPrefs.edit().clear().commit()
        mainPrefs.edit().clear().commit()
        session = Session(sessionPrefs, FakeTokenCipher())
        repository = Repository(mainPrefs, database, session)
        effects = RecordingEffects()
        val api = AccountApi(object : AccountApi.Transport {
            override suspend fun client(baseUrl: String) = OkHttpClient()
            override suspend fun customHeaders(baseUrl: String) = emptyList<CustomHeader>()
        })
        manager = AccountManager(repository, session, api, effects, deviceName = "Pixel 7", instantByDefault = { true }, now = { now })
    }

    @After
    fun tearDown() {
        database.close()
        server.close()
    }

    // Login and logout

    @Test
    fun login_createsDeviceToken_andNeverStoresThePassword() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        assertTrue(manager.loggedIn())
        assertEquals("sam", manager.username())
        assertEquals(baseUrl, manager.baseUrl())
        val token = session.token()!!
        assertEquals("ntfy Android (Pixel 7)", server.tokenLabels[token])
        assertEquals(now + 90 * DAY, server.tokens[token])
        assertEquals(now + 90 * DAY, session.tokenExpires())
        assertTrue(repository.getUsers().isEmpty())
        assertEquals(listOf("loggedIn"), effects.events.filter { it == "loggedIn" })
    }

    @Test
    fun login_makesTheAccountTheUserForItsServer() = runBlocking {
        repository.addUser(User(baseUrl, "old-user", "old-pass"))
        repository.addUser(User("https://other.example.com", "jane", "jane-pass"))
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(session.token(), repository.getUser(baseUrl)?.token)
        assertEquals("sam", repository.getUser(baseUrl)?.username)
        assertEquals("jane-pass", repository.getUser("https://other.example.com")?.password)

        // The user configured before is used again after logging out
        manager.logout(removeTopics = false)
        assertEquals("old-pass", repository.getUser(baseUrl)?.password)
        assertNull(repository.getUser(baseUrl)?.token)
    }

    @Test
    fun login_knowsTheSyncTopic() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        val syncSubscription = repository.getSyncSubscription()
        assertEquals("st_abc", syncSubscription?.topic)
        assertEquals(baseUrl, syncSubscription?.baseUrl)
        assertTrue(repository.isSyncTopic(baseUrl, "st_abc"))
        assertFalse(repository.isSyncTopic("https://other.example.com", "st_abc"))
        assertFalse(repository.getSubscriptions().any { it.topic == "st_abc" }) // Never listed
    }

    @Test
    fun login_wrongPassword_staysLoggedOut() = runBlocking {
        try {
            manager.login(baseUrl, "sam", "wrong")
            fail("expected UnauthorizedException")
        } catch (_: AccountApi.UnauthorizedException) {
            // Expected
        }
        assertFalse(manager.loggedIn())
        assertFalse(manager.expired())
        assertTrue(server.tokens.isEmpty())
    }

    @Test
    fun logout_revokesToken_andKeepsTopics() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        manager.logout(removeTopics = false)
        assertFalse(manager.loggedIn())
        assertTrue(server.tokens.isEmpty())
        assertEquals(setOf("a"), localTopics().keys)
        assertNull(repository.getSyncSubscription())
        assertEquals(mapOf<String, String?>("a" to null), server.topics()) // The account keeps them too
        assertTrue(effects.events.contains("loggedOut"))
    }

    @Test
    fun logout_removeTopics_removesOnlyWhatWasSynced() = runBlocking {
        addLocal("a")
        addLocal("up", upAppId = "org.example.app")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        addLocal("offline-only") // Added after the last sync
        manager.logout(removeTopics = true)
        assertEquals(setOf("up", "offline-only"), localTopics().keys)
        assertEquals(listOf("a"), effects.removed)
    }

    @Test
    fun logout_whileServerIsDown_stillLogsOut() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        server.failWith = 500
        manager.logout(removeTopics = false)
        assertFalse(manager.loggedIn())
        assertNull(repository.getUser(baseUrl))
    }

    @Test
    fun signup_createsTheAccountAndLogsIn() = runBlocking {
        manager.signup(baseUrl, "jane", "jane-pass", acceptTerms = true)
        assertEquals("jane-pass", server.passwords["jane"])
        assertTrue(manager.loggedIn())
    }

    // First sync

    @Test
    fun firstSync_emptyAccount_uploadsThePhonesTopics() = runBlocking {
        addLocal("a", displayName = "Topic A")
        addLocal("b")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Topic A", "b" to null), server.topics())
    }

    @Test
    fun firstSync_emptyPhone_downloadsTheAccountsTopics() = runBlocking {
        server.add("a", "Topic A")
        server.add("c", baseUrl = "https://other.example.com")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Topic A", "c" to null), localTopics())
        assertEquals("https://other.example.com", repository.getSubscriptions().first { it.topic == "c" }.baseUrl)
        assertEquals(listOf("a", "c"), effects.added.sorted())
        assertTrue(effects.events.contains("subscriptionsChanged"))
    }

    @Test
    fun firstSync_differentTopics_asksAndChangesNothing() = runBlocking {
        addLocal("a")
        addLocal("b")
        server.add("b")
        server.add("c")
        server.add("d")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.NeedsFirstSyncChoice(phoneOnly = 1, accountOnly = 2), manager.sync())
        assertEquals(setOf("a", "b"), localTopics().keys)
        assertEquals(setOf("b", "c", "d"), server.topics().keys)

        // Asked again until answered, e.g. by the background sync
        assertEquals(AccountManager.SyncResult.NeedsFirstSyncChoice(phoneOnly = 1, accountOnly = 2), manager.sync())
    }

    @Test
    fun firstSync_merge_keepsEverything_noDuplicates() = runBlocking {
        addLocal("a")
        addLocal("b", displayName = "Phone B")
        server.add("b", "Account B")
        server.add("c")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.Done, manager.sync(FirstSyncMode.MERGE))
        assertEquals(mapOf("a" to null, "b" to "Account B", "c" to null), localTopics())
        assertEquals(mapOf("a" to null, "b" to "Account B", "c" to null), server.topics())
        assertEquals(3, repository.getSubscriptions().size)
        assertEquals(3, server.subscriptions.size)
    }

    @Test
    fun firstSync_useAccount_andUsePhone() = runBlocking {
        addLocal("a")
        server.add("c")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.Done, manager.sync(FirstSyncMode.USE_ACCOUNT))
        assertEquals(setOf("c"), localTopics().keys)
        assertEquals(setOf("c"), server.topics().keys)
        assertEquals(listOf("a"), effects.removed)

        manager.logout(removeTopics = false)
        addLocal("x")
        server.add("y")
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.Done, manager.sync(FirstSyncMode.USE_PHONE))
        assertEquals(setOf("c", "x"), localTopics().keys)
        assertEquals(setOf("c", "x"), server.topics().keys)
    }

    @Test
    fun unifiedPushSubscriptions_areNeverSynced() = runBlocking {
        addLocal("up", upAppId = "org.example.app")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        assertTrue(server.topics().isEmpty())

        // And a topic of the same name on the account doesn't touch it
        server.add("up", "Account name")
        manager.sync()
        assertEquals(1, repository.getSubscriptions().size)
        assertNull(repository.getSubscriptions().first().displayName)
    }

    // Later syncs

    @Test
    fun laterSync_changesFromOtherDevices_reachThePhone() = runBlocking {
        addLocal("a")
        addLocal("b")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()

        // On another device: a renamed, b deleted, c added
        server.subscriptions.clear()
        server.add("a", "Renamed")
        server.add("c")
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Renamed", "c" to null), localTopics())
        assertEquals(listOf("b"), effects.removed)
        assertEquals(listOf("c"), effects.added)
    }

    @Test
    fun laterSync_rename_keepsWhatChangedOnThePhoneMeanwhile() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()

        // On another device: a renamed, c added. While the sync adds c, the user mutes a.
        server.subscriptions.clear()
        server.add("a", "Renamed")
        server.add("c")
        effects.onAdded = {
            repository.updateSubscription(repository.getSubscription(baseUrl, "a")!!.copy(mutedUntil = 1))
        }
        manager.sync()
        val a = repository.getSubscription(baseUrl, "a")!!
        assertEquals("Renamed", a.displayName)
        assertEquals(1L, a.mutedUntil)
    }

    @Test
    fun laterSync_changesOnThePhone_reachTheAccount() = runBlocking {
        addLocal("a")
        addLocal("b")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        rename("a", "Renamed")
        removeLocal("b")
        addLocal("c")
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Renamed", "c" to null), server.topics())
        assertEquals(mapOf("a" to "Renamed", "c" to null), localTopics())
    }

    @Test
    fun laterSync_nothingChanged_onlyFetchesTheAccount() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        server.requests.clear()
        manager.sync()
        assertEquals(listOf("GET /v1/account"), server.requests)
    }

    @Test
    fun offlineChanges_areKeptAndSentLater() = runBlocking {
        addLocal("a")
        addLocal("b")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()

        // The account can be read, but changes fail (flaky connection)
        server.failSubscriptionChanges = true
        addLocal("c")
        removeLocal("b")
        rename("a", "Renamed")
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Renamed", "c" to null), localTopics()) // Nothing undone on the phone
        assertEquals(mapOf<String, String?>("a" to null, "b" to null), server.topics())

        // Back online
        server.failSubscriptionChanges = false
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
        assertEquals(mapOf("a" to "Renamed", "c" to null), server.topics())
        assertEquals(mapOf("a" to "Renamed", "c" to null), localTopics())
    }

    @Test
    fun serverUnreachable_throws_andChangesNothing() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        addLocal("b")
        server.failWith = 503
        try {
            manager.sync()
            fail("expected ApiException")
        } catch (e: AccountApi.ApiException) {
            assertEquals(503, e.status)
        }
        assertTrue(manager.loggedIn())
        assertEquals(setOf("a", "b"), localTopics().keys)
        server.failWith = null
        manager.sync()
        assertEquals(setOf("a", "b"), server.topics().keys)
    }

    // Rejected token

    @Test
    fun revokedToken_logsOutOnce_withoutRetrying() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        server.tokens.clear() // Revoked in the web app
        server.requests.clear()
        assertEquals(AccountManager.SyncResult.Expired, manager.sync())
        assertFalse(manager.loggedIn())
        assertTrue(manager.expired())
        assertEquals("sam", manager.username()) // To say who was logged out
        assertNull(repository.getUser(baseUrl))
        assertNull(repository.getSyncSubscription())
        assertEquals(setOf("a"), localTopics().keys)
        assertTrue(effects.events.contains("loggedOut"))

        // No more requests until the user logs in again
        assertEquals(AccountManager.SyncResult.NotLoggedIn, manager.sync())
        assertEquals(listOf("GET /v1/account"), server.requests)
    }

    @Test
    fun forbidden_isNotARejectedToken() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        server.failWith = 403 // E.g. an IP ban in front of the server
        try {
            manager.sync()
            fail("expected ApiException")
        } catch (_: AccountApi.ApiException) {
            // Expected
        }
        assertTrue(manager.loggedIn())
        assertFalse(manager.expired())
    }

    @Test
    fun loginAgain_afterExpiry_mergesWithoutDuplicates() = runBlocking {
        addLocal("a")
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        server.tokens.clear()
        manager.sync()
        addLocal("b") // While logged out
        manager.login(baseUrl, "sam", "sam-pass")
        assertEquals(AccountManager.SyncResult.NeedsFirstSyncChoice(phoneOnly = 1, accountOnly = 0), manager.sync())
        assertEquals(AccountManager.SyncResult.Done, manager.sync(FirstSyncMode.MERGE))
        assertEquals(setOf("a", "b"), server.topics().keys)
        assertEquals(2, repository.getSubscriptions().size)
    }

    // Token lifetime

    @Test
    fun token_isExtendedWhenItGetsOld_notBefore() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        val token = session.token()!!
        now += 29 * DAY
        manager.sync()
        assertEquals(0, server.requestCount("PATCH /v1/account/token"))
        now += 2 * DAY // Less than 60 days left
        manager.sync()
        assertEquals(1, server.requestCount("PATCH /v1/account/token"))
        assertEquals(now + 90 * DAY, server.tokens[token])
        assertEquals(now + 90 * DAY, session.tokenExpires())
    }

    // Settings

    @Test
    fun prefs_firstSync_takesTheAccounts_andDoesNotPushDefaults() = runBlocking {
        server.minPriority = 4
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        assertEquals(4, repository.getMinPriority())
        assertEquals(Repository.AUTO_DELETE_DEFAULT_SECONDS, repository.getAutoDeleteSeconds())
        assertNull(server.deleteAfter)
        assertEquals(0, server.requestCount("PATCH /v1/account/settings"))
    }

    @Test
    fun prefs_laterSync_bothWays() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        manager.sync()
        repository.setMinPriority(5) // Changed on the phone
        server.deleteAfter = 86400 // Changed on another device
        manager.sync()
        assertEquals(5, server.minPriority)
        assertEquals(86400L, repository.getAutoDeleteSeconds())
        assertEquals(1, server.requestCount("PATCH /v1/account/settings"))

        // And stable afterwards
        manager.sync()
        assertEquals(1, server.requestCount("PATCH /v1/account/settings"))
    }

    // Password

    @Test
    fun changePassword_keepsThePhoneLoggedInWithANewToken() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        val oldToken = session.token()!!
        manager.changePassword("sam-pass", "new-pass")
        assertEquals("new-pass", server.passwords["sam"])
        val newToken = session.token()!!
        assertFalse(oldToken == newToken)
        assertEquals(setOf(newToken), server.tokens.keys)
        assertEquals(AccountManager.SyncResult.Done, manager.sync())
    }

    @Test
    fun changePassword_wrongCurrentPassword_changesNothing() = runBlocking {
        manager.login(baseUrl, "sam", "sam-pass")
        val token = session.token()
        try {
            manager.changePassword("wrong", "new-pass")
            fail("expected ApiException")
        } catch (e: AccountApi.ApiException) {
            assertEquals(40026, e.code)
        }
        assertEquals("sam-pass", server.passwords["sam"])
        assertEquals(token, session.token())
    }

    private suspend fun addLocal(topic: String, displayName: String? = null, upAppId: String? = null) {
        repository.addSubscription(Subscription(
            id = nextId++,
            baseUrl = baseUrl,
            topic = topic,
            instant = true,
            mutedUntil = 0,
            minPriority = Repository.MIN_PRIORITY_USE_GLOBAL,
            autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
            insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
            lastNotificationId = null,
            icon = null,
            upAppId = upAppId,
            upConnectorToken = upAppId?.let { "token-$topic" },
            displayName = displayName,
            dedicatedChannels = false
        ))
    }

    private suspend fun removeLocal(topic: String) {
        repository.removeSubscription(repository.getSubscription(baseUrl, topic)!!)
    }

    private suspend fun rename(topic: String, displayName: String?) {
        repository.updateSubscription(repository.getSubscription(baseUrl, topic)!!.copy(displayName = displayName))
    }

    private suspend fun localTopics(): Map<String, String?> {
        return repository.getSubscriptions().associate { it.topic to it.displayName }
    }

    class RecordingEffects : AccountManager.Effects {
        val events = mutableListOf<String>()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        var onAdded: (suspend (Subscription) -> Unit)? = null

        override suspend fun subscriptionAdded(subscription: Subscription) {
            added.add(subscription.topic)
            onAdded?.invoke(subscription)
        }

        override suspend fun subscriptionRemoved(subscription: Subscription) {
            removed.add(subscription.topic)
        }

        override fun subscriptionsChanged() {
            events.add("subscriptionsChanged")
        }

        override fun loggedIn(syncSubscription: Subscription?) {
            events.add("loggedIn")
        }

        override fun loggedOut(syncSubscription: Subscription?) {
            events.add("loggedOut")
        }
    }

    companion object {
        private const val DAY = 24 * 60 * 60L
    }
}
