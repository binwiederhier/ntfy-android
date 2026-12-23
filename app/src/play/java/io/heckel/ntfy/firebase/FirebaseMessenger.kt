package io.heckel.ntfy.firebase

import com.google.android.gms.tasks.Task
import com.google.firebase.messaging.FirebaseMessaging
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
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

    fun unsubscribe(topic: String) {
        val firebase = maybeInstance() ?: return
        firebase.unsubscribeFromTopic(topic)
            .addOnCompleteListener {
                Log.d(TAG, "Unsubscribing from topic $topic complete: result=${it.result}, exception=${it.exception}, successful=${it.isSuccessful}")
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Unsubscribing from topic $topic failed: ${e.message}", e)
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
    fun register(onFailure: () -> Unit) {
        val firebase = maybeInstance()
        if (firebase == null) {
            onFailure()
            return
        }
        firebase.register()
            .addOnFailureListener { e ->
                Log.w(TAG, "Firebase registration failed: ${e.message}", e)
                onFailure()
            }
    }

    // Waits for a Play services task without pulling in kotlinx-coroutines-play-services
    private suspend fun await(task: Task<Void>, what: String): Boolean {
        val succeeded = suspendCancellableCoroutine { continuation ->
            task.addOnCompleteListener { completed ->
                if (!completed.isSuccessful) {
                    Log.e(TAG, "$what failed: ${completed.exception?.message}", completed.exception)
                }
                continuation.resume(completed.isSuccessful)
            }
        }
        if (succeeded) {
            Log.d(TAG, "$what complete")
        }
        return succeeded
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
    }
}
