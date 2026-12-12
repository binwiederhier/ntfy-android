package io.heckel.ntfy.firebase

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import kotlin.random.Random

// Device registration for token-based Firebase delivery: the request and response of
// POST /v1/devices, and the pure helpers around it (see TokenRegistrar).

const val DEVICE_PLATFORM_ANDROID = "android"
const val DEFAULT_REFRESH_INTERVAL_SECONDS = 86400L
const val RETRY_BASE_DELAY_MILLIS = 30_000L
const val RETRY_MAX_DELAY_MILLIS = 30 * 60_000L

private val gson = Gson()

// Error codes in the server's JSON error response that are worth a retry; everything else
// (except 5xx and network errors) means the same request will fail again
private val RETRYABLE_ERROR_CODES = setOf(
    42912, // Too many new devices for this visitor, e.g. carrier NAT on release day
    42913  // Too many state changes for this token
)

data class DeviceRequest(
    @SerializedName("id") val id: String?, // Omitted (null) on first registration
    @SerializedName("fcm_token") val fcmToken: String,
    @SerializedName("platform") val platform: String,
    @SerializedName("version") val version: String,
    @SerializedName("muted_until") val mutedUntil: Long, // 0 = off, 1 = forever, else unix time
    @SerializedName("topics") val topics: List<DeviceTopic>
) {
    fun toJson(): String {
        return gson.toJson(this) // Gson skips null fields, so "id" is left out when null
    }
}

data class DeviceTopic(
    @SerializedName("topic") val topic: String,
    @SerializedName("muted_until") val mutedUntil: Long,
    @SerializedName("min_priority") val minPriority: Int
)

sealed class RegisterResult {
    data class Registered(
        val id: String,
        val fcmTopics: Boolean, // true = emergency hatch: stay on (or rejoin) FCM topics
        val rejectedTopics: List<String>,
        val refreshIntervalSeconds: Long
    ) : RegisterResult()

    object NotSupported : RegisterResult() // Old server without /v1/devices (404)

    data class Failed(val httpCode: Int?, val errorCode: Int?, val retryable: Boolean) : RegisterResult()
}

enum class DeleteResult {
    DELETED, FAILED_RETRYABLE, FAILED
}

/**
 * Builds the full device state from the subscriptions. Only subscriptions on the app's base URL (ntfy.sh)
 * are included; self-hosted subscriptions stay instant and are not registered. UnifiedPush subscriptions
 * are left out too, since they were never subscribed to FCM topics either.
 */
fun buildDeviceRequest(
    id: String?,
    fcmToken: String,
    version: String,
    appBaseUrl: String,
    globalMutedUntil: Long,
    globalMinPriority: Int,
    subscriptions: List<Subscription>
): DeviceRequest {
    val topics = subscriptions
        .filter { it.baseUrl == appBaseUrl && it.upAppId == null }
        .map { s ->
            val minPriority = if (s.minPriority > Repository.MIN_PRIORITY_USE_GLOBAL) s.minPriority else globalMinPriority
            DeviceTopic(
                topic = s.topic,
                mutedUntil = s.mutedUntil,
                minPriority = minPriority.coerceAtLeast(Repository.MIN_PRIORITY_ANY)
            )
        }
        .distinctBy { it.topic }
        .sortedBy { it.topic } // Stable order, so the state hash only changes if the state does
    return DeviceRequest(
        id = id,
        fcmToken = fcmToken,
        platform = DEVICE_PLATFORM_ANDROID,
        version = version,
        mutedUntil = globalMutedUntil,
        topics = topics
    )
}

fun parseRegisterResult(httpCode: Int, body: String): RegisterResult {
    if (httpCode == 404) {
        return RegisterResult.NotSupported
    }
    if (httpCode in 200..299) {
        val response = try {
            gson.fromJson(body, RegisterResponse::class.java)
        } catch (_: Exception) {
            null
        }
        val id = response?.id
        if (id.isNullOrEmpty()) {
            return RegisterResult.Failed(httpCode, null, retryable = true)
        }
        val refreshInterval = response.refreshInterval?.takeIf { it > 0 } ?: DEFAULT_REFRESH_INTERVAL_SECONDS
        return RegisterResult.Registered(
            id = id,
            fcmTopics = response.fcmTopics ?: false,
            rejectedTopics = response.rejected.orEmpty().mapNotNull { it.topic },
            refreshIntervalSeconds = refreshInterval
        )
    }
    val errorCode = try {
        gson.fromJson(body, ErrorResponse::class.java)?.code
    } catch (_: Exception) {
        null
    }
    val retryable = httpCode >= 500 || errorCode in RETRYABLE_ERROR_CODES || (httpCode == 429 && errorCode == null)
    return RegisterResult.Failed(httpCode, errorCode, retryable)
}

/**
 * Exponential backoff with jitter: a random delay in [max/2, max], where max doubles with each
 * attempt, starting at RETRY_BASE_DELAY_MILLIS and capped at RETRY_MAX_DELAY_MILLIS. The jitter spreads
 * retries out after a server outage or a 429, instead of all apps coming back at once.
 */
fun retryDelayMillis(attempt: Int, random: Random = Random.Default): Long {
    val max = minOf(RETRY_BASE_DELAY_MILLIS shl attempt.coerceIn(0, 20), RETRY_MAX_DELAY_MILLIS)
    return max / 2 + random.nextLong(max / 2 + 1)
}

private data class RegisterResponse(
    @SerializedName("success") val success: Boolean?,
    @SerializedName("id") val id: String?,
    @SerializedName("fcm_topics") val fcmTopics: Boolean?,
    @SerializedName("rejected") val rejected: List<RejectedTopic>?,
    @SerializedName("refresh_interval") val refreshInterval: Long?
)

private data class RejectedTopic(
    @SerializedName("topic") val topic: String?,
    @SerializedName("code") val code: Int?
)

private data class ErrorResponse(
    @SerializedName("code") val code: Int?
)
