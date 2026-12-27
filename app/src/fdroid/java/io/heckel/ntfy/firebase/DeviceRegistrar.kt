package io.heckel.ntfy.firebase

import android.content.Context
import io.heckel.ntfy.db.Subscription

/**
 * Dummy to keep F-Droid flavor happy: without Firebase there is no FID to register and no FCM topic to join,
 * so every call is a no-op. The real one is in the play flavor.
 */
@Suppress("UNUSED_PARAMETER")
class DeviceRegistrar private constructor() {
    fun stateChanged() {
        // No Firebase, nothing to register
    }

    fun settingsChanged() {
        // No Firebase, nothing to register
    }

    fun appBecameActive() {
        // No Firebase, nothing to register
    }

    fun scheduleRefresh() {
        // No Firebase, nothing to register
    }

    fun messagesReceived(subscription: Subscription, via: ReceivedVia, count: Int = 1) {
        // No Firebase, nothing to count for
    }

    suspend fun supportId(): String? {
        return null // Never registered
    }

    fun maybeSubscribeFcmTopic(subscription: Subscription) {
        // No Firebase, no FCM topics
    }

    fun maybeUnsubscribeFcmTopic(subscription: Subscription) {
        // No Firebase, no FCM topics
    }

    companion object {
        private val instance = DeviceRegistrar()

        fun getInstance(context: Context): DeviceRegistrar {
            return instance
        }
    }
}
