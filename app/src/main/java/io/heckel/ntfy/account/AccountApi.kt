package io.heckel.ntfy.account

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.Log
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Client for the ntfy account API (/v1/account/...), the same endpoints the web app uses.
 * See server/server_account.go in the server repo, and https://docs.ntfy.sh/subscribe/web/#accounts
 * for what the account holds.
 *
 * All calls block, so call them from Dispatchers.IO. They throw [UnauthorizedException] if the server
 * rejects the credentials or the token, [ApiException] for any other answer that isn't a success, and
 * an IOException if the server cannot be reached.
 */
class AccountApi(private val transport: Transport) {
    private val gson = Gson()
    private val gsonWithNulls = GsonBuilder().serializeNulls().create()

    /**
     * How to reach a server: the HTTP client (certificates) and the custom headers configured for it.
     */
    interface Transport {
        suspend fun client(baseUrl: String): OkHttpClient
        suspend fun customHeaders(baseUrl: String): List<CustomHeader>
    }

    /**
     * Creates a token for this device with the user's password. It shows up (and can be revoked) under
     * Account > Access tokens in the web app, under the given label.
     */
    suspend fun createToken(baseUrl: String, username: String, password: String, label: String, expires: Long): Token {
        val request = requestBuilder(baseUrl, ACCOUNT_TOKEN_PATH, Credentials.basic(username, password, Charsets.UTF_8))
            .post(gson.toJson(TokenCreateRequest(label, expires)).toRequestBody())
            .build()
        return parseToken(execute(baseUrl, request))
    }

    suspend fun extendToken(baseUrl: String, token: String, expires: Long): Token {
        val request = requestBuilder(baseUrl, ACCOUNT_TOKEN_PATH, bearer(token))
            .patch(gson.toJson(TokenUpdateRequest(token, expires)).toRequestBody())
            .build()
        return parseToken(execute(baseUrl, request))
    }

    /**
     * Revokes the token it is called with.
     */
    suspend fun deleteToken(baseUrl: String, token: String) {
        val request = requestBuilder(baseUrl, ACCOUNT_TOKEN_PATH, bearer(token))
            .delete()
            .build()
        execute(baseUrl, request)
    }

    suspend fun account(baseUrl: String, token: String): Account {
        val request = requestBuilder(baseUrl, ACCOUNT_PATH, bearer(token))
            .get()
            .build()
        val account = gson.fromJson(execute(baseUrl, request), Account::class.java)
        if (account?.username.isNullOrEmpty()) {
            // E.g. a proxy answering with its own JSON. Read as an account, it would be one without topics.
            throw ApiException(200, null, "not an account response")
        }
        return account
    }

    suspend fun addSubscription(baseUrl: String, token: String, subscription: RemoteSubscription) {
        val request = requestBuilder(baseUrl, ACCOUNT_SUBSCRIPTION_PATH, bearer(token))
            .post(gson.toJson(subscription).toRequestBody())
            .build()
        execute(baseUrl, request, allowConflict = true) // 409 means it's already there
    }

    /**
     * Sets the display name of a subscription (null clears it); that is all the server lets us change.
     */
    suspend fun updateSubscription(baseUrl: String, token: String, subscription: RemoteSubscription) {
        val request = requestBuilder(baseUrl, ACCOUNT_SUBSCRIPTION_PATH, bearer(token))
            .patch(gsonWithNulls.toJson(subscription).toRequestBody())
            .build()
        execute(baseUrl, request)
    }

    suspend fun deleteSubscription(baseUrl: String, token: String, subscriptionBaseUrl: String, topic: String) {
        // DELETE has no body, so the server reads the subscription from headers
        val request = requestBuilder(baseUrl, ACCOUNT_SUBSCRIPTION_PATH, bearer(token))
            .addHeader("X-BaseURL", subscriptionBaseUrl)
            .addHeader("X-Topic", topic)
            .delete()
            .build()
        execute(baseUrl, request)
    }

    /**
     * Changes the global notification settings that are set in [prefs]; the server keeps the others.
     */
    suspend fun updateSettings(baseUrl: String, token: String, prefs: SyncedPrefs) {
        val body = SettingsRequest(NotificationPrefs(prefs.minPriority, prefs.deleteAfter))
        val request = requestBuilder(baseUrl, ACCOUNT_SETTINGS_PATH, bearer(token))
            .patch(gson.toJson(body).toRequestBody())
            .build()
        execute(baseUrl, request)
    }

    suspend fun changePassword(baseUrl: String, token: String, password: String, newPassword: String) {
        val request = requestBuilder(baseUrl, ACCOUNT_PASSWORD_PATH, bearer(token))
            .post(gson.toJson(PasswordChangeRequest(password, newPassword)).toRequestBody())
            .build()
        execute(baseUrl, request)
    }

    /**
     * Signs up. Only works if the server allows it, see [config].
     */
    suspend fun createAccount(baseUrl: String, username: String, password: String, acceptTerms: Boolean) {
        val request = requestBuilder(baseUrl, ACCOUNT_PATH, authorization = null)
            .post(gson.toJson(AccountCreateRequest(username, password, acceptTerms)).toRequestBody())
            .build()
        execute(baseUrl, request)
    }

    /**
     * What the server offers (signup, payments, ...), or null if it doesn't say (servers before /v1/config).
     */
    suspend fun config(baseUrl: String): ServerConfig? {
        val request = requestBuilder(baseUrl, CONFIG_PATH, authorization = null)
            .get()
            .build()
        return try {
            gson.fromJson(execute(baseUrl, request), ServerConfig::class.java)
        } catch (e: ApiException) {
            if (e.status == 404) null else throw e
        }
    }

    private suspend fun requestBuilder(baseUrl: String, path: String, authorization: String?): Request.Builder {
        // Custom headers may be needed to reach the server (e.g. behind a proxy), but we bring our own auth
        val customHeaders = transport.customHeaders(baseUrl)
            .filterNot { it.name.equals("Authorization", ignoreCase = true) }
        val builder = HttpUtil.requestBuilder("$baseUrl$path", user = null, customHeaders)
        if (authorization != null) {
            builder.addHeader("Authorization", authorization)
        }
        return builder
    }

    /**
     * Runs the request and returns the response body. Only ntfy's own "unauthorized" counts as rejected
     * credentials: a 401 or 403 from something in front of the server (proxy, captive portal, IP ban)
     * says nothing about the token, and must not log the phone out.
     */
    private suspend fun execute(baseUrl: String, request: Request, allowConflict: Boolean = false): String {
        Log.d(TAG, "${request.method} ${request.url}")
        transport.client(baseUrl).newCall(request).execute().use { response ->
            val body = response.body.string()
            if (response.isSuccessful || (allowConflict && response.code == 409)) {
                return body
            }
            val error = try {
                gson.fromJson(body, ErrorResponse::class.java)
            } catch (_: Exception) {
                null
            }
            Log.w(TAG, "${request.method} ${request.url} failed: HTTP ${response.code}, ntfy error ${error?.code} ${error?.error}")
            if (response.code == 401 && error?.code != null && error.code / 100 == 401) {
                throw UnauthorizedException(error.code, error.error)
            }
            throw ApiException(response.code, error?.code, error?.error ?: "HTTP ${response.code}")
        }
    }

    private fun parseToken(body: String): Token {
        val token = gson.fromJson(body, Token::class.java)
        if (token?.token.isNullOrEmpty()) {
            throw ApiException(200, null, "no token in response")
        }
        return token
    }

    private fun bearer(token: String): String {
        return "Bearer $token"
    }

    /**
     * The server answered, but not with a success. [code] and [error] are ntfy's own (see server/errors.go
     * in the server repo), if the answer came from ntfy.
     */
    open class ApiException(val status: Int, val code: Int?, val error: String?) : Exception(error)

    /**
     * ntfy rejected the username and password, or the token (revoked, expired, password changed, user deleted).
     */
    class UnauthorizedException(code: Int?, error: String?) : ApiException(401, code, error)

    data class Token(
        val token: String,
        val expires: Long // Unix seconds, 0 for never
    )

    data class RemoteSubscription(
        @SerializedName("base_url") val baseUrl: String,
        val topic: String,
        @SerializedName("display_name") val displayName: String?
    )

    data class NotificationPrefs(
        @SerializedName("min_priority") val minPriority: Int?,
        @SerializedName("delete_after") val deleteAfter: Long? // Seconds
    )

    data class Reservation(
        val topic: String,
        val everyone: String? // What everyone else may do: read-write, read-only, write-only or deny-all
    )

    data class Tier(
        val code: String?,
        val name: String?
    )

    data class Limits(
        val basis: String?, // "ip" or "tier"
        val messages: Long,
        val emails: Long,
        val calls: Long,
        val reservations: Long,
        @SerializedName("attachment_total_size") val attachmentTotalSize: Long,
        @SerializedName("attachment_file_size") val attachmentFileSize: Long
    )

    data class Stats(
        val messages: Long,
        @SerializedName("messages_remaining") val messagesRemaining: Long,
        val emails: Long,
        @SerializedName("emails_remaining") val emailsRemaining: Long,
        val calls: Long,
        @SerializedName("calls_remaining") val callsRemaining: Long,
        val reservations: Long,
        @SerializedName("reservations_remaining") val reservationsRemaining: Long,
        @SerializedName("attachment_total_size") val attachmentTotalSize: Long,
        @SerializedName("attachment_total_size_remaining") val attachmentTotalSizeRemaining: Long
    )

    /**
     * GET /v1/account, as far as the app uses it (apiAccountResponse in the server's server/types.go).
     */
    data class Account(
        val username: String?,
        val role: String? = null,
        @SerializedName("sync_topic") val syncTopic: String? = null,
        val notification: NotificationPrefs? = null,
        val subscriptions: List<RemoteSubscription>? = null,
        val reservations: List<Reservation>? = null,
        val tier: Tier? = null,
        val limits: Limits? = null,
        val stats: Stats? = null
    )

    /**
     * GET /v1/config, as far as the app uses it (apiConfigResponse in the server's server/types.go).
     */
    data class ServerConfig(
        @SerializedName("enable_login") val enableLogin: Boolean,
        @SerializedName("enable_signup") val enableSignup: Boolean,
        @SerializedName("enable_payments") val enablePayments: Boolean,
        @SerializedName("enable_reservations") val enableReservations: Boolean,
        @SerializedName("terms_url") val termsUrl: String?,
        @SerializedName("privacy_url") val privacyUrl: String?
    )

    private data class TokenCreateRequest(val label: String, val expires: Long)
    private data class TokenUpdateRequest(val token: String, val expires: Long)
    private data class SettingsRequest(val notification: NotificationPrefs)
    private data class PasswordChangeRequest(val password: String, @SerializedName("new_password") val newPassword: String)
    private data class AccountCreateRequest(val username: String, val password: String, @SerializedName("accept_terms") val acceptTerms: Boolean)
    private data class ErrorResponse(val code: Int?, val http: Int?, val error: String?)

    companion object {
        private const val TAG = "NtfyAccountApi"
        private const val CONFIG_PATH = "/v1/config"
        private const val ACCOUNT_PATH = "/v1/account"
        private const val ACCOUNT_TOKEN_PATH = "/v1/account/token"
        private const val ACCOUNT_PASSWORD_PATH = "/v1/account/password"
        private const val ACCOUNT_SETTINGS_PATH = "/v1/account/settings"
        private const val ACCOUNT_SUBSCRIPTION_PATH = "/v1/account/subscription"

        fun create(context: Context): AccountApi {
            val appContext = context.applicationContext
            val repository = Repository.getInstance(appContext)
            return AccountApi(object : Transport {
                override suspend fun client(baseUrl: String): OkHttpClient {
                    return HttpUtil.defaultClient(appContext, baseUrl)
                }

                override suspend fun customHeaders(baseUrl: String): List<CustomHeader> {
                    return repository.getCustomHeaders(baseUrl)
                }
            })
        }
    }
}
