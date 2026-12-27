package io.heckel.ntfy.firebase

import android.content.Context
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.User
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** POST /v1/devices and DELETE /v1/devices/<id> on the app server, with the user's credentials if logged in. */
class DeviceApi(
    private val context: Context,
    private val repository: Repository,
    private val appBaseUrl: String
) {
    /**
     * Registers the device's full state. ntfy's own 404 means a server without device delivery (old, or Firebase off); an unknown id
     * gets a new row; any other non-2xx carries its status, ntfy error code (if the body has one) and Retry-After.
     */
    suspend fun register(request: DeviceRegistrationRequest, user: User?): DeviceRegistrationOutcome {
        Log.d(TAG, "Registering device (delivery ${request.delivery.value}) with ${request.topics.size} topic(s), user ${user?.username ?: "anonymous"}")
        val httpRequest = HttpUtil.requestBuilder(devicesUrl(), user, repository.getCustomHeaders(appBaseUrl))
            .post(request.toJson().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(httpRequest) { body ->
            DeviceRegistrationResponse.fromJson(body)?.let { DeviceRegistrationOutcome.Registered(it) }
                ?: DeviceRegistrationOutcome.Failed(DeviceRegistrationError(status = null, code = null, retryAfterMillis = null, reason = "cannot decode registration response"))
        }
    }

    /** Deletes the device's registration, when no subscriptions are left. */
    suspend fun delete(id: String, user: User?): DeviceRegistrationOutcome {
        Log.d(TAG, "Deleting device registration")
        val httpRequest = HttpUtil.requestBuilder("${devicesUrl()}/$id", user, repository.getCustomHeaders(appBaseUrl))
            .delete()
            .build()
        return execute(httpRequest) { DeviceRegistrationOutcome.Deleted }
    }

    // On the IO pool, so a slow server doesn't block the registrar's single thread (FCM topic calls, received counts)
    private suspend fun execute(httpRequest: Request, onSuccess: (String) -> DeviceRegistrationOutcome): DeviceRegistrationOutcome = withContext(Dispatchers.IO) {
        try {
            HttpUtil.defaultClient(context, appBaseUrl).newCall(httpRequest).execute().use { response ->
                val body = response.body.string()
                if (response.isSuccessful) {
                    return@use onSuccess(body)
                }
                val error = DeviceRegistrationError.fromHttp(response.code, body, response.header("Retry-After"), System.currentTimeMillis())
                if (error.meansNoDeviceRegistry) DeviceRegistrationOutcome.NotFound else DeviceRegistrationOutcome.Failed(error)
            }
        } catch (e: Exception) {
            DeviceRegistrationOutcome.Failed(DeviceRegistrationError(status = null, code = null, retryAfterMillis = null, reason = e.message ?: e.javaClass.simpleName))
        }
    }

    private fun devicesUrl(): String {
        return "$appBaseUrl/v1/devices"
    }

    companion object {
        private const val TAG = "NtfyDeviceApi"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
