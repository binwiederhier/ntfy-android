package io.heckel.ntfy.firebase

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

// Request, response and state types of the device registration (POST /v1/devices), see DeviceRegistrar

private val gson = Gson()

/** What the app does (request) or what the server wants (response): FCM topics, or sends to this device's FID. */
enum class DeviceDelivery(val value: String) {
    @SerializedName("topic") TOPIC("topic"),
    @SerializedName("device") DEVICE("device");

    companion object {
        // Missing or unknown counts as topic, so a server that doesn't know device delivery never takes us off FCM topics
        fun parse(value: String?): DeviceDelivery {
            return entries.firstOrNull { it.value == value } ?: TOPIC
        }
    }
}

/** Full device state for POST /v1/devices. A null id is omitted (first registration). */
data class DeviceRegistrationRequest(
    @SerializedName("id") val id: String?,
    @SerializedName("fid") val fid: String, // Firebase installation ID, which FCM sends to
    @SerializedName("platform") val platform: String,
    @SerializedName("version") val version: String,
    @SerializedName("delivery") val delivery: DeviceDelivery, // The server sends to the FID only once this says "device"
    @SerializedName("topics") val topics: List<DeviceTopic>,
    @SerializedName("received") val received: DeviceReceived? = null // Not part of the fingerprint
) {
    fun toJson(): String {
        return gson.toJson(this) // Gson skips null fields, so "id" is left out when null
    }
}

/** FCM messages received over the last 24 hours, by FCM path (ReceivedVia). */
data class DeviceReceived(
    @SerializedName("topic") val topic: Int,
    @SerializedName("device") val device: Int
)

/** The FCM path a message arrived on, counted for the registration (see DeviceRegistrar.messageReceived). */
enum class ReceivedVia {
    TOPIC, // FCM topic message
    DEVICE // FCM message to this device's FID
}

/** Received counts of one hour (hours since the epoch), kept for the last 24 hours in the DeviceState. */
data class ReceivedHour(
    @SerializedName("hour") val hour: Long,
    @SerializedName("topic") val topic: Int = 0,
    @SerializedName("device") val device: Int = 0
)

data class DeviceTopic(
    @SerializedName("topic") val topic: String
)

data class DeviceRejectedTopic(
    val topic: String,
    val code: Int
)

data class DeviceRegistrationResponse(
    val id: String?,
    val requestedDelivery: DeviceDelivery, // What the server wants this device to do
    val rejected: List<DeviceRejectedTopic>
) {
    companion object {
        /** Null unless it is a valid ntfy answer, so a proxy or captive portal answering 200 can't switch the delivery. */
        fun fromJson(body: String): DeviceRegistrationResponse? {
            val json = try {
                gson.fromJson(body, ResponseJson::class.java)
            } catch (_: Exception) {
                null
            } ?: return null
            val requestedDelivery = DeviceDelivery.entries.firstOrNull { it.value == json.requestedDelivery }
            if (json.success != true || requestedDelivery == null) {
                return null
            }
            return DeviceRegistrationResponse(
                id = json.id,
                requestedDelivery = requestedDelivery,
                rejected = json.rejected.orEmpty().mapNotNull { r ->
                    if (r.topic != null && r.code != null) DeviceRejectedTopic(r.topic, r.code) else null
                }
            )
        }
    }

    // Gson ignores Kotlin defaults and nullability, so the wire format is decoded into nullable fields first
    private data class ResponseJson(
        @SerializedName("success") val success: Boolean?,
        @SerializedName("id") val id: String?,
        @SerializedName("requested_delivery") val requestedDelivery: String?,
        @SerializedName("rejected") val rejected: List<RejectedJson>?
    )

    private data class RejectedJson(
        @SerializedName("topic") val topic: String?,
        @SerializedName("code") val code: Int?
    )
}

/** A failed registration: network error (no status), or a non-2xx with the ntfy error code from the body. */
data class DeviceRegistrationError(
    val status: Int?,
    val code: Int?,
    val retryAfterMillis: Long?, // From the Retry-After header (429)
    val reason: String
) {
    // Only ntfy's own 404 (an old server, or Firebase off); any other 404 comes from something in between
    val meansNoDeviceRegistry: Boolean
        get() = status == 404 && code == NOT_FOUND_CODE

    companion object {
        private const val NOT_FOUND_CODE = 40401

        fun fromHttp(status: Int, body: String, retryAfter: String?, now: Long): DeviceRegistrationError {
            val code = try {
                gson.fromJson(body, ErrorJson::class.java)?.code
            } catch (_: Exception) {
                null
            }
            return DeviceRegistrationError(
                status = status,
                code = code,
                retryAfterMillis = parseRetryAfter(retryAfter, now),
                reason = "HTTP $status"
            )
        }

        /** Retry-After is either delay-seconds or an HTTP date (RFC 9110). */
        fun parseRetryAfter(value: String?, now: Long): Long? {
            val trimmed = value?.trim()
            if (trimmed.isNullOrEmpty()) {
                return null
            }
            trimmed.toLongOrNull()?.let { seconds ->
                return if (seconds >= 0) seconds * 1000 else null
            }
            return try {
                val date = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                maxOf(0L, date.toInstant().toEpochMilli() - now)
            } catch (_: Exception) {
                null
            }
        }
    }

    private data class ErrorJson(
        @SerializedName("code") val code: Int?
    )
}

sealed class DeviceRegistrationOutcome {
    data class Registered(val response: DeviceRegistrationResponse) : DeviceRegistrationOutcome()
    object Deleted : DeviceRegistrationOutcome()
    object NotFound : DeviceRegistrationOutcome() // Old server without /v1/devices, or the device row is gone
    data class Failed(val error: DeviceRegistrationError) : DeviceRegistrationOutcome()
}

/** What the registrar remembers between runs (DeviceStateStore). */
data class DeviceState(
    @SerializedName("id") val id: String? = null, // Server-generated device id; a secret, sent with every registration once known
    @SerializedName("delivery") val delivery: DeviceDelivery = DeviceDelivery.TOPIC, // What the app does now, and reports as "delivery"
    @SerializedName("needs_fcm_unsubscribe") val needsFcmUnsubscribe: Boolean = false, // On device delivery, leaving all FCM topics has not fully worked yet
    @SerializedName("last_registered_at") val lastRegisteredAt: Long? = null, // Millis
    @SerializedName("fingerprint") val fingerprint: String? = null, // Hash of the last registered state (topics, FID, delivery, version, credentials)
    @SerializedName("fid") val fid: String? = null, // Last FID from FCM, so a retry in a new process (no onRegistered yet) can register
    @SerializedName("received") val received: List<ReceivedHour> = emptyList(), // Rolling 24 hours of received counts, sent with each registration
    @SerializedName("fcm_resubscribed_at") val fcmResubscribedAt: Long? = null // Millis; last time all FCM topics were subscribed again
) {
    val usesFcmTopics: Boolean
        get() = delivery == DeviceDelivery.TOPIC
}

/** The state to save after a registration, and what to do about it (DeviceRegistrar.decide). */
data class Decision(
    val state: DeviceState,
    val actions: SwitchActions
)

/** Side effects of a registration result. The app is on at least one path (FCM topics or device) at all times. */
data class SwitchActions(
    val deliveryToReport: DeviceDelivery? = null, // Register again right away, reporting this delivery (first step of a switch to device)
    val subscribeFcmTopics: Boolean = false, // Back to topic: subscribe all FCM topics, then report "topic" only if all worked
    val unsubscribeFcmTopics: Boolean = false,
    val pollAllLater: Boolean = false, // Covers messages that fell between the two paths (replica lag)
    val retry: Boolean = false,
    val retryAfterMillis: Long? = null
)
