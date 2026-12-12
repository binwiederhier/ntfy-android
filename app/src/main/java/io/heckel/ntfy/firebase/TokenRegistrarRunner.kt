package io.heckel.ntfy.firebase

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.work.PollWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Runs the TokenRegistrar in the app: debounces triggers, retries with jitter, and wires it to
 * Room, the shared preferences, OkHttp and WorkManager. Use getInstance().
 */
class TokenRegistrarRunner private constructor(private val registrar: TokenRegistrar) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var pendingForce = false
    private val lock = Any() // Protects job and pendingForce

    /** Registers soon (debounced), e.g. after a state change, a new token or a register_request. */
    fun trigger(force: Boolean = false) {
        schedule(DEBOUNCE_DELAY_MILLIS, force, attempt = 0)
    }

    /** Registers now if the state changed or the refresh interval passed (daily refresh from PollWorker). */
    suspend fun refresh() {
        val outcome = withContext(NonCancellable) { registrar.sync() }
        if (outcome == SyncOutcome.RETRY) {
            schedule(retryDelayMillis(0), force = false, attempt = 1)
        }
    }

    /** App start: join ~control while on FCM topics, and register if needed. */
    fun appStarted() {
        scope.launch {
            registrar.ensureControlTopic()
            trigger()
        }
    }

    fun subscribed(baseUrl: String, topic: String) {
        scope.launch { registrar.subscribeTopic(baseUrl, topic) }
    }

    fun unsubscribed(baseUrl: String, topic: String) {
        scope.launch { registrar.unsubscribeTopic(baseUrl, topic) }
    }

    fun keepaliveReceived(topic: String?) {
        scope.launch { registrar.keepaliveReceived(topic) }
    }

    fun isRejected(baseUrl: String, topic: String): Boolean {
        return registrar.isRejected(baseUrl, topic)
    }

    private fun schedule(delayMillis: Long, force: Boolean, attempt: Int) {
        synchronized(lock) {
            pendingForce = pendingForce || force
            job?.cancel() // Only ever cancels a pending delay, the sync itself is not cancellable
            job = scope.launch {
                delay(delayMillis)
                val forceNow = synchronized(lock) {
                    val f = pendingForce
                    pendingForce = false
                    f
                }
                val outcome = withContext(NonCancellable) { registrar.sync(forceNow) }
                if (outcome == SyncOutcome.RETRY && attempt < MAX_RETRIES) {
                    val retryDelay = retryDelayMillis(attempt)
                    Log.d(TAG, "Retrying device registration in ${retryDelay / 1000}s (attempt ${attempt + 1})")
                    schedule(retryDelay, forceNow, attempt + 1)
                }
            }
        }
    }

    companion object {
        private const val TAG = "NtfyTokenRegistrar"
        private const val DEBOUNCE_DELAY_MILLIS = 3_000L
        private const val MAX_RETRIES = 8 // After that, the next trigger or the hourly PollWorker tries again
        private const val WORK_NAME_POLL_AFTER_SWITCH = "NtfyPollWorkerAfterSwitch"

        // Shared preferences keys (MainPreferences); device id and token never go into backups
        private const val SHARED_PREFS_DEVICE_ID = "DeviceId"
        private const val SHARED_PREFS_DEVICE_LEFT_FCM_TOPICS = "DeviceLeftFcmTopics"
        private const val SHARED_PREFS_DEVICE_STATE_HASH = "DeviceStateHash"
        private const val SHARED_PREFS_DEVICE_REGISTERED_AT = "DeviceRegisteredAt"
        private const val SHARED_PREFS_DEVICE_REFRESH_INTERVAL = "DeviceRefreshInterval"
        private const val SHARED_PREFS_DEVICE_REJECTED_TOPICS = "DeviceRejectedTopics"

        private var instance: TokenRegistrarRunner? = null

        fun getInstance(context: Context): TokenRegistrarRunner {
            return synchronized(TokenRegistrarRunner::class) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(context: Context): TokenRegistrarRunner {
            val appBaseUrl = context.getString(R.string.app_base_url)
            val repository = Repository.getInstance(context)
            val sharedPrefs = context.getSharedPreferences(Repository.SHARED_PREFS_ID, Context.MODE_PRIVATE)
            val registrar = TokenRegistrar(
                appBaseUrl = appBaseUrl,
                version = BuildConfig.VERSION_NAME,
                source = RepositoryStateSource(repository),
                store = PrefsRegistrarStore(sharedPrefs),
                messenger = FirebaseMessenger(),
                api = HttpDeviceApi(context, appBaseUrl, repository),
                scheduler = WorkManagerPollScheduler(context),
                clock = { System.currentTimeMillis() }
            )
            return TokenRegistrarRunner(registrar)
        }
    }

    private class RepositoryStateSource(private val repository: Repository) : DeviceStateSource {
        override suspend fun subscriptions(): List<Subscription> {
            return repository.getSubscriptions()
        }

        override fun globalMutedUntil(): Long {
            return repository.getGlobalMutedUntil()
        }

        override fun globalMinPriority(): Int {
            return repository.getMinPriority()
        }

        override suspend fun user(baseUrl: String): User? {
            return repository.getUser(baseUrl)
        }
    }

    private class PrefsRegistrarStore(private val prefs: SharedPreferences) : RegistrarStore {
        override var deviceId: String?
            get() = prefs.getString(SHARED_PREFS_DEVICE_ID, null)
            set(value) = prefs.edit { putString(SHARED_PREFS_DEVICE_ID, value) }

        override var leftFcmTopics: Boolean
            get() = prefs.getBoolean(SHARED_PREFS_DEVICE_LEFT_FCM_TOPICS, false)
            set(value) = prefs.edit { putBoolean(SHARED_PREFS_DEVICE_LEFT_FCM_TOPICS, value) }

        override var lastStateHash: String?
            get() = prefs.getString(SHARED_PREFS_DEVICE_STATE_HASH, null)
            set(value) = prefs.edit { putString(SHARED_PREFS_DEVICE_STATE_HASH, value) }

        override var lastRegisteredAt: Long
            get() = prefs.getLong(SHARED_PREFS_DEVICE_REGISTERED_AT, 0L)
            set(value) = prefs.edit { putLong(SHARED_PREFS_DEVICE_REGISTERED_AT, value) }

        override var refreshIntervalSeconds: Long
            get() = prefs.getLong(SHARED_PREFS_DEVICE_REFRESH_INTERVAL, DEFAULT_REFRESH_INTERVAL_SECONDS)
            set(value) = prefs.edit { putLong(SHARED_PREFS_DEVICE_REFRESH_INTERVAL, value) }

        override var rejectedTopics: Set<String>
            get() = prefs.getStringSet(SHARED_PREFS_DEVICE_REJECTED_TOPICS, null)?.toSet() ?: emptySet()
            set(value) = prefs.edit { putStringSet(SHARED_PREFS_DEVICE_REJECTED_TOPICS, value) }
    }

    private class HttpDeviceApi(
        private val context: Context,
        private val appBaseUrl: String,
        private val repository: Repository
    ) : DeviceApi {
        override suspend fun register(request: DeviceRequest, user: User?): RegisterResult {
            val url = "$appBaseUrl/v1/devices"
            return try {
                val customHeaders = repository.getCustomHeaders(appBaseUrl)
                val httpRequest = HttpUtil.requestBuilder(url, user, customHeaders)
                    .post(request.toJson().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                HttpUtil.defaultClient(context, appBaseUrl).newCall(httpRequest).execute().use { response ->
                    parseRegisterResult(response.code, response.body.string())
                }
            } catch (e: Exception) {
                Log.w(TAG, "Device registration request failed: ${e.message}")
                RegisterResult.Failed(httpCode = null, errorCode = null, retryable = true)
            }
        }

        override suspend fun delete(id: String, user: User?): DeleteResult {
            val url = "$appBaseUrl/v1/devices/$id"
            return try {
                val customHeaders = repository.getCustomHeaders(appBaseUrl)
                val httpRequest = HttpUtil.requestBuilder(url, user, customHeaders)
                    .delete()
                    .build()
                HttpUtil.defaultClient(context, appBaseUrl).newCall(httpRequest).execute().use { response ->
                    when {
                        response.isSuccessful || response.code == 404 -> DeleteResult.DELETED // 404: already gone, or old server
                        response.code == 429 || response.code >= 500 -> DeleteResult.FAILED_RETRYABLE
                        else -> DeleteResult.FAILED
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Device delete request failed: ${e.message}")
                DeleteResult.FAILED_RETRYABLE
            }
        }

        companion object {
            private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        }
    }

    private class WorkManagerPollScheduler(private val context: Context) : PollScheduler {
        override fun schedulePollAll(delayMillis: Long) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val workRequest = OneTimeWorkRequest.Builder(PollWorker::class.java)
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()
            Log.d(TAG, "Scheduling poll of all subscriptions in ${delayMillis / 1000}s")
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_POLL_AFTER_SWITCH, ExistingWorkPolicy.REPLACE, workRequest)
        }
    }
}
