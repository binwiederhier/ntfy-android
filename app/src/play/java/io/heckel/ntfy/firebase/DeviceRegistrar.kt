package io.heckel.ntfy.firebase

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.work.PollWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Credentials
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.random.Random

/**
 * Registers this device's Firebase installation ID (FID) and subscriptions with the app server (POST /v1/devices)
 * and switches between FCM topic delivery and device delivery as the server says. A port of the iOS DeviceRegistrar:
 * same protocol, triggers and switching rules. All mutable state is only touched on a single-threaded dispatcher.
 */
class DeviceRegistrar private constructor(
    private val context: Context,
    private val repository: Repository,
    private val stateStore: DeviceStateStore,
    private val messenger: FirebaseMessenger,
    private val api: DeviceApi,
    private val appBaseUrl: String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    // Only touched on the scope's dispatcher
    private var cachedState: DeviceState? = null
    private var fid: String? = null
    private var active = false
    private var fidRequested = false
    private var inFlight = false
    private var rerunPending = false
    private var rerunForce = false
    private var debounceJob: Job? = null
    private var retryJob: Job? = null
    private var refreshJob: Job? = null
    private var retryAttempt = 0

    /**
     * Called from FirebaseService.onRegistered: on FCM's answer to register() and whenever the FID changes. FCM topic
     * subscriptions are not carried over to a new FID, so this re-subscribes them while the app is on FCM topics.
     */
    fun fidReceived(fid: String) {
        scope.launch {
            if (!isValidFid(fid)) {
                Log.w(TAG, "Ignoring invalid Firebase installation ID")
                return@launch
            }
            Log.d(TAG, "Firebase installation ID received: ${fid.take(8)}...")
            this@DeviceRegistrar.fid = fid
            syncFcmTopics()
            runRegistration(force = false)
        }
    }

    /** Subscriptions or credentials changed. Debounced, since subscribe/unsubscribe often come in bursts. */
    fun stateChanged() {
        scope.launch {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(DEBOUNCE_DELAY_MILLIS)
                scope.launch { runRegistration(force = false) } // Outside the debounce job, so a new state change can't cancel a running registration
            }
        }
    }

    /** The "always use device delivery" setting changed: apply it (or the server's value again) right away. */
    fun settingsChanged() {
        scope.launch {
            runRegistration(force = true)
        }
    }

    /**
     * App came to the foreground: ask FCM for the FID once per process, register if the last registration is older
     * than REFRESH_INTERVAL_MILLIS (or the state changed), and keep refreshing every ~3h while in the foreground.
     */
    fun appBecameActive() {
        scope.launch {
            active = true
            if (!fidRequested) {
                fidRequested = true
                messenger.register(onFailure = {
                    scope.launch { fidRequested = false } // Ask again the next time the app comes to the foreground
                })
            }
            runRegistration(force = false)
            scheduleRefresh()
        }
    }

    fun appWentToBackground() {
        scope.launch {
            active = false
            refreshJob?.cancel()
            refreshJob = null
        }
    }

    /** A subscription was added: subscribe its FCM topic, but only while the app is on FCM topics. */
    fun maybeSubscribeFcmTopic(subscription: Subscription) {
        scope.launch {
            if (isFcmTopic(subscription) && loadState().usesFcmTopics) {
                messenger.subscribeAndWait(subscription.topic)
            }
        }
    }

    /**
     * A subscription was removed: unsubscribe its FCM topic, even on device delivery. If leaving all FCM topics failed
     * earlier, the retry only sees the remaining subscriptions and would leave this one behind. UnifiedPush
     * subscriptions are included, since older versions subscribed them when restoring a backup.
     */
    fun maybeUnsubscribeFcmTopic(subscription: Subscription) {
        scope.launch {
            if (subscription.baseUrl == appBaseUrl) {
                messenger.unsubscribeAndWait(subscription.topic)
            }
        }
    }

    // Registration

    /** `report` overrides the reported delivery once, for the first step of a switch to device. */
    private suspend fun runRegistration(force: Boolean, report: DeviceDelivery? = null) {
        if (inFlight) {
            rerunPending = true
            rerunForce = rerunForce || force
            return
        }
        inFlight = true
        val followUp = try {
            register(force, report)
        } catch (e: Exception) {
            Log.w(TAG, "Device registration failed unexpectedly: ${e.message}", e)
            null
        } finally {
            inFlight = false
        }
        if (followUp != null) {
            runRegistration(force = true, report = followUp.report)
        } else {
            runPending()
        }
    }

    /** One registration (or delete) and its side effects. Returns what to register next right away, if anything. */
    private suspend fun register(force: Boolean, report: DeviceDelivery?): FollowUp? {
        val fid = fid
        if (fid == null) {
            Log.d(TAG, "No Firebase installation ID yet, not registering")
            return null
        }
        val state = loadState()
        val reported = report ?: state.delivery
        val request = makeRequest(currentSubscriptions(), appBaseUrl, state.id, fid, BuildConfig.VERSION_NAME, reported)
        val user = repository.getUser(appBaseUrl)
        val authorization = user?.let { Credentials.basic(it.username, it.password, Charsets.UTF_8) }
        val fingerprint = fingerprint(request, authorization)
        val (outcome, decision) = when (val plan = plan(request, state, fingerprint, System.currentTimeMillis(), force || report != null)) {
            is RegistrationPlan.Skip -> return null
            is RegistrationPlan.Register -> {
                val outcome = api.register(request, user)
                if (outcome is DeviceRegistrationOutcome.Registered && outcome.response.rejected.isNotEmpty()) {
                    // TODO: Show a warning on rejected subscriptions ("no permission for push notifications")
                    Log.w(TAG, "Server rejected ${outcome.response.rejected.size} topic(s) for push: ${outcome.response.rejected.joinToString { "${it.topic} (${it.code})" }}")
                }
                val alwaysDevice = repository.getAlwaysDeviceDelivery()
                val overLimit = fcmTopics(currentSubscriptions(), appBaseUrl).size > MAX_TOPICS
                Pair(outcome, decide(outcome, loadState(), reported, alwaysDevice, overLimit, fingerprint, System.currentTimeMillis()))
            }
            is RegistrationPlan.Delete -> {
                val outcome = api.delete(plan.id, user)
                Pair(outcome, decideAfterDelete(outcome, loadState(), fingerprint, System.currentTimeMillis()))
            }
        }
        val (newState, actions) = decision

        // The device id is a secret, so the outcome is not logged as a whole
        Log.d(TAG, "Registration done: ${describe(outcome)}, delivery ${newState.delivery.value}, actions $actions")
        saveState(newState)
        if (actions.unsubscribeFcmTopics) {
            scope.launch { unsubscribeFcmTopics() }
        }
        if (actions.pollAllLater) {
            schedulePollAll()
        }
        if (actions.retry) {
            scheduleRetry(actions.retryAfterMillis)
        } else {
            retryAttempt = 0
            retryJob?.cancel()
            retryJob = null
            scheduleRefresh()
        }
        if (actions.subscribeFcmTopics) {
            // Still in flight until the subscribes are done, so nothing reports a delivery in between
            val succeeded = forEachFcmTopic(subscribe = true)
            val (afterState, afterActions) = afterFcmSubscribe(succeeded, loadState())
            saveState(afterState)
            if (afterActions.retry) {
                scheduleRetry(afterActions.retryAfterMillis)
            }
            return afterActions.report?.let { FollowUp(report = it) }
        }
        return actions.report?.let { FollowUp(report = it) }
    }

    private suspend fun runPending() {
        if (!rerunPending) {
            return
        }
        val force = rerunForce
        rerunPending = false
        rerunForce = false
        runRegistration(force)
    }

    private fun scheduleRetry(retryAfterMillis: Long?) {
        val delayMillis = retryDelay(retryAttempt, Random.nextDouble(), retryAfterMillis)
        retryAttempt++
        Log.d(TAG, "Retrying registration in ${delayMillis / 1000}s")
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMillis)
            scope.launch { runRegistration(force = true) } // Outside the retry job, which the registration itself cancels
        }
    }

    /** Periodic refresh while the app is in the foreground, so server-side flips reach running apps too. */
    private fun scheduleRefresh() {
        if (!active) {
            return
        }
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(refreshDelay(Random.nextDouble()))
            scope.launch { runRegistration(force = true) } // Outside the refresh job, which the registration itself cancels
        }
    }

    /** Covers messages that fell between the two paths during a switch: polls all subscriptions since lastNotificationId. */
    private fun schedulePollAll() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val workRequest = OneTimeWorkRequest.Builder(PollWorker::class.java)
            .setInitialDelay(POLL_ALL_DELAY_MILLIS, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .build()
        Log.d(TAG, "Polling all subscriptions in ${POLL_ALL_DELAY_MILLIS / 1000}s")
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_POLL_ALL_AFTER_SWITCH, ExistingWorkPolicy.REPLACE, workRequest)
    }

    // FCM topics

    /**
     * On a new FID: re-subscribe all FCM topics while on them (and ~control, which is kept on device delivery for the
     * foreground service keepalive), or finish a failed unsubscribe.
     */
    private fun syncFcmTopics() {
        scope.launch {
            messenger.subscribeAndWait(ApiService.CONTROL_TOPIC)
            val state = loadState() // After the await: a registration may have switched meanwhile
            if (state.usesFcmTopics) {
                forEachFcmTopic(subscribe = true)
            } else if (state.needsFcmUnsubscribe) {
                unsubscribeFcmTopics()
            }
        }
    }

    /** Leaves all FCM topics. needsFcmUnsubscribe is cleared only if every unsubscribe worked; else the next FID retries. */
    private suspend fun unsubscribeFcmTopics() {
        val succeeded = forEachFcmTopic(subscribe = false)
        val state = loadState()
        // A switch back to topic may have happened meanwhile
        if (!succeeded || state.delivery != DeviceDelivery.DEVICE) {
            return
        }
        saveState(state.copy(needsFcmUnsubscribe = false))
        Log.d(TAG, "Left all FCM topics")
    }

    /** Subscribes or unsubscribes all FCM topics; true if every call worked. */
    private suspend fun forEachFcmTopic(subscribe: Boolean): Boolean {
        val currentTopics = suspend { fcmTopics(currentSubscriptions(), appBaseUrl) }
        val call: suspend (String) -> Boolean = { topic ->
            if (subscribe) messenger.subscribeAndWait(topic) else messenger.unsubscribeAndWait(topic)
        }
        return forEachTopicInRounds(currentTopics, call)
    }

    private fun isFcmTopic(subscription: Subscription): Boolean {
        return subscription.baseUrl == appBaseUrl && subscription.upAppId == null
    }

    private suspend fun currentSubscriptions(): List<DeviceSubscription> {
        return repository.getSubscriptions().map { DeviceSubscription(it.baseUrl, it.topic, it.upAppId) }
    }

    private fun loadState(): DeviceState {
        return cachedState ?: stateStore.load().also { cachedState = it }
    }

    private fun saveState(state: DeviceState) {
        cachedState = state
        stateStore.save(state)
    }

    private data class FollowUp(
        val report: DeviceDelivery? // Null: register with the stored delivery
    )

    companion object {
        const val MAX_TOPICS = Repository.MAX_APP_BASE_URL_SUBSCRIPTIONS // Server limit per device (40070 above it)
        const val REFRESH_INTERVAL_MILLIS = 3 * 3600 * 1000L
        const val RETRY_BASE_DELAY_MILLIS = 30_000L
        const val RETRY_MAX_DELAY_MILLIS = 3600 * 1000L

        private const val TAG = "NtfyDeviceRegistrar"
        private const val PLATFORM = "android"
        private const val STATE_FILE = "device_registration.json"
        private const val DEBOUNCE_DELAY_MILLIS = 2_000L
        private const val POLL_ALL_DELAY_MILLIS = 60_000L
        private const val WORK_NAME_POLL_ALL_AFTER_SWITCH = "NtfyPollWorkerAfterSwitch"
        private const val MAX_RETRY_EXPONENT = 20
        private const val REFRESH_JITTER = 0.1

        // Registration failures that send a device on device delivery back to FCM topics, besides any permanent 4xx (see
        // isPermanent, e.g. 401 or too many topics): too many new devices (42912), registry full (50702)
        private val fallbackToTopicCodes = setOf(42912, 50702)

        // 4xx worth retrying as is; any other 4xx fails the same way every time
        private val retryableClientStatuses = setOf(408, 409, 429)

        private val fidRegex = Regex("^[A-Za-z0-9_-]{1,512}$")

        @Volatile
        private var instance: DeviceRegistrar? = null

        fun getInstance(context: Context): DeviceRegistrar {
            return instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(context: Context): DeviceRegistrar {
            val appBaseUrl = context.getString(R.string.app_base_url)
            val repository = Repository.getInstance(context)
            return DeviceRegistrar(
                context = context,
                repository = repository,
                stateStore = DeviceStateStore(File(context.noBackupFilesDir, STATE_FILE)),
                messenger = FirebaseMessenger(),
                api = DeviceApi(context, repository, appBaseUrl),
                appBaseUrl = appBaseUrl
            )
        }

        /**
         * Full state, every time: the server replaces what it has. Sorted, so the fingerprint only changes with the state.
         * At most MAX_TOPICS: above that the app stays on FCM topics (see decide), and the row only has to stay current.
         */
        fun makeRequest(
            subscriptions: List<DeviceSubscription>,
            appBaseUrl: String,
            id: String?,
            fid: String,
            version: String,
            delivery: DeviceDelivery
        ): DeviceRegistrationRequest {
            val topics = fcmTopics(subscriptions, appBaseUrl)
                .take(MAX_TOPICS)
                .map { DeviceTopic(it) }
            return DeviceRegistrationRequest(
                id = id,
                fid = fid,
                platform = PLATFORM,
                version = version,
                delivery = delivery,
                topics = topics
            )
        }

        /**
         * The FCM topics this app subscribes while on topic delivery, as the app always did: subscriptions on the app
         * server by name. Self-hosted subscriptions are instant or polled and never had an FCM topic on Android, and
         * UnifiedPush subscriptions are instant. ~control (keepalive) is not part of this set; it is kept either way.
         */
        fun fcmTopics(subscriptions: List<DeviceSubscription>, appBaseUrl: String): List<String> {
            return subscriptions
                .filter { it.baseUrl == appBaseUrl && it.upAppId == null }
                .map { it.topic }
                .distinct()
                .sorted()
        }

        /**
         * Runs the call for every topic at once, then again for topics added meanwhile (the list is read per round), so
         * a subscription added during a switch isn't left on the wrong path. True if every call worked.
         */
        suspend fun forEachTopicInRounds(currentTopics: suspend () -> List<String>, call: suspend (String) -> Boolean): Boolean {
            val handled = mutableSetOf<String>()
            while (true) {
                val topics = currentTopics().filter { it !in handled }
                if (topics.isEmpty()) {
                    return true
                }
                val results = coroutineScope {
                    topics.map { topic ->
                        async { call(topic) }
                    }.awaitAll()
                }
                if (!results.all { it }) {
                    return false
                }
                handled.addAll(topics)
            }
        }

        fun isValidFid(fid: String): Boolean {
            return fidRegex.matches(fid)
        }

        /** The id is left out: the first response assigns it, which must not count as a change. */
        fun fingerprint(request: DeviceRegistrationRequest, authorization: String?): String {
            val input = request.copy(id = null).toJson() + "\n" + (authorization ?: "")
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun plan(request: DeviceRegistrationRequest, state: DeviceState, fingerprint: String, now: Long, force: Boolean): RegistrationPlan {
            if (request.topics.isEmpty()) {
                return state.id?.let { RegistrationPlan.Delete(it) } ?: RegistrationPlan.Skip
            }
            if (force || state.fingerprint != fingerprint) {
                return RegistrationPlan.Register
            }
            val lastRegisteredAt = state.lastRegisteredAt ?: return RegistrationPlan.Register
            return if (now - lastRegisteredAt >= REFRESH_INTERVAL_MILLIS) RegistrationPlan.Register else RegistrationPlan.Skip
        }

        /**
         * The switching rules. `reported` is the delivery the request carried, `alwaysDevice`
         * the experimental setting that overrides the server's value. `overLimit` (more than MAX_TOPICS topics) overrides
         * both: device delivery would only cover the registered topics, so the app stays on FCM topics.
         */
        fun decide(
            outcome: DeviceRegistrationOutcome,
            state: DeviceState,
            reported: DeviceDelivery,
            alwaysDevice: Boolean,
            overLimit: Boolean,
            fingerprint: String,
            now: Long
        ): Pair<DeviceState, SwitchActions> {
            var next = state
            var actions = SwitchActions()
            when (outcome) {
                is DeviceRegistrationOutcome.Registered -> {
                    val response = outcome.response
                    if (!response.id.isNullOrEmpty()) {
                        next = next.copy(id = response.id)
                    }
                    next = next.copy(lastRegisteredAt = now, fingerprint = fingerprint)
                    val wanted = when {
                        overLimit -> DeviceDelivery.TOPIC
                        alwaysDevice -> DeviceDelivery.DEVICE
                        else -> response.requestedDelivery
                    }
                    when {
                        state.delivery == DeviceDelivery.TOPIC && wanted == DeviceDelivery.DEVICE && reported == DeviceDelivery.DEVICE -> {
                            // The server knows we're on device delivery now; only then leave the FCM topics
                            next = next.copy(delivery = DeviceDelivery.DEVICE, needsFcmUnsubscribe = true)
                            actions = SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true)
                        }
                        state.delivery == DeviceDelivery.TOPIC && wanted == DeviceDelivery.DEVICE -> {
                            actions = SwitchActions(report = DeviceDelivery.DEVICE)
                        }
                        state.delivery == DeviceDelivery.TOPIC && reported == DeviceDelivery.DEVICE -> {
                            // The server changed its mind between the two steps; we never left the FCM topics
                            actions = SwitchActions(report = DeviceDelivery.TOPIC)
                        }
                        state.delivery == DeviceDelivery.DEVICE && wanted == DeviceDelivery.TOPIC -> {
                            actions = SwitchActions(subscribeFcmTopics = true)
                        }
                        state.delivery == DeviceDelivery.DEVICE -> {
                            actions = SwitchActions(unsubscribeFcmTopics = state.needsFcmUnsubscribe)
                        }
                    }
                }
                is DeviceRegistrationOutcome.NotFound -> {
                    if (state.delivery == DeviceDelivery.DEVICE) {
                        actions = SwitchActions(subscribeFcmTopics = true)
                    } else {
                        // Old server: stay on FCM topics, ask again after the refresh interval or when the state changes
                        next = next.copy(lastRegisteredAt = now, fingerprint = fingerprint)
                    }
                }
                is DeviceRegistrationOutcome.Failed -> {
                    val error = outcome.error
                    val permanent = isPermanent(error)
                    val fallsBack = permanent || error.code in fallbackToTopicCodes
                    if (state.delivery == DeviceDelivery.DEVICE && fallsBack) {
                        actions = SwitchActions(subscribeFcmTopics = true)
                    } else if (!permanent) {
                        actions = SwitchActions(retry = true, retryAfterMillis = error.retryAfterMillis)
                    }
                    // A permanent failure on topic isn't retried: the next open or change registers again
                }
                is DeviceRegistrationOutcome.Deleted -> {
                    actions = SwitchActions(retry = true)
                }
            }
            return Pair(next, actions)
        }

        /** A 4xx the same request gets again, so retrying it as is can't help. */
        fun isPermanent(error: DeviceRegistrationError): Boolean {
            val status = error.status ?: return false
            return status in 400..499 && status !in retryableClientStatuses
        }

        /**
         * After subscribing all FCM topics on the way back to topic. Only if every subscribe worked is the app on topic
         * and reports it; else it stays on device delivery and retries with backoff.
         */
        fun afterFcmSubscribe(succeeded: Boolean, state: DeviceState): Pair<DeviceState, SwitchActions> {
            val next = state.copy(fingerprint = null)
            if (!succeeded) {
                return Pair(next, SwitchActions(retry = true))
            }
            return Pair(next.copy(delivery = DeviceDelivery.TOPIC, needsFcmUnsubscribe = false), SwitchActions(report = DeviceDelivery.TOPIC))
        }

        /**
         * After DELETE /v1/devices/<id> (no subscriptions left). 404 means the server forgot us already.
         * The delivery stays: the next subscription registers again and the server's answer decides.
         */
        fun decideAfterDelete(outcome: DeviceRegistrationOutcome, state: DeviceState, fingerprint: String, now: Long): Pair<DeviceState, SwitchActions> {
            return when (outcome) {
                is DeviceRegistrationOutcome.Deleted, is DeviceRegistrationOutcome.NotFound -> {
                    Pair(state.copy(id = null, lastRegisteredAt = now, fingerprint = fingerprint), SwitchActions())
                }
                is DeviceRegistrationOutcome.Registered -> {
                    Pair(state, SwitchActions(retry = true))
                }
                is DeviceRegistrationOutcome.Failed -> {
                    Pair(state, SwitchActions(retry = true, retryAfterMillis = outcome.error.retryAfterMillis))
                }
            }
        }

        /**
         * Exponential backoff from RETRY_BASE_DELAY_MILLIS, capped at RETRY_MAX_DELAY_MILLIS, with +-50% jitter so a
         * server outage doesn't end in a synchronized retry storm. A Retry-After (429) is the minimum. `random` is in [0, 1).
         */
        fun retryDelay(attempt: Int, random: Double, retryAfterMillis: Long? = null): Long {
            val exponent = attempt.coerceIn(0, MAX_RETRY_EXPONENT)
            val base = minOf(RETRY_BASE_DELAY_MILLIS * 2.0.pow(exponent), RETRY_MAX_DELAY_MILLIS.toDouble())
            val backoff = (base * (0.5 + random)).toLong()
            if (retryAfterMillis == null || retryAfterMillis <= 0) {
                return backoff
            }
            return maxOf(backoff, (retryAfterMillis * (1 + random * REFRESH_JITTER)).toLong())
        }

        /** REFRESH_INTERVAL_MILLIS +-10%, so running apps don't refresh in lockstep. `random` is in [0, 1). */
        fun refreshDelay(random: Double): Long {
            return (REFRESH_INTERVAL_MILLIS * (1 - REFRESH_JITTER + 2 * REFRESH_JITTER * random)).toLong()
        }

        private fun describe(outcome: DeviceRegistrationOutcome): String {
            return when (outcome) {
                is DeviceRegistrationOutcome.Registered -> "registered (requested_delivery ${outcome.response.requestedDelivery.value}, ${outcome.response.rejected.size} rejected)"
                is DeviceRegistrationOutcome.Deleted -> "deleted"
                is DeviceRegistrationOutcome.NotFound -> "not found"
                is DeviceRegistrationOutcome.Failed -> "failed (${outcome.error.reason}, code ${outcome.error.code ?: "-"})"
            }
        }
    }
}
