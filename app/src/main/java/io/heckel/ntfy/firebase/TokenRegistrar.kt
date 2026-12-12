package io.heckel.ntfy.firebase

import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

// Where the device state comes from (Room and the shared preferences)
interface DeviceStateSource {
    suspend fun subscriptions(): List<Subscription>
    fun globalMutedUntil(): Long
    fun globalMinPriority(): Int
    suspend fun user(baseUrl: String): User?
}

// What the registrar remembers between runs (shared preferences)
interface RegistrarStore {
    var deviceId: String?
    var leftFcmTopics: Boolean // True once all FCM topics (incl. ~control) were left after a registration
    var lastStateHash: String? // Hash of the last state the server accepted (null = send again)
    var lastRegisteredAt: Long // Millis
    var refreshIntervalSeconds: Long
    var rejectedTopics: Set<String>
}

// Firebase (FirebaseMessenger); the F-Droid stub has no token, which turns the registrar off
interface PushMessenger {
    suspend fun token(): String?
    suspend fun subscribe(topic: String): Boolean // FCM topic subscribe, true on success
    suspend fun unsubscribe(topic: String): Boolean // FCM topic unsubscribe, true on success
}

interface DeviceApi {
    suspend fun register(request: DeviceRequest, user: User?): RegisterResult
    suspend fun delete(id: String, user: User?): DeleteResult
}

interface PollScheduler {
    fun schedulePollAll(delayMillis: Long)
}

enum class SyncOutcome {
    NO_TOKEN, UNCHANGED, REGISTERED, NOT_SUPPORTED, DELETED, RETRY, FAILED
}

/**
 * Registers this device and its ntfy.sh subscriptions with ntfy.sh (POST /v1/devices), so the server
 * sends pushes to the FCM token instead of FCM topics. See plans/261127-device-token-delivery.md.
 *
 * Switching is "register first, unsubscribe after": the app leaves its FCM topics (and ~control) only
 * after the server confirmed the registration with fcm_topics=false, so it is never without a path.
 * On fcm_topics=true (emergency hatch) or a 404 (old server) it stays on or rejoins the FCM topics.
 * Errors leave everything as it is. After every switch, all subscriptions are polled a minute later
 * to cover a message that fell between the two paths.
 *
 * The full state is sent every time. A state that the server already accepted is not sent again
 * until the server's refresh interval passed, so callers can call sync() as often as they like.
 */
class TokenRegistrar(
    private val appBaseUrl: String,
    private val version: String,
    private val source: DeviceStateSource,
    private val store: RegistrarStore,
    private val messenger: PushMessenger,
    private val api: DeviceApi,
    private val scheduler: PollScheduler,
    private val clock: () -> Long // Millis
) {
    private val mutex = Mutex() // Protects the store and the FCM topic subscriptions

    suspend fun sync(force: Boolean = false): SyncOutcome = mutex.withLock {
        syncNoLock(force)
    }

    /** Subscribes an FCM topic for a new subscription, but only while the app is still on FCM topics. */
    suspend fun subscribeTopic(baseUrl: String, topic: String) = mutex.withLock {
        if (baseUrl == appBaseUrl && !store.leftFcmTopics) {
            messenger.subscribe(topic)
        }
    }

    /** Unsubscribes an FCM topic for a removed subscription, but only while the app is still on FCM topics. */
    suspend fun unsubscribeTopic(baseUrl: String, topic: String) = mutex.withLock {
        if (baseUrl == appBaseUrl && !store.leftFcmTopics) {
            messenger.unsubscribe(topic)
        }
    }

    /** Joins ~control (keepalive for the foreground service) while the app is on FCM topics. */
    suspend fun ensureControlTopic() = mutex.withLock {
        if (!store.leftFcmTopics) {
            messenger.subscribe(ApiService.CONTROL_TOPIC)
        }
    }

    /**
     * A keepalive arrived. On FCM topics, one that did not come through ~control means we are not
     * on ~control (anymore), so we join it. Registered devices get keepalives by token (no topic).
     */
    suspend fun keepaliveReceived(topic: String?) = mutex.withLock {
        if (!store.leftFcmTopics && topic != ApiService.CONTROL_TOPIC) {
            messenger.subscribe(ApiService.CONTROL_TOPIC)
        }
    }

    /** True if the server rejected the topic in the last registration (no read permission). */
    fun isRejected(baseUrl: String, topic: String): Boolean {
        return baseUrl == appBaseUrl && topic in store.rejectedTopics
    }

    private suspend fun syncNoLock(force: Boolean): SyncOutcome {
        // No token (F-Droid, no Play services): nothing to register, FCM topics as before
        val token = messenger.token() ?: return SyncOutcome.NO_TOKEN
        val user = source.user(appBaseUrl)
        val request = buildDeviceRequest(
            id = store.deviceId,
            fcmToken = token,
            version = version,
            appBaseUrl = appBaseUrl,
            globalMutedUntil = source.globalMutedUntil(),
            globalMinPriority = source.globalMinPriority(),
            subscriptions = source.subscriptions()
        )
        if (request.topics.isEmpty()) {
            return unregisterNoLock(user)
        }

        // Skip if the server already has this exact state and it is not due for a refresh
        val hash = stateHash(request, user)
        val due = clock() - store.lastRegisteredAt >= store.refreshIntervalSeconds * 1000
        if (!force && !due && hash == store.lastStateHash) {
            return SyncOutcome.UNCHANGED
        }

        // Register first, switch after
        Log.d(TAG, "Registering device with ${request.topics.size} topic(s), new device: ${request.id == null}")
        return when (val result = api.register(request, user)) {
            is RegisterResult.Registered -> {
                store.deviceId = result.id // Always store it, the server may have forgotten the old one
                store.refreshIntervalSeconds = result.refreshIntervalSeconds
                store.rejectedTopics = result.rejectedTopics.toSet()
                store.lastRegisteredAt = clock()
                val switched = if (result.fcmTopics) {
                    rejoinFcmTopicsNoLock(request.topics)
                } else {
                    leaveFcmTopicsNoLock(request.topics)
                }
                store.lastStateHash = if (switched) hash else null // Retry a failed switch on the next sync
                Log.d(TAG, "Device registered, fcm_topics=${result.fcmTopics}, rejected=${result.rejectedTopics.size}, switched=$switched")
                SyncOutcome.REGISTERED
            }
            is RegisterResult.NotSupported -> {
                // Old server: stay on (or go back to) FCM topics, and try again on refresh or state change
                val switched = rejoinFcmTopicsNoLock(request.topics)
                store.lastRegisteredAt = clock()
                store.lastStateHash = if (switched) hash else null
                Log.d(TAG, "Device registration not supported by server, staying on FCM topics")
                SyncOutcome.NOT_SUPPORTED
            }
            is RegisterResult.Failed -> {
                // Stay as is: either still on FCM topics, or registered with the previous state
                Log.w(TAG, "Device registration failed: http=${result.httpCode}, code=${result.errorCode}, retryable=${result.retryable}")
                if (result.retryable) SyncOutcome.RETRY else SyncOutcome.FAILED
            }
        }
    }

    private suspend fun unregisterNoLock(user: User?): SyncOutcome {
        // No ntfy.sh subscriptions left: rejoin ~control for the keepalive first, then delete the registration
        if (store.leftFcmTopics && messenger.subscribe(ApiService.CONTROL_TOPIC)) {
            store.leftFcmTopics = false
        }
        val id = store.deviceId ?: return SyncOutcome.UNCHANGED
        Log.d(TAG, "No ntfy.sh subscriptions left, deleting device registration")
        return when (api.delete(id, user)) {
            DeleteResult.DELETED -> {
                store.deviceId = null
                store.lastStateHash = null
                store.rejectedTopics = emptySet()
                SyncOutcome.DELETED
            }
            DeleteResult.FAILED_RETRYABLE -> SyncOutcome.RETRY
            DeleteResult.FAILED -> SyncOutcome.FAILED
        }
    }

    private suspend fun leaveFcmTopicsNoLock(topics: List<DeviceTopic>): Boolean {
        if (store.leftFcmTopics) {
            return true
        }
        val ok = (topics.map { it.topic } + ApiService.CONTROL_TOPIC)
            .map { messenger.unsubscribe(it) } // All of them, no short-circuit
            .all { it }
        if (ok) {
            store.leftFcmTopics = true
        }
        scheduler.schedulePollAll(POLL_AFTER_SWITCH_DELAY_MILLIS)
        return ok
    }

    private suspend fun rejoinFcmTopicsNoLock(topics: List<DeviceTopic>): Boolean {
        if (!store.leftFcmTopics) {
            return true
        }
        val ok = (topics.map { it.topic } + ApiService.CONTROL_TOPIC)
            .map { messenger.subscribe(it) }
            .all { it }
        if (ok) {
            store.leftFcmTopics = false
        }
        scheduler.schedulePollAll(POLL_AFTER_SWITCH_DELAY_MILLIS)
        return ok
    }

    // Hash of everything the server stores for this device, incl. the credentials it was sent with.
    // The id is left out: it is the result of a registration, not part of the state.
    private fun stateHash(request: DeviceRequest, user: User?): String {
        val credentials = if (user != null) "${user.username}:${user.password}" else ""
        val input = request.copy(id = null).toJson() + "\n" + credentials
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "NtfyTokenRegistrar"
        const val POLL_AFTER_SWITCH_DELAY_MILLIS = 60_000L
    }
}
