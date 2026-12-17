package io.heckel.ntfy.firebase

import java.security.MessageDigest
import kotlin.math.pow

class DeviceRegistrar {
    companion object {
        const val MAX_TOPICS = 100 // Server limit per device (40070 above it)
        const val REFRESH_INTERVAL_MILLIS = 3 * 3600 * 1000L
        const val RETRY_BASE_DELAY_MILLIS = 30_000L
        const val RETRY_MAX_DELAY_MILLIS = 3600 * 1000L

        private const val PLATFORM = "android"
        private const val MAX_RETRY_EXPONENT = 20
        private const val REFRESH_JITTER = 0.1

        // Registration failures that send a device on device delivery back to FCM topics: row gone (404), credentials
        // no longer valid (401), too many new devices (42912), registry full (50702)
        private val fallbackToTopicStatuses = setOf(401, 404)
        private val fallbackToTopicCodes = setOf(42912, 50702)

        private val fidRegex = Regex("^[A-Za-z0-9_-]{1,512}$")

        /** Full state, every time: the server replaces what it has. Sorted, so the fingerprint only changes with the state. */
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
         * The switching rules (plan: "Switching"). `reported` is the delivery the request carried, `alwaysDevice`
         * the experimental setting that overrides the server's value.
         */
        fun decide(
            outcome: DeviceRegistrationOutcome,
            state: DeviceState,
            reported: DeviceDelivery,
            alwaysDevice: Boolean,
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
                    val wanted = if (alwaysDevice) DeviceDelivery.DEVICE else response.requestedDelivery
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
                    val fallsBack = error.status in fallbackToTopicStatuses || error.code in fallbackToTopicCodes
                    actions = if (state.delivery == DeviceDelivery.DEVICE && fallsBack) {
                        SwitchActions(subscribeFcmTopics = true)
                    } else {
                        SwitchActions(retry = true, retryAfterMillis = error.retryAfterMillis)
                    }
                }
                is DeviceRegistrationOutcome.Deleted -> {
                    actions = SwitchActions(retry = true)
                }
            }
            return Pair(next, actions)
        }

        /**
         * After subscribing all FCM topics on the way back to topic. Only if every subscribe worked is the app on topic
         * and reports it; else it stays on device delivery and the next registration (open, change, refresh) tries again.
         */
        fun afterFcmSubscribe(succeeded: Boolean, state: DeviceState): Pair<DeviceState, Boolean> {
            val next = state.copy(fingerprint = null)
            if (!succeeded) {
                return Pair(next, false)
            }
            return Pair(next.copy(delivery = DeviceDelivery.TOPIC, needsFcmUnsubscribe = false), true)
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
    }
}
