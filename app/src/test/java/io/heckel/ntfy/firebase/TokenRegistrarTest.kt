package io.heckel.ntfy.firebase

import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import io.heckel.ntfy.firebase.DeviceRegistrationTest.Companion.APP_BASE_URL
import io.heckel.ntfy.firebase.DeviceRegistrationTest.Companion.newSubscription
import io.heckel.ntfy.msg.ApiService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TokenRegistrarTest {
    private val events = mutableListOf<String>()
    private lateinit var source: FakeSource
    private lateinit var store: FakeStore
    private lateinit var messenger: FakeMessenger
    private lateinit var api: FakeApi
    private lateinit var scheduler: FakeScheduler
    private var now = 1_000_000_000L
    private lateinit var registrar: TokenRegistrar

    @Before
    fun setUp() {
        source = FakeSource()
        store = FakeStore()
        messenger = FakeMessenger(events)
        api = FakeApi(events)
        scheduler = FakeScheduler(events)
        registrar = TokenRegistrar(APP_BASE_URL, "1.2.3", source, store, messenger, api, scheduler) { now }
        source.subscriptions = listOf(
            newSubscription(1, APP_BASE_URL, "a"),
            newSubscription(2, APP_BASE_URL, "b"),
            newSubscription(3, "https://ntfy.example.com", "selfhosted")
        )
    }

    @Test
    fun noTokenDoesNothing() = runBlocking {
        messenger.token = null
        assertEquals(SyncOutcome.NO_TOKEN, registrar.sync())
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun firstRegistrationRegistersThenLeavesFcmTopics() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())

        // Register first, unsubscribe after, then poll a minute later
        assertEquals(listOf("register", "unsubscribe:a", "unsubscribe:b", "unsubscribe:${ApiService.CONTROL_TOPIC}", "poll:60000"), events)
        assertNull(api.requests[0].id)
        assertEquals(listOf("a", "b"), api.requests[0].topics.map { it.topic })
        assertEquals("d_1", store.deviceId)
        assertTrue(store.leftFcmTopics)
    }

    @Test
    fun failedUnsubscribeIsRetriedOnNextSync() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        messenger.failing = setOf("b")
        registrar.sync()
        assertFalse(store.leftFcmTopics)

        events.clear()
        messenger.failing = emptySet()
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())
        assertEquals(listOf("register", "unsubscribe:a", "unsubscribe:b", "unsubscribe:${ApiService.CONTROL_TOPIC}", "poll:60000"), events)
        assertTrue(store.leftFcmTopics)
        assertEquals("d_1", api.requests[1].id)
    }

    @Test
    fun unchangedStateIsSkippedUntilRefreshInterval() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false, refreshInterval = 3600)
        registrar.sync()
        events.clear()

        assertEquals(SyncOutcome.UNCHANGED, registrar.sync())
        assertEquals(emptyList<String>(), events)

        now += 3600 * 1000L
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())
        assertEquals(listOf("register"), events) // Already off FCM topics, nothing else to do
    }

    @Test
    fun forceRegistersEvenIfUnchanged() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()
        assertEquals(SyncOutcome.REGISTERED, registrar.sync(force = true))
        assertEquals(listOf("register"), events)
    }

    @Test
    fun stateChangesRegisterAgain() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()

        // Topic muted
        source.subscriptions = listOf(newSubscription(1, APP_BASE_URL, "a", mutedUntil = Repository.MUTED_UNTIL_FOREVER), newSubscription(2, APP_BASE_URL, "b"))
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())

        // Global min priority
        source.minPriority = 4
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())

        // Login added
        source.user = User(APP_BASE_URL, "phil", "secret")
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())
        assertEquals(source.user, api.users.last())

        // Password changed
        source.user = User(APP_BASE_URL, "phil", "secret2")
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())
        assertEquals(SyncOutcome.UNCHANGED, registrar.sync())
        assertEquals(5, api.requests.size)
    }

    @Test
    fun returnedIdReplacesStoredId() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        api.next = registered(id = "d_2", fcmTopics = false)
        registrar.sync(force = true)
        assertEquals("d_1", api.requests[1].id)
        assertEquals("d_2", store.deviceId)
    }

    @Test
    fun emergencyHatchRejoinsFcmTopics() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()

        api.next = registered(id = "d_1", fcmTopics = true)
        assertEquals(SyncOutcome.REGISTERED, registrar.sync(force = true))
        assertEquals(listOf("register", "subscribe:a", "subscribe:b", "subscribe:${ApiService.CONTROL_TOPIC}", "poll:60000"), events)
        assertFalse(store.leftFcmTopics)
    }

    @Test
    fun emergencyHatchOnFirstRegistrationStaysOnFcmTopics() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = true)
        assertEquals(SyncOutcome.REGISTERED, registrar.sync())
        assertEquals(listOf("register"), events)
        assertFalse(store.leftFcmTopics)
        assertEquals("d_1", store.deviceId)
    }

    @Test
    fun oldServerStaysOnFcmTopics() = runBlocking {
        api.next = RegisterResult.NotSupported
        assertEquals(SyncOutcome.NOT_SUPPORTED, registrar.sync())
        assertEquals(listOf("register"), events)
        assertFalse(store.leftFcmTopics)
        assertNull(store.deviceId)

        // Not retried until the state changes or the refresh interval passes
        assertEquals(SyncOutcome.UNCHANGED, registrar.sync())
    }

    @Test
    fun oldServerAfterSwitchRejoinsFcmTopics() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()

        api.next = RegisterResult.NotSupported
        assertEquals(SyncOutcome.NOT_SUPPORTED, registrar.sync(force = true))
        assertEquals(listOf("register", "subscribe:a", "subscribe:b", "subscribe:${ApiService.CONTROL_TOPIC}", "poll:60000"), events)
        assertFalse(store.leftFcmTopics)
    }

    @Test
    fun retryableErrorStaysAsIs() = runBlocking {
        api.next = RegisterResult.Failed(503, null, retryable = true)
        assertEquals(SyncOutcome.RETRY, registrar.sync())
        assertEquals(listOf("register"), events)
        assertFalse(store.leftFcmTopics)

        // Not skipped next time
        events.clear()
        api.next = RegisterResult.Failed(429, 42913, retryable = true)
        assertEquals(SyncOutcome.RETRY, registrar.sync())
        assertEquals(listOf("register"), events)
    }

    @Test
    fun permanentErrorStaysAsIs() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()

        api.next = RegisterResult.Failed(400, 40070, retryable = false)
        assertEquals(SyncOutcome.FAILED, registrar.sync(force = true))
        assertEquals(listOf("register"), events)
        assertTrue(store.leftFcmTopics)
        assertEquals("d_1", store.deviceId)
    }

    @Test
    fun rejectedTopicsAreStored() = runBlocking {
        api.next = RegisterResult.Registered("d_1", fcmTopics = false, rejectedTopics = listOf("b"), refreshIntervalSeconds = 86400)
        registrar.sync()
        assertEquals(setOf("b"), store.rejectedTopics)
        assertTrue(registrar.isRejected(APP_BASE_URL, "b"))
        assertFalse(registrar.isRejected(APP_BASE_URL, "a"))
        assertFalse(registrar.isRejected("https://ntfy.example.com", "b"))
    }

    @Test
    fun lastSubscriptionGoneDeletesRegistrationAndRejoinsControl() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()

        source.subscriptions = listOf(newSubscription(3, "https://ntfy.example.com", "selfhosted"))
        assertEquals(SyncOutcome.DELETED, registrar.sync())
        assertEquals(listOf("subscribe:${ApiService.CONTROL_TOPIC}", "delete:d_1"), events)
        assertNull(store.deviceId)
        assertFalse(store.leftFcmTopics)

        // Nothing left to do
        events.clear()
        assertEquals(SyncOutcome.UNCHANGED, registrar.sync())
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun deleteFailureIsRetried() = runBlocking {
        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        source.subscriptions = emptyList()
        api.deleteResult = DeleteResult.FAILED_RETRYABLE
        assertEquals(SyncOutcome.RETRY, registrar.sync())
        assertEquals("d_1", store.deviceId)
    }

    @Test
    fun neverRegisteredWithoutSubscriptionsDoesNothing() = runBlocking {
        source.subscriptions = emptyList()
        assertEquals(SyncOutcome.UNCHANGED, registrar.sync())
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun subscribeTopicOnlyWhileOnFcmTopics() = runBlocking {
        registrar.subscribeTopic(APP_BASE_URL, "c")
        registrar.subscribeTopic("https://ntfy.example.com", "d")
        registrar.unsubscribeTopic(APP_BASE_URL, "c")
        assertEquals(listOf("subscribe:c", "unsubscribe:c"), events)

        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()
        registrar.subscribeTopic(APP_BASE_URL, "e")
        registrar.unsubscribeTopic(APP_BASE_URL, "e")
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun controlTopicOnlyWhileOnFcmTopics() = runBlocking {
        registrar.ensureControlTopic()
        registrar.keepaliveReceived("sometopic")
        registrar.keepaliveReceived(ApiService.CONTROL_TOPIC)
        assertEquals(listOf("subscribe:${ApiService.CONTROL_TOPIC}", "subscribe:${ApiService.CONTROL_TOPIC}"), events)

        api.next = registered(id = "d_1", fcmTopics = false)
        registrar.sync()
        events.clear()
        registrar.ensureControlTopic()
        registrar.keepaliveReceived(null) // Keepalive by token
        assertEquals(emptyList<String>(), events)
    }

    private fun registered(id: String, fcmTopics: Boolean, refreshInterval: Long = 86400): RegisterResult {
        return RegisterResult.Registered(id, fcmTopics, rejectedTopics = emptyList(), refreshIntervalSeconds = refreshInterval)
    }

    private class FakeSource : DeviceStateSource {
        var subscriptions: List<Subscription> = emptyList()
        var mutedUntil = 0L
        var minPriority = Repository.MIN_PRIORITY_ANY
        var user: User? = null

        override suspend fun subscriptions(): List<Subscription> = subscriptions
        override fun globalMutedUntil(): Long = mutedUntil
        override fun globalMinPriority(): Int = minPriority
        override suspend fun user(baseUrl: String): User? = user
    }

    private class FakeStore : RegistrarStore {
        override var deviceId: String? = null
        override var leftFcmTopics: Boolean = false
        override var lastStateHash: String? = null
        override var lastRegisteredAt: Long = 0
        override var refreshIntervalSeconds: Long = DEFAULT_REFRESH_INTERVAL_SECONDS
        override var rejectedTopics: Set<String> = emptySet()
    }

    private class FakeMessenger(private val events: MutableList<String>) : PushMessenger {
        var token: String? = "tok"
        var failing: Set<String> = emptySet()

        override suspend fun token(): String? = token

        override suspend fun subscribe(topic: String): Boolean {
            events.add("subscribe:$topic")
            return topic !in failing
        }

        override suspend fun unsubscribe(topic: String): Boolean {
            events.add("unsubscribe:$topic")
            return topic !in failing
        }
    }

    private class FakeApi(private val events: MutableList<String>) : DeviceApi {
        var next: RegisterResult = RegisterResult.Failed(500, null, retryable = true)
        var deleteResult = DeleteResult.DELETED
        val requests = mutableListOf<DeviceRequest>()
        val users = mutableListOf<User?>()

        override suspend fun register(request: DeviceRequest, user: User?): RegisterResult {
            events.add("register")
            requests.add(request)
            users.add(user)
            return next
        }

        override suspend fun delete(id: String, user: User?): DeleteResult {
            events.add("delete:$id")
            return deleteResult
        }
    }

    private class FakeScheduler(private val events: MutableList<String>) : PollScheduler {
        override fun schedulePollAll(delayMillis: Long) {
            events.add("poll:$delayMillis")
        }
    }
}
