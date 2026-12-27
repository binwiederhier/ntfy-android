package io.heckel.ntfy.firebase

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.work.PollWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
class DeviceRegistrar private constructor(private val context: Context) {
    private val appBaseUrl = context.getString(R.string.app_base_url)
    private val repository = Repository.getInstance(context)
    private val stateStore = DeviceStateStore(File(context.noBackupFilesDir, STATE_FILE))
    private val messenger = FirebaseMessenger()
    private val api = DeviceApi(context, repository, appBaseUrl)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val registrationLock = Mutex()

    // Only touched on the scope's dispatcher
    private var cachedState: DeviceState? = null
    private var debounceJob: Job? = null
    private var retryAttempt = 0

    /**
     * Called from FirebaseService.onRegistered: on FCM's answer to register() (every time the app comes to the
     * foreground) and whenever the FID changes. FCM topic subscriptions are not carried over to a new FID, so a new
     * one re-subscribes them while the app is on FCM topics.
     */
    fun fidReceived(fid: String) {
        scope.launch {
            if (!isValidFid(fid)) {
                Log.w(TAG, "Ignoring invalid Firebase installation ID")
                return@launch
            }
            val changed = fid != loadState().fid
            Log.d(TAG, "Firebase installation ID received: ${fid.take(8)}...${if (changed) " (new)" else ""}")
            if (changed) {
                saveState(loadState().copy(fid = fid, fcmResubscribedAt = null)) // Not carried over; if the round fails, the 12h job retries
            }
            syncFcmTopics(fidChanged = changed)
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

    /** The "Firebase delivery" setting changed: apply it (or the server's value again) right away. */
    fun settingsChanged() {
        scope.launch {
            Log.i(TAG, "Firebase delivery setting changed to ${repository.getFirebaseDelivery()}, registering again")
            runRegistration(force = true)
        }
    }

    /**
     * App came to the foreground: ask FCM for the FID (it answers through fidReceived), and register if the last
     * registration is older than REFRESH_INTERVAL_MILLIS (or the state changed).
     */
    fun appBecameActive() {
        scope.launch {
            messenger.register()
            runRegistration(force = false)
        }
    }

    /** The retry worker fired: register again, continuing the backoff where the (maybe killed) process left off. */
    suspend fun retry(attempt: Int) {
        scope.async {
            retryAttempt = maxOf(retryAttempt, attempt)
            Log.d(TAG, "Retrying registration, attempt $retryAttempt")
            runRegistration(force = true)
        }.await()
    }

    /** First chars of the device id for the settings, or null if not registered yet. */
    suspend fun supportId(): String? {
        return scope.async { supportId(loadState().id) }.await()
    }

    /**
     * The background registration worker fired: register if the last registration is stale (or the state changed).
     * Then, while on FCM topics, subscribe all of them again once a month, to repair one FCM dropped (Firebase
     * recommends no more often, the topic calls are limited per project). Inside the registration lock, so it can't
     * re-subscribe topics that a switch to device is leaving.
     */
    suspend fun refresh() {
        scope.async {
            runRegistration(force = false)
            registrationLock.withLock {
                if (isFcmResubscribeDue(loadState(), System.currentTimeMillis())) {
                    Log.i(TAG, "Monthly re-subscribe of all FCM topics")
                    subscribeAll()
                }
            }
        }.await()
    }

    /** Called on every app start; KEEP leaves an already scheduled refresh alone. */
    fun scheduleRefresh() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME_REFRESH, ExistingPeriodicWorkPolicy.KEEP, refreshWork())
    }

    /** An FCM message was received, counted for the registration. Only app server subscriptions count. */
    fun messageReceived(subscription: Subscription, via: ReceivedVia) {
        if (subscription.baseUrl != appBaseUrl) {
            return
        }
        scope.launch {
            val state = loadState()
            saveState(state.copy(received = countReceived(state.received, via, System.currentTimeMillis())))
        }
    }

    /** A subscription was added: subscribe its FCM topic, but only while the app is on FCM topics. */
    fun maybeSubscribeFcmTopic(subscription: Subscription) {
        scope.launch {
            if (isFcmTopic(subscription) && loadState().usesFcmTopics) {
                messenger.subscribe(subscription.topic)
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
                messenger.unsubscribe(subscription.topic)
            }
        }
    }

    // Registration

    /**
     * Runs one registration at a time; a trigger during a run waits for it, then registers with the newer state. A
     * switch takes a second step right after the first, inside the same lock.
     */
    private suspend fun runRegistration(force: Boolean) {
        registrationLock.withLock {
            val deliveryToReport = registerSafely(force, null) ?: return
            registerSafely(force = true, deliveryToReport) // Second step of a switch; its answer is not followed, so a flipping server can't loop
        }
    }

    private suspend fun registerSafely(force: Boolean, deliveryToReport: Delivery?): Delivery? {
        return try {
            register(force, deliveryToReport)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Device registration failed unexpectedly: ${e.message}", e)
            scheduleRetry(null)
            null
        }
    }

    /**
     * One registration and its side effects. `deliveryToReport` overrides the reported delivery, for the second step
     * of a switch. Returns the delivery to report right away in a second step, if any.
     */
    private suspend fun register(force: Boolean, deliveryToReport: Delivery?): Delivery? {
        val fid = loadState().fid
        if (fid == null) {
            Log.d(TAG, "No Firebase installation ID yet, not registering")
            return null
        }
        val state = loadState()
        val delivery = deliveryToReport ?: state.delivery
        val request = makeRequest(repository.getSubscriptions(), appBaseUrl, state.id, fid, BuildConfig.VERSION_NAME, delivery)
            .copy(received = sumReceived(state.received, System.currentTimeMillis()))
        val user = repository.getUser(appBaseUrl)
        val fingerprint = fingerprint(request, user?.let { Credentials.basic(it.username, it.password, Charsets.UTF_8) })

        // No main server (app base URL) subscriptions left: remove the device on the server
        if (request.topics.isEmpty()) {
            val id = state.id ?: return null // Never registered, nothing to remove
            val outcome = api.delete(id, user)
            Log.d(TAG, "Unregistration done: ${describe(outcome)}")
            return apply(decideAfterDelete(outcome, loadState(), fingerprint, System.currentTimeMillis()))
        }

        // Nothing changed, and the last registration is recent
        if (!force && deliveryToReport == null && isFresh(state, fingerprint, System.currentTimeMillis())) {
            Log.d(TAG, "Registration up to date, not registering")
            return null
        }

        // Register
        val outcome = api.register(request, user)
        if (outcome is RegisterOutcome.Failed && isPermanent(outcome.error)) {
            Log.w(TAG, "Registration failed permanently (HTTP ${outcome.error.status}, code ${outcome.error.code}); not retrying until the next change or app open")
        }
        if (outcome is RegisterOutcome.Registered && outcome.response.rejected.isNotEmpty()) {
            // TODO: Show a warning on rejected subscriptions ("no permission for push notifications")
            Log.w(TAG, "Server rejected ${outcome.response.rejected.size} topic(s) for push: ${outcome.response.rejected.joinToString { "${it.topic} (${it.code})" }}")
        }

        // Decide what the answer means for the delivery path, and do it
        val preferred = Delivery.entries.firstOrNull { it.value == repository.getFirebaseDelivery() } // null: follow the server
        val decision = decide(outcome, loadState(), delivery, preferred, fingerprint, System.currentTimeMillis())
        // The device id is a secret, so the outcome is not logged as a whole
        Log.d(TAG, "Registration done: ${describe(outcome)}, delivery ${decision.state.delivery.value}, actions ${decision.actions}")
        return apply(decision)
    }

    /** Saves the decided state and carries out the actions. Returns the delivery to report in a second step, if any. */
    private suspend fun apply(decision: Decision): Delivery? {
        val actions = decision.actions
        val previous = loadState().delivery
        saveState(decision.state)
        if (decision.state.delivery != previous) {
            Log.i(TAG, "Delivery switched from ${previous.value} to ${decision.state.delivery.value}")
        }
        if (actions.unsubscribeFcmTopics) {
            Log.i(TAG, "Leaving all FCM topics (on device delivery)")
            if (!unsubscribeAll()) {
                Log.w(TAG, "Could not leave all FCM topics; the next FID callback or registration tries again")
            }
        }
        if (actions.pollAllLater) {
            schedulePollAll()
        }
        if (actions.retry) {
            scheduleRetry(actions.retryAfterMillis)
        } else if (actions.deliveryToReport == null) {
            // Not after a switch's first step: if the second fails (e.g. 429), the backoff must keep growing, else each
            // retry spends the rate limit on the first step again and the switch never finishes
            retryAttempt = 0
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME_RETRY)
        }
        if (actions.subscribeFcmTopics) {
            // Still holding the registration lock until the subscribes are done, so nothing reports a delivery in between
            Log.i(TAG, "Switching back to FCM topics: subscribing all of them before reporting topic")
            val succeeded = subscribeAll()
            if (!succeeded) {
                Log.w(TAG, "Could not subscribe all FCM topics; staying on device delivery and retrying")
            }
            return apply(afterFcmSubscribe(succeeded, loadState()))
        }
        if (actions.deliveryToReport != null) {
            Log.i(TAG, "Reporting ${actions.deliveryToReport.value} in a second step")
        }
        return actions.deliveryToReport
    }

    /** Through WorkManager, so the retry survives the process being killed and waits for a network. */
    private fun scheduleRetry(retryAfterMillis: Long?) {
        val delayMillis = retryDelay(retryAttempt, Random.nextDouble(), retryAfterMillis)
        retryAttempt++
        Log.d(TAG, "Retrying registration in ${delayMillis / 1000}s")
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_RETRY, ExistingWorkPolicy.REPLACE, retryWork(delayMillis, retryAttempt))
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
     * On every FID callback, so on every app open: subscribe ~control (kept on device delivery too, for the foreground
     * service keepalive) and finish a failed unsubscribe. On a new FID, also re-subscribe all FCM topics while on them.
     */
    private fun syncFcmTopics(fidChanged: Boolean) {
        scope.launch {
            messenger.subscribe(ApiService.CONTROL_TOPIC)
            // Under the registration lock, like the FCM topic calls of a switch, so the two can't overlap
            registrationLock.withLock {
                val state = loadState()
                if (state.usesFcmTopics && fidChanged) {
                    Log.i(TAG, "New Firebase installation ID: subscribing all FCM topics again")
                    subscribeAll() // Counts as the monthly one
                } else if (!state.usesFcmTopics && state.needsFcmUnsubscribe) {
                    Log.i(TAG, "Leaving FCM topics left over from an earlier switch to device delivery")
                    unsubscribeAll()
                }
            }
        }
    }

    /** Subscribes all FCM topics; if every call worked, saves when (for the monthly re-subscribe). True if so. */
    private suspend fun subscribeAll(): Boolean {
        val succeeded = subscribeOrUnsubscribeAll(subscribe = true)
        if (succeeded) {
            saveState(loadState().copy(fcmResubscribedAt = System.currentTimeMillis()))
        }
        return succeeded
    }

    /** Unsubscribes all FCM topics; if every call worked, clears needsFcmUnsubscribe. True if so. */
    private suspend fun unsubscribeAll(): Boolean {
        val succeeded = subscribeOrUnsubscribeAll(subscribe = false)
        if (succeeded) {
            saveState(loadState().copy(needsFcmUnsubscribe = false))
        }
        return succeeded
    }

    /**
     * Subscribes or unsubscribes all FCM topics, then again for topics added meanwhile (the list is read per round), so
     * a subscription added during a switch isn't left on the wrong path. True if every call worked. Gives up after
     * FCM_TOPIC_MAX_ROUNDS, as if a call failed, so subscriptions added non-stop can't keep it going forever. One call
     * at a time: FCM runs them one by one anyway, so firing all at once only makes the last ones hit the call timeout.
     */
    private suspend fun subscribeOrUnsubscribeAll(subscribe: Boolean): Boolean {
        val what = if (subscribe) "Subscribing" else "Unsubscribing"
        val handled = mutableSetOf<String>()
        repeat(FCM_TOPIC_MAX_ROUNDS) {
            val topics = fcmTopics(repository.getSubscriptions(), appBaseUrl).filter { it !in handled }
            if (topics.isEmpty()) {
                Log.d(TAG, "${if (subscribe) "Subscribed to" else "Unsubscribed from"} ${handled.size} FCM topic(s)")
                return true
            }
            for (topic in topics) {
                // Removed meanwhile: its unsubscribe already went out, so subscribing it now would leave it behind
                if (subscribe && topic !in fcmTopics(repository.getSubscriptions(), appBaseUrl)) {
                    continue
                }
                val succeeded = if (subscribe) messenger.subscribe(topic) else messenger.unsubscribe(topic)
                if (!succeeded) {
                    Log.w(TAG, "$what FCM topics stopped after ${handled.size + topics.indexOf(topic)} topic(s): $topic failed")
                    return false
                }
            }
            handled.addAll(topics)
        }
        Log.w(TAG, "FCM topics still changing after $FCM_TOPIC_MAX_ROUNDS rounds, giving up for now")
        return false
    }

    private fun isFcmTopic(subscription: Subscription): Boolean {
        return subscription.baseUrl == appBaseUrl && subscription.upAppId == null
    }

    private fun loadState(): DeviceState {
        return cachedState ?: stateStore.load().also { cachedState = it }
    }

    private fun saveState(state: DeviceState) {
        cachedState = state
        stateStore.save(state)
    }

    companion object {
        const val REFRESH_INTERVAL_MILLIS = 3 * 3600 * 1000L
        const val RETRY_BASE_DELAY_MILLIS = 30_000L
        const val RETRY_MAX_DELAY_MILLIS = 3600 * 1000L

        private const val TAG = "NtfyDeviceRegistrar"
        private const val MAX_TOPICS = 100 // Server limit per device; topics past it aren't registered
        private const val PLATFORM = "android"
        private const val STATE_FILE = "device_registration.json"
        private const val DEBOUNCE_DELAY_MILLIS = 2_000L
        private const val POLL_ALL_DELAY_MILLIS = 60_000L
        private const val FCM_TOPIC_MAX_ROUNDS = 10
        private const val WORK_NAME_POLL_ALL_AFTER_SWITCH = "NtfyPollWorkerAfterSwitch"
        private const val WORK_NAME_RETRY = "NtfyDeviceRegistrationRetry"
        private const val MAX_RETRY_EXPONENT = 20
        private const val RETRY_AFTER_JITTER = 0.1
        private const val BACKGROUND_REFRESH_INTERVAL_MILLIS = 12 * 3600 * 1000L
        private const val WORK_NAME_REFRESH = "NtfyDeviceRegistrationRefresh"
        private const val HOUR_MILLIS = 3600 * 1000L
        private const val FCM_RESUBSCRIBE_INTERVAL_MILLIS = 30 * 24 * HOUR_MILLIS
        private const val RECEIVED_WINDOW_HOURS = 24
        private const val SUPPORT_ID_LENGTH = 8 // Same prefix as the server logs (maskSecret)

        // 4xx worth retrying as is; any other 4xx fails the same way every time
        private val retryableClientStatuses = setOf(408, 409, 429)

        private val fidRegex = Regex("^[A-Za-z0-9_-]{1,512}$")

        @Volatile
        private var instance: DeviceRegistrar? = null

        fun getInstance(context: Context): DeviceRegistrar {
            return instance ?: synchronized(this) {
                instance ?: DeviceRegistrar(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Full state, every time: the server replaces what it has. Sorted, so the fingerprint only changes with the state.
         * Capped at the server's limit per device.
         */
        fun makeRequest(
            subscriptions: List<Subscription>,
            appBaseUrl: String,
            id: String?,
            fid: String,
            version: String,
            delivery: Delivery
        ): RegisterRequest {
            val topics = fcmTopics(subscriptions, appBaseUrl)
                .take(MAX_TOPICS)
                .map { RegisterTopic(it) }
            return RegisterRequest(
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
        fun fcmTopics(subscriptions: List<Subscription>, appBaseUrl: String): List<String> {
            return subscriptions
                .filter { it.baseUrl == appBaseUrl && it.upAppId == null }
                .map { it.topic }
                .distinct()
                .sorted()
        }

        /** Registers in the background too, so server-side flips reach apps that aren't opened, and counts get sent. */
        fun refreshWork(): PeriodicWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            return PeriodicWorkRequest.Builder(DeviceRegistrationWorker::class.java, BACKGROUND_REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .setInputData(workDataOf(DeviceRegistrationWorker.KEY_REFRESH to true))
                .build()
        }

        /** Adds one message to the current hour, and drops hours that fell out of the last 24. */
        fun countReceived(hours: List<ReceivedHour>, via: ReceivedVia, now: Long): List<ReceivedHour> {
            val currentHour = now / HOUR_MILLIS
            val kept = hours.filter { it.hour > currentHour - RECEIVED_WINDOW_HOURS && it.hour != currentHour }
            val current = hours.firstOrNull { it.hour == currentHour } ?: ReceivedHour(hour = currentHour)
            val updated = when (via) {
                ReceivedVia.TOPIC -> current.copy(topic = current.topic + 1)
                ReceivedVia.DEVICE -> current.copy(device = current.device + 1)
            }
            return kept + updated
        }

        /** Sums the hours within the last 24, for the registration. */
        fun sumReceived(hours: List<ReceivedHour>, now: Long): Received {
            val recent = hours.filter { it.hour > now / HOUR_MILLIS - RECEIVED_WINDOW_HOURS }
            return Received(
                topic = recent.sumOf { it.topic },
                device = recent.sumOf { it.device }
            )
        }

        fun retryWork(delayMillis: Long, attempt: Int): OneTimeWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            return OneTimeWorkRequest.Builder(DeviceRegistrationWorker::class.java)
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .setInputData(workDataOf(DeviceRegistrationWorker.KEY_ATTEMPT to attempt))
                .build()
        }

        /** Shown in the settings for troubleshooting. Only a prefix: the full id lets anyone take over the device's row. */
        fun supportId(id: String?): String? {
            return id?.take(SUPPORT_ID_LENGTH)
        }

        fun isValidFid(fid: String): Boolean {
            return fidRegex.matches(fid)
        }

        /**
         * The id is left out: the first response assigns it, which must not count as a change. So are the received
         * counts, which ride along on registrations that happen anyway.
         */
        fun fingerprint(request: RegisterRequest, authorization: String?): String {
            val input = request.copy(id = null, received = null).toJson() + "\n" + (authorization ?: "")
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        /**
         * True if, on FCM topic delivery, all topics were not subscribed again for FCM_RESUBSCRIBE_INTERVAL_MILLIS (or
         * ever, or the new-FID round failed). Not before the first FID: its callback subscribes them anyway.
         */
        fun isFcmResubscribeDue(state: DeviceState, now: Long): Boolean {
            if (state.fid == null) {
                return false
            }
            val resubscribedAt = state.fcmResubscribedAt ?: return state.usesFcmTopics
            return state.usesFcmTopics && now - resubscribedAt >= FCM_RESUBSCRIBE_INTERVAL_MILLIS
        }

        /** True if the last registration sent exactly this (same fingerprint) less than REFRESH_INTERVAL_MILLIS ago. */
        fun isFresh(state: DeviceState, fingerprint: String, now: Long): Boolean {
            val lastRegisteredAt = state.lastRegisteredAt ?: return false
            return state.fingerprint == fingerprint && now - lastRegisteredAt < REFRESH_INTERVAL_MILLIS
        }

        /**
         * The switching rules. `reported` is the delivery the request carried, `preferred`
         * the user's setting (null: follow the server) that overrides the server's value.
         */
        fun decide(
            outcome: RegisterOutcome,
            state: DeviceState,
            reported: Delivery,
            preferred: Delivery?,
            fingerprint: String,
            now: Long
        ): Decision {
            // Errors never switch: only a valid answer with requested_delivery "topic" takes a device back to FCM topics.
            // No device registry (old server, or device delivery switched off): ask again after the refresh interval
            // or when the state changes.
            if (outcome is RegisterOutcome.NotFound) {
                return Decision(state.copy(lastRegisteredAt = now, fingerprint = fingerprint), SwitchActions())
            }

            // Failed: retry, unless the same request would fail the same way again; then the next open or change
            // registers again
            if (outcome is RegisterOutcome.Failed) {
                if (isPermanent(outcome.error)) {
                    return Decision(state, SwitchActions())
                }
                return Decision(state, SwitchActions(retry = true, retryAfterMillis = outcome.error.retryAfterMillis))
            }
            if (outcome !is RegisterOutcome.Registered) {
                return Decision(state, SwitchActions(retry = true)) // Deleted: not an answer to a registration
            }

            // Registered: remember the id and what was sent, then follow the wanted delivery
            val response = outcome.response
            val next = state.copy(id = response.id?.ifEmpty { null } ?: state.id, lastRegisteredAt = now, fingerprint = fingerprint)
            val wanted = preferred ?: response.requestedDelivery

            // On device: back to FCM topics if wanted (subscribe first), else finish a failed unsubscribe
            if (state.delivery == Delivery.DEVICE) {
                if (wanted == Delivery.TOPIC) {
                    return Decision(next, SwitchActions(subscribeFcmTopics = true))
                }
                return Decision(next, SwitchActions(unsubscribeFcmTopics = state.needsFcmUnsubscribe))
            }

            // On FCM topics, switching to device: first report "device" while still on FCM topics. Only once the
            // server accepted that does the app leave them (and polls once, for messages between the two paths).
            if (wanted == Delivery.DEVICE && reported == Delivery.DEVICE) {
                return Decision(next.copy(delivery = Delivery.DEVICE, needsFcmUnsubscribe = true), SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true))
            } else if (wanted == Delivery.DEVICE) {
                return Decision(next, SwitchActions(deliveryToReport = Delivery.DEVICE))
            } else if (reported == Delivery.DEVICE) {
                // The server changed its mind between the two steps; the app never left the FCM topics
                return Decision(next, SwitchActions(deliveryToReport = Delivery.TOPIC))
            }
            return Decision(next, SwitchActions())
        }

        /**
         * A 4xx from ntfy (it has an ntfy error code) that the same request gets again, so retrying it as is can't help.
         * Without a code it came from something in between (proxy, load balancer), so it is retried and never switches.
         */
        fun isPermanent(error: RegisterError): Boolean {
            val status = error.status ?: return false
            return error.code != null && status in 400..499 && status !in retryableClientStatuses
        }

        /**
         * After subscribing all FCM topics on the way back to topic. Only if every subscribe worked is the app on topic
         * and reports it; else it stays on device delivery and retries with backoff.
         */
        fun afterFcmSubscribe(succeeded: Boolean, state: DeviceState): Decision {
            val next = state.copy(fingerprint = null)
            if (!succeeded) {
                return Decision(next, SwitchActions(retry = true))
            }
            return Decision(next.copy(delivery = Delivery.TOPIC, needsFcmUnsubscribe = false), SwitchActions(deliveryToReport = Delivery.TOPIC))
        }

        /**
         * After DELETE /v1/devices/<id> (no subscriptions left). 404 means the server forgot us already.
         * The delivery stays: the next subscription registers again and the server's answer decides.
         */
        fun decideAfterDelete(outcome: RegisterOutcome, state: DeviceState, fingerprint: String, now: Long): Decision {
            if (outcome is RegisterOutcome.Deleted || outcome is RegisterOutcome.NotFound) {
                return Decision(state.copy(id = null, lastRegisteredAt = now, fingerprint = fingerprint), SwitchActions())
            }
            val retryAfterMillis = (outcome as? RegisterOutcome.Failed)?.error?.retryAfterMillis
            return Decision(state, SwitchActions(retry = true, retryAfterMillis = retryAfterMillis))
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
            return maxOf(backoff, (retryAfterMillis * (1 + random * RETRY_AFTER_JITTER)).toLong())
        }

        private fun describe(outcome: RegisterOutcome): String {
            return when (outcome) {
                is RegisterOutcome.Registered -> "registered (requested_delivery ${outcome.response.requestedDelivery.value}, ${outcome.response.rejected.size} rejected)"
                is RegisterOutcome.Deleted -> "deleted"
                is RegisterOutcome.NotFound -> "not found"
                is RegisterOutcome.Failed -> "failed (${outcome.error.reason}, code ${outcome.error.code ?: "-"})"
            }
        }
    }
}
