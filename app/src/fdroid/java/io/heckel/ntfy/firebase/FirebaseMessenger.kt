package io.heckel.ntfy.firebase

// Dummy to keep F-Droid flavor happy: no token, so the TokenRegistrar never registers
@Suppress("UNUSED_PARAMETER")
class FirebaseMessenger : PushMessenger {
    override suspend fun token(): String? {
        return null
    }

    override suspend fun subscribe(topic: String): Boolean {
        return false // No FCM topics without Firebase
    }

    override suspend fun unsubscribe(topic: String): Boolean {
        return false // No FCM topics without Firebase
    }
}
