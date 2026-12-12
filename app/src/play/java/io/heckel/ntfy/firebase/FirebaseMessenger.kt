package io.heckel.ntfy.firebase

import com.google.android.gms.tasks.Task
import com.google.firebase.messaging.FirebaseMessaging
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class FirebaseMessenger : PushMessenger {
    override suspend fun token(): String? {
        val firebase = maybeInstance() ?: return null
        return try {
            await(firebase.token)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to get FCM registration token: ${e.message}", e)
            null
        }
    }

    override suspend fun subscribe(topic: String): Boolean {
        val firebase = maybeInstance() ?: return false
        return try {
            await(firebase.subscribeToTopic(topic))
            Log.d(TAG, "Subscribing to topic $topic complete")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Subscribing to topic $topic failed: ${e.message}", e)
            false
        }
    }

    override suspend fun unsubscribe(topic: String): Boolean {
        val firebase = maybeInstance() ?: return false
        return try {
            await(firebase.unsubscribeFromTopic(topic))
            Log.d(TAG, "Unsubscribing from topic $topic complete")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unsubscribing from topic $topic failed: ${e.message}", e)
            false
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

    // Waits for a Play services task without pulling in kotlinx-coroutines-play-services
    private suspend fun <T> await(task: Task<T>): T {
        return suspendCancellableCoroutine { continuation ->
            task.addOnCompleteListener { completed ->
                val exception = completed.exception
                if (completed.isSuccessful) {
                    continuation.resume(completed.result)
                } else {
                    continuation.resumeWith(Result.failure(exception ?: Exception("Task failed or was canceled")))
                }
            }
        }
    }

    companion object {
        private const val TAG = "NtfyFirebase"
    }
}
