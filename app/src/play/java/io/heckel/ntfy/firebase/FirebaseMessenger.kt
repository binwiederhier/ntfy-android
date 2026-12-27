package io.heckel.ntfy.firebase

import com.google.android.gms.tasks.Task
import com.google.firebase.messaging.FirebaseMessaging
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class FirebaseMessenger {
    fun subscribe(topic: String) {
        val firebase = maybeInstance() ?: return
        firebase
            .subscribeToTopic(topic)
            .addOnCompleteListener {
                Log.d(TAG, "Subscribing to topic $topic complete: result=${it.result}, exception=${it.exception}, successful=${it.isSuccessful}")
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Subscribing to topic $topic failed: ${e.message}", e)
            }
    }

    /** Subscribes to an FCM topic and waits for the result; true if it worked. */
    suspend fun subscribeAndWait(topic: String): Boolean {
        val firebase = maybeInstance() ?: return false
        return await(firebase.subscribeToTopic(topic), "Subscribing to topic $topic")
    }

    /** Unsubscribes from an FCM topic and waits for the result; true if it worked. */
    suspend fun unsubscribeAndWait(topic: String): Boolean {
        val firebase = maybeInstance() ?: return false
        return await(firebase.unsubscribeFromTopic(topic), "Unsubscribing from topic $topic")
    }

    /**
     * Asks FCM for this app's registration. With installation IDs enabled (manifest), FCM answers through
     * FirebaseService.onRegistered with the FID, also if it did not change.
     */
    fun register() {
        val firebase = maybeInstance() ?: return
        firebase.register()
            .addOnFailureListener { e ->
                Log.w(TAG, "Firebase registration failed: ${e.message}", e)
            }
    }

    private fun maybeInstance(): FirebaseMessaging? {
        return try {
            FirebaseMessaging.getInstance()
        } catch (e: Exception) {
            Log.e(TAG, "Firebase instance unavailable: ${e.message}", e)
            null
        }
    }

    companion object {
        private const val TAG = "NtfyFirebase"
        private const val CALL_TIMEOUT_MILLIS = 60_000L

        /**
         * Waits for a Play services task without pulling in kotlinx-coroutines-play-services. Offline, FCM keeps a topic
         * call queued (and retries it itself) and the task open, so give up after a while instead of holding the caller.
         */
        suspend fun await(task: Task<Void>, what: String, timeoutMillis: Long = CALL_TIMEOUT_MILLIS): Boolean {
            val succeeded = withTimeoutOrNull(timeoutMillis) {
                suspendCancellableCoroutine { continuation ->
                    task.addOnCompleteListener { completed ->
                        if (!completed.isSuccessful) {
                            Log.e(TAG, "$what failed: ${completed.exception?.message}", completed.exception)
                        }
                        continuation.resume(completed.isSuccessful)
                    }
                }
            }
            if (succeeded == null) {
                Log.w(TAG, "$what timed out after ${timeoutMillis}ms")
                return false
            }
            if (succeeded) {
                Log.d(TAG, "$what complete")
            }
            return succeeded
        }
    }
}
