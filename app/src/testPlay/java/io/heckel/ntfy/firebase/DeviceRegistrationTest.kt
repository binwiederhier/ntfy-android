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
        val request = DeviceRegistrationRequest(
            id = null,
            fid = "fid1",
            platform = "android",
            version = "1.26.0",
            delivery = DeviceDelivery.TOPIC,
            topics = listOf(DeviceTopic("alerts"))
        )
        assertEquals(
            """{"fid":"fid1","platform":"android","version":"1.26.0","delivery":"topic","topics":[{"topic":"alerts"}]}""",
            request.toJson()
        )
        val withId = request.copy(id = "d_x", delivery = DeviceDelivery.DEVICE).toJson()
        assertTrue(withId.contains(""""id":"d_x""""))
        assertTrue(withId.contains(""""delivery":"device""""))
    }

    @Test
    fun responseDecodesContractFields() {
        val response = DeviceRegistrationResponse.fromJson(
            """{"success": true, "id": "d_8fJ2", "requested_delivery": "device", "rejected": [{"topic": "x", "code": 40301}]}"""
        )
        assertEquals("d_8fJ2", response?.id)
        assertEquals(DeviceDelivery.DEVICE, response?.requestedDelivery)
        assertEquals(listOf(DeviceRejectedTopic("x", 40301)), response?.rejected)
    }

    @Test
    fun responseWithoutRejectedHasNone() {
        val response = DeviceRegistrationResponse.fromJson("""{"success": true, "id": "d_1", "requested_delivery": "topic"}""")
        assertEquals(DeviceDelivery.TOPIC, response?.requestedDelivery)
        assertEquals(emptyList<DeviceRejectedTopic>(), response?.rejected)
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
            assertNull(json, DeviceRegistrationResponse.fromJson(json))
        }
    }

    @Test
    fun responseThatIsNotJsonIsNull() {
        assertNull(DeviceRegistrationResponse.fromJson("<html>"))
    }

    // Errors

    @Test
    fun errorCarriesStatusCodeAndRetryAfter() {
        val error = DeviceRegistrationError.fromHttp(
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
        val ntfy = DeviceRegistrationError.fromHttp(404, """{"code":40401,"http":404,"error":"page not found"}""", null, now)
        val proxy = DeviceRegistrationError.fromHttp(404, "<html>Not Found</html>", null, now)
        assertTrue(ntfy.meansNoDeviceRegistry)
        assertFalse(proxy.meansNoDeviceRegistry)
    }

    @Test
    fun errorWithoutJsonBodyHasNoCode() {
        val error = DeviceRegistrationError.fromHttp(status = 502, body = "Bad Gateway", retryAfter = null, now = now)
        assertEquals(502, error.status)
        assertNull(error.code)
        assertNull(error.retryAfterMillis)
    }

    @Test
    fun retryAfterParsesSecondsAndHttpDate() {
        assertEquals(120_000L, DeviceRegistrationError.parseRetryAfter("120", now))
        assertNull(DeviceRegistrationError.parseRetryAfter(null, now))
        assertNull(DeviceRegistrationError.parseRetryAfter("soon", now))
        assertNull(DeviceRegistrationError.parseRetryAfter("-5", now))
        val later = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now + 90_000).atOffset(ZoneOffset.UTC))
        assertEquals(90_000L, DeviceRegistrationError.parseRetryAfter(later, now))
    }

    // State

    @Test
    fun usesFcmTopicsFollowsDelivery() {
        assertTrue(DeviceState().usesFcmTopics)
        assertFalse(DeviceState(delivery = DeviceDelivery.DEVICE).usesFcmTopics)
    }
}
