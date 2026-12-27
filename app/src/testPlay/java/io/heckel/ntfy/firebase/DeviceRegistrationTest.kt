package io.heckel.ntfy.firebase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class DeviceRegistrationTest {
    private val now = 1_800_000_000_000L

    // Request and response

    @Test
    fun requestEncodesContractFieldsAndOmitsMissingId() {
        val request = RegisterRequest(
            id = null,
            fid = "fid1",
            platform = "android",
            version = "1.26.0",
            delivery = Delivery.TOPIC,
            topics = listOf(RegisterTopic("alerts"))
        )
        assertEquals(
            """{"fid":"fid1","platform":"android","version":"1.26.0","delivery":"topic","topics":[{"topic":"alerts"}]}""",
            request.toJson()
        )
        val withId = request.copy(id = "d_x", delivery = Delivery.DEVICE).toJson()
        assertTrue(withId.contains(""""id":"d_x""""))
        assertTrue(withId.contains(""""delivery":"device""""))
    }

    @Test
    fun responseDecodesContractFields() {
        val response = RegisterResponse.fromJson(
            """{"success": true, "id": "d_8fJ2", "requested_delivery": "device", "rejected": [{"topic": "x", "code": 40301}]}"""
        )
        assertEquals("d_8fJ2", response?.id)
        assertEquals(Delivery.DEVICE, response?.requestedDelivery)
        assertEquals(listOf(RejectedTopic("x", 40301)), response?.rejected)
    }

    @Test
    fun responseWithoutRejectedHasNone() {
        val response = RegisterResponse.fromJson("""{"success": true, "id": "d_1", "requested_delivery": "topic"}""")
        assertEquals(Delivery.TOPIC, response?.requestedDelivery)
        assertEquals(emptyList<RejectedTopic>(), response?.rejected)
    }

    @Test
    fun responseThatIsNotAValidNtfyAnswerIsNull() {
        // A proxy or captive portal answering 200 must not switch the delivery
        listOf(
            """{}""",
            """[]""",
            """{"success": false, "requested_delivery": "device"}""",
            """{"success": true, "id": "d_1"}""",
            """{"success": true, "requested_delivery": "carrier-pigeon"}"""
        ).forEach { json ->
            assertNull(json, RegisterResponse.fromJson(json))
        }
    }

    @Test
    fun responseThatIsNotJsonIsNull() {
        assertNull(RegisterResponse.fromJson("<html>"))
    }

    // Errors

    @Test
    fun errorCarriesStatusCodeAndRetryAfter() {
        val error = RegisterError.fromHttp(
            status = 429,
            body = """{"code":42912,"http":429,"error":"limit reached: too many new devices, please wait"}""",
            retryAfter = "60",
            now = now
        )
        assertEquals(429, error.status)
        assertEquals(42912, error.code)
        assertEquals(60_000L, error.retryAfterMillis)
    }

    @Test
    fun onlyNtfyNotFoundMeansNoDeviceRegistry() {
        val ntfy = RegisterError.fromHttp(404, """{"code":40401,"http":404,"error":"page not found"}""", null, now)
        val proxy = RegisterError.fromHttp(404, "<html>Not Found</html>", null, now)
        assertTrue(ntfy.meansNoDeviceRegistry)
        assertFalse(proxy.meansNoDeviceRegistry)
    }

    @Test
    fun errorWithoutJsonBodyHasNoCode() {
        val error = RegisterError.fromHttp(status = 502, body = "Bad Gateway", retryAfter = null, now = now)
        assertEquals(502, error.status)
        assertNull(error.code)
        assertNull(error.retryAfterMillis)
    }

    @Test
    fun retryAfterParsesSecondsAndHttpDate() {
        assertEquals(120_000L, RegisterError.parseRetryAfter("120", now))
        assertNull(RegisterError.parseRetryAfter(null, now))
        assertNull(RegisterError.parseRetryAfter("soon", now))
        assertNull(RegisterError.parseRetryAfter("-5", now))
        val later = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now + 90_000).atOffset(ZoneOffset.UTC))
        assertEquals(90_000L, RegisterError.parseRetryAfter(later, now))
    }

    // State

    @Test
    fun usesFcmTopicsFollowsDelivery() {
        assertTrue(DeviceState().usesFcmTopics)
        assertFalse(DeviceState(delivery = Delivery.DEVICE).usesFcmTopics)
    }
}
