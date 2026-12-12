package io.heckel.ntfy.firebase

import com.google.gson.JsonParser
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DeviceRegistrationTest {
    @Test
    fun buildDeviceRequestOnlyIncludesAppBaseUrl() {
        val request = buildDeviceRequest(
            id = null,
            fcmToken = "tok",
            version = "1.2.3",
            appBaseUrl = APP_BASE_URL,
            globalMutedUntil = 0,
            globalMinPriority = Repository.MIN_PRIORITY_ANY,
            subscriptions = listOf(
                newSubscription(1, APP_BASE_URL, "zeta"),
                newSubscription(2, "https://ntfy.example.com", "selfhosted"),
                newSubscription(3, APP_BASE_URL, "upAbc", upAppId = "org.example.app"),
                newSubscription(4, APP_BASE_URL, "alpha")
            )
        )
        assertEquals(listOf("alpha", "zeta"), request.topics.map { it.topic })
        assertEquals("android", request.platform)
        assertEquals("1.2.3", request.version)
        assertEquals("tok", request.fcmToken)
    }

    @Test
    fun buildDeviceRequestResolvesMuteAndMinPriority() {
        val request = buildDeviceRequest(
            id = "d_abc",
            fcmToken = "tok",
            version = "1.2.3",
            appBaseUrl = APP_BASE_URL,
            globalMutedUntil = Repository.MUTED_UNTIL_FOREVER,
            globalMinPriority = 3,
            subscriptions = listOf(
                newSubscription(1, APP_BASE_URL, "a", mutedUntil = 1795900000, minPriority = Repository.MIN_PRIORITY_USE_GLOBAL),
                newSubscription(2, APP_BASE_URL, "b", minPriority = 5)
            )
        )
        assertEquals("d_abc", request.id)
        assertEquals(Repository.MUTED_UNTIL_FOREVER, request.mutedUntil)
        assertEquals(DeviceTopic("a", mutedUntil = 1795900000, minPriority = 3), request.topics[0])
        assertEquals(DeviceTopic("b", mutedUntil = 0, minPriority = 5), request.topics[1])
    }

    @Test
    fun deviceRequestJson() {
        val withoutId = JsonParser.parseString(newRequest(id = null).toJson()).asJsonObject
        assertFalse(withoutId.has("id"))
        assertEquals("tok", withoutId["fcm_token"].asString)
        assertEquals("android", withoutId["platform"].asString)
        assertEquals(0L, withoutId["muted_until"].asLong)
        val topic = withoutId["topics"].asJsonArray[0].asJsonObject
        assertEquals("a", topic["topic"].asString)
        assertEquals(0L, topic["muted_until"].asLong)
        assertEquals(1, topic["min_priority"].asInt)

        val withId = JsonParser.parseString(newRequest(id = "d_abc").toJson()).asJsonObject
        assertEquals("d_abc", withId["id"].asString)
    }

    @Test
    fun parseRegisterResultSuccess() {
        val body = """{"success": true, "id": "d_xyz", "fcm_topics": false, "rejected": [{"topic": "secret", "code": 40301}], "refresh_interval": 3600}"""
        val result = parseRegisterResult(200, body)
        assertTrue(result is RegisterResult.Registered)
        result as RegisterResult.Registered
        assertEquals("d_xyz", result.id)
        assertFalse(result.fcmTopics)
        assertEquals(listOf("secret"), result.rejectedTopics)
        assertEquals(3600L, result.refreshIntervalSeconds)
    }

    @Test
    fun parseRegisterResultSuccessDefaults() {
        val result = parseRegisterResult(200, """{"success": true, "id": "d_xyz", "fcm_topics": true}""")
        result as RegisterResult.Registered
        assertTrue(result.fcmTopics)
        assertEquals(emptyList<String>(), result.rejectedTopics)
        assertEquals(DEFAULT_REFRESH_INTERVAL_SECONDS, result.refreshIntervalSeconds)
    }

    @Test
    fun parseRegisterResultSuccessWithoutIdIsRetryableFailure() {
        val result = parseRegisterResult(200, """{"success": true}""")
        assertEquals(RegisterResult.Failed(httpCode = 200, errorCode = null, retryable = true), result)
    }

    @Test
    fun parseRegisterResultErrors() {
        assertEquals(RegisterResult.NotSupported, parseRegisterResult(404, """{"code": 40401, "http": 404, "error": "page not found"}"""))
        assertEquals(RegisterResult.Failed(429, 42912, retryable = true), parseRegisterResult(429, """{"code": 42912, "http": 429, "error": "limit reached"}"""))
        assertEquals(RegisterResult.Failed(429, 42913, retryable = true), parseRegisterResult(429, """{"code": 42913, "http": 429, "error": "limit reached"}"""))
        assertEquals(RegisterResult.Failed(502, null, retryable = true), parseRegisterResult(502, "<html>bad gateway</html>"))
        assertEquals(RegisterResult.Failed(400, 40070, retryable = false), parseRegisterResult(400, """{"code": 40070, "http": 400, "error": "too many topics"}"""))
        assertEquals(RegisterResult.Failed(401, 40101, retryable = false), parseRegisterResult(401, """{"code": 40101, "http": 401, "error": "unauthorized"}"""))
    }

    @Test
    fun retryDelayGrowsWithJitterAndIsCapped() {
        val random = Random(42)
        for (attempt in 0 until 20) {
            val max = minOf(RETRY_BASE_DELAY_MILLIS shl minOf(attempt, 20), RETRY_MAX_DELAY_MILLIS)
            repeat(50) {
                val delay = retryDelayMillis(attempt, random)
                assertTrue("attempt $attempt: $delay < ${max / 2}", delay >= max / 2)
                assertTrue("attempt $attempt: $delay > $max", delay <= max)
            }
        }
        val delays = (0 until 50).map { retryDelayMillis(3, random) }.toSet()
        assertTrue("expected jitter, got $delays", delays.size > 1)
    }

    private fun newRequest(id: String?): DeviceRequest {
        return DeviceRequest(
            id = id,
            fcmToken = "tok",
            platform = "android",
            version = "1.2.3",
            mutedUntil = 0,
            topics = listOf(DeviceTopic("a", mutedUntil = 0, minPriority = 1))
        )
    }

    companion object {
        const val APP_BASE_URL = "https://ntfy.sh"

        fun newSubscription(
            id: Long,
            baseUrl: String,
            topic: String,
            mutedUntil: Long = 0,
            minPriority: Int = Repository.MIN_PRIORITY_USE_GLOBAL,
            upAppId: String? = null
        ): Subscription {
            return Subscription(
                id = id,
                baseUrl = baseUrl,
                topic = topic,
                instant = false,
                mutedUntil = mutedUntil,
                minPriority = minPriority,
                autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
                insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
                lastNotificationId = null,
                icon = null,
                upAppId = upAppId,
                upConnectorToken = if (upAppId != null) "token$id" else null,
                displayName = null,
                dedicatedChannels = false
            )
        }
    }
}
