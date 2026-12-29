package io.heckel.ntfy.account

import com.google.gson.Gson
import com.google.gson.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Credentials

/**
 * A small in-memory stand-in for the account API of an ntfy server (see server/server_account.go in the
 * server repo), enough to test logging in and syncing against real HTTP requests.
 */
class FakeAccountServer(private val now: () -> Long = { System.currentTimeMillis() / 1000 }) { // Unix seconds, for token expiry
    data class Subscription(val baseUrl: String, val topic: String, val displayName: String?)

    val server = MockWebServer()
    val passwords = mutableMapOf("sam" to "sam-pass")
    val tokens = mutableMapOf<String, Long>() // Token -> expires
    val tokenLabels = mutableMapOf<String, String>()
    val subscriptions = mutableListOf<Subscription>()
    val requests = mutableListOf<String>() // "METHOD /path"
    var minPriority: Int? = null
    var deleteAfter: Long? = null
    var syncTopic: String? = "st_abc"
    var signupEnabled = true
    var failWith: Int? = null // Answer everything with this status (e.g. 500), as a server in trouble would
    var failSubscriptionChanges = false // Only fail POST/PATCH/DELETE /v1/account/subscription
    private val gson = Gson()
    private var nextToken = 1

    val baseUrl: String
        get() = server.url("/").toString().trimEnd('/')

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return synchronized(this@FakeAccountServer) { handle(request) }
            }
        }
        server.start()
    }

    fun close() {
        server.close()
    }

    fun add(topic: String, displayName: String? = null, baseUrl: String = this.baseUrl) {
        subscriptions.add(Subscription(baseUrl, topic, displayName))
    }

    fun topics(): Map<String, String?> {
        return subscriptions.associate { it.topic to it.displayName }
    }

    fun requestCount(request: String): Int {
        return requests.count { it == request }
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        val method = request.method
        requests.add("$method $path")
        failWith?.let { return json(it, """{"code":${it}01,"http":$it,"error":"fake failure"}""") }
        val body = request.body?.utf8()?.takeIf { it.isNotEmpty() }?.let { gson.fromJson(it, JsonObject::class.java) }

        // Anonymous endpoints
        if (method == "GET" && path == "/v1/config") {
            return json(200, """{"enable_login":true,"enable_signup":$signupEnabled,"enable_payments":false,"enable_reservations":true}""")
        } else if (method == "POST" && path == "/v1/account" && request.headers["Authorization"] == null) {
            val username = body!!.get("username").asString
            if (!signupEnabled) return json(400, """{"code":40022,"http":400,"error":"invalid request: signup not enabled"}""")
            if (passwords.containsKey(username)) return json(409, """{"code":40901,"http":409,"error":"conflict: user already exists"}""")
            passwords[username] = body.get("password").asString
            return success()
        }

        // Everything else needs a user
        val authorization = request.headers["Authorization"] ?: ""
        val now = now()
        val bearer = authorization.removePrefix("Bearer ")
        val authorized = if (authorization.startsWith("Bearer ")) {
            tokens[bearer]?.let { expires -> expires == 0L || expires > now } ?: false
        } else {
            passwords.any { (username, password) -> authorization == Credentials.basic(username, password) }
        }
        if (!authorized) {
            return json(401, """{"code":40101,"http":401,"error":"unauthorized","link":"https://ntfy.sh/docs/publish/#authentication"}""")
        }
        return when ("$method $path") {
            "POST /v1/account/token" -> {
                val token = "tk_${nextToken++}"
                tokens[token] = body!!.get("expires").asLong
                tokenLabels[token] = body.get("label").asString
                json(200, """{"token":"$token","label":"${tokenLabels[token]}","expires":${tokens[token]}}""")
            }
            "PATCH /v1/account/token" -> {
                tokens[bearer] = body!!.get("expires").asLong
                json(200, """{"token":"$bearer","expires":${tokens[bearer]}}""")
            }
            "DELETE /v1/account/token" -> {
                tokens.remove(bearer)
                success()
            }
            "GET /v1/account" -> json(200, gson.toJson(mapOf(
                "username" to "sam",
                "role" to "user",
                "sync_topic" to syncTopic,
                "notification" to mapOf("min_priority" to minPriority, "delete_after" to deleteAfter).filterValues { it != null }.takeIf { it.isNotEmpty() },
                "subscriptions" to subscriptions.map { mapOf("base_url" to it.baseUrl, "topic" to it.topic, "display_name" to it.displayName).filterValues { v -> v != null } }.takeIf { it.isNotEmpty() },
                "limits" to mapOf("basis" to "ip", "messages" to 250),
                "stats" to mapOf("messages" to 3, "messages_remaining" to 247)
            ).filterValues { it != null }))
            "PATCH /v1/account/settings" -> {
                val notification = body!!.getAsJsonObject("notification")
                notification?.get("min_priority")?.let { minPriority = it.asInt }
                notification?.get("delete_after")?.let { deleteAfter = it.asLong }
                success()
            }
            "POST /v1/account/password" -> {
                if (body!!.get("password").asString != passwords["sam"]) {
                    json(400, """{"code":40026,"http":400,"error":"invalid request: password confirmation is not correct"}""")
                } else {
                    passwords["sam"] = body.get("new_password").asString
                    success()
                }
            }
            "POST /v1/account/subscription", "PATCH /v1/account/subscription", "DELETE /v1/account/subscription" -> {
                if (failSubscriptionChanges) {
                    return json(500, """{"code":50001,"http":500,"error":"internal server error"}""")
                }
                val subBaseUrl = body?.get("base_url")?.asString ?: request.headers["X-BaseURL"]!!
                val topic = body?.get("topic")?.asString ?: request.headers["X-Topic"]!!
                val displayName = body?.get("display_name")?.takeIf { !it.isJsonNull }?.asString
                val index = subscriptions.indexOfFirst { it.baseUrl == subBaseUrl && it.topic == topic }
                when (method) {
                    "POST" -> if (index >= 0) {
                        return json(409, """{"code":40903,"http":409,"error":"conflict: topic subscription already exists"}""")
                    } else {
                        subscriptions.add(Subscription(subBaseUrl, topic, displayName))
                    }
                    "PATCH" -> if (index < 0) {
                        return json(404, """{"code":40401,"http":404,"error":"page not found"}""")
                    } else {
                        subscriptions[index] = Subscription(subBaseUrl, topic, displayName)
                    }
                    else -> if (index >= 0) subscriptions.removeAt(index)
                }
                success()
            }
            else -> json(404, """{"code":40401,"http":404,"error":"page not found"}""")
        }
    }

    private fun success(): MockResponse {
        return json(200, """{"success":true}""")
    }

    private fun json(code: Int, body: String): MockResponse {
        return MockResponse.Builder().code(code).body(body).build()
    }
}
