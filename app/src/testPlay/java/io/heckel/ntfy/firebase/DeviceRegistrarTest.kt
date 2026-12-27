package io.heckel.ntfy.firebase

import androidx.work.NetworkType
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRegistrarTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    // Request

    @Test
    fun requestHasAppServerTopicsOnly() {
        val request = DeviceRegistrar.makeRequest(
            subscriptions = listOf(
                subscription(APP_BASE_URL, "alerts", upAppId = null),
                subscription(SELF_HOSTED, "backups", upAppId = null),
                subscription(APP_BASE_URL, "upAbc123", upAppId = "org.example.chat")
            ),
            appBaseUrl = APP_BASE_URL,
            id = "d_abc",
            fid = "fid1",
            version = "1.26.0",
            delivery = Delivery.DEVICE
        )
        assertEquals("d_abc", request.id)
        assertEquals("fid1", request.fid)
        assertEquals("android", request.platform)
        assertEquals("1.26.0", request.version)
        assertEquals(Delivery.DEVICE, request.delivery)
        assertEquals(listOf(RegisterTopic("alerts")), request.topics)
    }

    @Test
    fun requestTopicsAreSortedAndDeduplicated() {
        assertEquals(listOf("a", "b"), request(topics = listOf("b", "a", "b")).topics.map { it.topic })
    }

    @Test
    fun requestTopicsAreCappedAtTheServerLimit() {
        // Above the limit, the app stays on FCM topics (see overLimit*), so the row only needs to stay current
        val many = (0 until 150).map { "t%03d".format(it) }
        assertEquals(many.take(100), request(topics = many.reversed()).topics.map { it.topic })
    }

    @Test
    fun fcmTopicsAreAppServerTopicsWithoutCap() {
        val subscriptions = (0 until 150).map { subscription(APP_BASE_URL, "t%03d".format(it), upAppId = null) } +
            subscription(SELF_HOSTED, "backups", upAppId = null) +
            subscription(APP_BASE_URL, "t000", upAppId = null)
        val topics = DeviceRegistrar.fcmTopics(subscriptions, APP_BASE_URL)
        assertEquals(150, topics.size)
        assertFalse(topics.contains("$SELF_HOSTED/backups".sha256()))
        assertFalse(topics.contains("backups"))
    }

    @Test
    fun supportIdIsTheFirstEightCharsOfTheDeviceIdLikeInServerLogs() {
        assertEquals("d_XmyROq", DeviceRegistrar.supportId("d_XmyROqDlvQEt6ltif6OCdlQx"))
        assertNull(DeviceRegistrar.supportId(null))
    }

    @Test
    fun fidMustBeUrlSafeAndAtMost512Chars() {
        assertTrue(DeviceRegistrar.isValidFid("cR4x-Phone_A7Lq2mN9vB1zW"))
        assertTrue(DeviceRegistrar.isValidFid("a".repeat(512)))
        assertFalse(DeviceRegistrar.isValidFid(""))
        assertFalse(DeviceRegistrar.isValidFid("a".repeat(513)))
        assertFalse(DeviceRegistrar.isValidFid("has space"))
        assertFalse(DeviceRegistrar.isValidFid("colon:x"))
    }

    // Fingerprint and freshness

    @Test
    fun fingerprintIgnoresIdButNotTopicsFidDeliveryOrUser() {
        val base = DeviceRegistrar.fingerprint(request(), authorization = null)
        assertEquals(base, DeviceRegistrar.fingerprint(request(id = "d_x"), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(topics = listOf("other")), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(fid = "fid2"), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(delivery = Delivery.DEVICE), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(), authorization = "Basic abc"))
    }

    @Test
    fun fingerprintChangesWhenGoingOverTheTopicLimit() {
        // The request is capped at MAX_TOPICS, so a topic past the cap would otherwise leave it unchanged and skip the registration
        val under = DeviceRegistrar.fingerprint(request(), authorization = null, overLimit = false)
        assertNotEquals(under, DeviceRegistrar.fingerprint(request(), authorization = null, overLimit = true))
    }

    @Test
    fun fingerprintIgnoresReceivedCounts() {
        val base = DeviceRegistrar.fingerprint(request(), authorization = null)
        assertEquals(base, DeviceRegistrar.fingerprint(request().copy(received = Received(1, 2)), authorization = null))
    }

    // Received counts

    @Test
    fun receivedCountsGoIntoTheCurrentHour() {
        var hours = DeviceRegistrar.countReceived(emptyList(), ReceivedVia.TOPIC, now)
        hours = DeviceRegistrar.countReceived(hours, ReceivedVia.DEVICE, now + 60_000)
        hours = DeviceRegistrar.countReceived(hours, ReceivedVia.DEVICE, now + hour)
        assertEquals(2, hours.size)
        assertEquals(Received(topic = 1, device = 2), DeviceRegistrar.sumReceived(hours, now + hour))
    }

    @Test
    fun receivedCountsOlderThanADayAreDropped() {
        val hours = DeviceRegistrar.countReceived(emptyList(), ReceivedVia.TOPIC, now)
        assertEquals(Received(1, 0), DeviceRegistrar.sumReceived(hours, now + 23 * hour))
        assertEquals(Received(0, 0), DeviceRegistrar.sumReceived(hours, now + 24 * hour))
        assertEquals(listOf(ReceivedHour(hour = (now + 24 * hour) / hour, device = 1)), DeviceRegistrar.countReceived(hours, ReceivedVia.DEVICE, now + 24 * hour))
    }

    @Test
    fun neverRegisteredIsNotFresh() {
        assertFalse(DeviceRegistrar.isFresh(DeviceState(), "fp", now))
    }

    @Test
    fun fcmResubscribeIsDueMonthlyAndOnlyOnTopicDelivery() {
        val now = 1_800_000_000_000L
        val day = 24 * 3600 * 1000L
        assertTrue(DeviceRegistrar.isFcmResubscribeDue(DeviceState(), now)) // Never, e.g. right after the upgrade
        assertFalse(DeviceRegistrar.isFcmResubscribeDue(DeviceState(fcmResubscribedAt = now - 29 * day), now))
        assertTrue(DeviceRegistrar.isFcmResubscribeDue(DeviceState(fcmResubscribedAt = now - 30 * day), now))
        assertFalse(DeviceRegistrar.isFcmResubscribeDue(DeviceState(delivery = Delivery.DEVICE), now))
    }

    @Test
    fun unchangedStateWithinThreeHoursIsFresh() {
        val state = DeviceState(id = "d_x", fingerprint = "fp", lastRegisteredAt = now - 2 * hour)
        assertTrue(DeviceRegistrar.isFresh(state, "fp", now))
        assertFalse(DeviceRegistrar.isFresh(state, "changed", now))
    }

    @Test
    fun registrationIsStaleAfterThreeHours() {
        val state = DeviceState(fingerprint = "fp", lastRegisteredAt = now - 3 * hour)
        assertEquals(3 * hour, DeviceRegistrar.REFRESH_INTERVAL_MILLIS)
        assertFalse(DeviceRegistrar.isFresh(state, "fp", now))
    }

    // Staying put

    @Test
    fun topicWhileOnTopicStays() {
        val (state, actions) = decide(registered(wants = Delivery.TOPIC))
        assertEquals("d_new", state.id)
        assertEquals(Delivery.TOPIC, state.delivery)
        assertEquals("fp", state.fingerprint)
        assertEquals(now, state.lastRegisteredAt)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun deviceWhileOnDeviceDoesNothingMore() {
        val (state, actions) = decide(registered(id = "d_x", wants = Delivery.DEVICE), state = onDevice())
        assertEquals(Delivery.DEVICE, state.delivery)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun deviceWhileOnDeviceRetriesFailedUnsubscribe() {
        val (state, actions) = decide(registered(id = "d_x", wants = Delivery.DEVICE), state = onDevice(needsFcmUnsubscribe = true))
        assertTrue(state.needsFcmUnsubscribe) // Cleared only once the unsubscribe worked
        assertEquals(SwitchActions(unsubscribeFcmTopics = true), actions)
    }

    @Test
    fun alwaysStoresReturnedId() {
        val (state, _) = decide(registered(id = "d_fresh", wants = Delivery.TOPIC), state = DeviceState(id = "d_expired"))
        assertEquals("d_fresh", state.id)
    }

    // Switch to device

    @Test
    fun deviceWhileOnTopicReportsDeviceFirst() {
        // Step 1: the server wants device, the app reports device first and stays on its FCM topics meanwhile
        val (state, actions) = decide(registered(wants = Delivery.DEVICE))
        assertEquals(Delivery.TOPIC, state.delivery)
        assertFalse(state.needsFcmUnsubscribe)
        assertEquals(SwitchActions(deliveryToReport = Delivery.DEVICE), actions)
    }

    @Test
    fun deviceReportAcceptedLeavesFcmTopicsAndPollsLater() {
        // Step 2: only after the 200 for "device" does the app leave its FCM topics, and polls a minute later
        val (state, actions) = decide(registered(wants = Delivery.DEVICE), reported = Delivery.DEVICE)
        assertEquals(Delivery.DEVICE, state.delivery)
        assertTrue(state.needsFcmUnsubscribe)
        assertEquals(SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true), actions)
    }

    @Test
    fun deviceReportFailedStaysOnTopicAndRetries() {
        val (state, actions) = decide(failed(status = 503), reported = Delivery.DEVICE)
        assertEquals(DeviceState(), state)
        assertEquals(SwitchActions(retry = true), actions)
    }

    @Test
    fun deviceReportAnsweredWithTopicReportsTopicAgain() {
        val (state, actions) = decide(registered(wants = Delivery.TOPIC), reported = Delivery.DEVICE)
        assertEquals(Delivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(deliveryToReport = Delivery.TOPIC), actions)
    }

    // Switch back to topic

    @Test
    fun topicWhileOnDeviceSubscribesFirst() {
        val (state, actions) = decide(registered(id = "d_x", wants = Delivery.TOPIC), state = onDevice())
        assertEquals(Delivery.DEVICE, state.delivery) // Until every subscribe worked
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    @Test
    fun subscribeSucceededReportsTopic() {
        val (state, actions) = DeviceRegistrar.afterFcmSubscribe(succeeded = true, state = onDevice(needsFcmUnsubscribe = true))
        assertEquals(SwitchActions(deliveryToReport = Delivery.TOPIC), actions)
        assertEquals(Delivery.TOPIC, state.delivery)
        assertFalse(state.needsFcmUnsubscribe)
    }

    @Test
    fun subscribeFailedStaysOnDeviceAndRetries() {
        val before = onDevice().copy(fingerprint = "fp", lastRegisteredAt = now)
        val (state, actions) = DeviceRegistrar.afterFcmSubscribe(succeeded = false, state = before)
        assertEquals(SwitchActions(retry = true), actions) // Else nothing tries again before the next open or change
        assertEquals(Delivery.DEVICE, state.delivery)
        assertNull(state.fingerprint) // So the next trigger registers (and tries again) even within 3h
    }

    // Failures

    @Test
    fun errorsOnDeviceNeverSwitch() {
        // Only a valid answer with requested_delivery "topic" takes a device back to FCM topics
        val before = onDevice().copy(fingerprint = "old")
        listOf(failed(status = 401, code = 40101), failed(status = 400, code = 40070), failed(status = 403, code = 40301)).forEach { outcome ->
            assertEquals(Decision(before, SwitchActions()), decide(outcome, state = before))
        }
        listOf(failed(status = 429, code = 42912), failed(status = 507, code = 50702)).forEach { outcome ->
            assertEquals(Decision(before, SwitchActions(retry = true)), decide(outcome, state = before))
        }
    }

    @Test
    fun permanentClientErrorOnTopicIsNotRetried() {
        val before = DeviceState(fingerprint = "old")
        listOf(failed(status = 400, code = 40070), failed(status = 401, code = 40101), failed(status = 403, code = 40301)).forEach { outcome ->
            val (state, actions) = decide(outcome, state = before)
            assertEquals(before, state)
            assertEquals(SwitchActions(), actions)
        }
    }

    @Test
    fun clientErrorWithoutNtfyCodeNeverSwitchesAndIsRetried() {
        // Not from ntfy (e.g. a misconfigured proxy or load balancer): no switch, try again later
        listOf(onDevice(), DeviceState()).forEach { before ->
            listOf(failed(status = 400), failed(status = 401), failed(status = 403), failed(status = 404)).forEach { outcome ->
                val (state, actions) = decide(outcome, state = before)
                assertEquals(before, state)
                assertEquals(SwitchActions(retry = true), actions)
            }
        }
    }

    @Test
    fun retryableClientErrorOnTopicIsRetried() {
        listOf(408, 409, 429).forEach { status ->
            val (_, actions) = decide(failed(status = status))
            assertEquals(SwitchActions(retry = true), actions)
        }
    }

    @Test
    fun notFoundStaysAndWaits() {
        listOf(DeviceState(), onDevice()).forEach { before ->
            val (state, actions) = decide(RegisterOutcome.NotFound, state = before)
            assertEquals(before.delivery, state.delivery)
            assertEquals(now, state.lastRegisteredAt)
            assertEquals("fp", state.fingerprint)
            assertEquals(SwitchActions(), actions)
        }
    }

    @Test
    fun otherFailureChangesNothingAndRetries() {
        val before = onDevice().copy(fingerprint = "old")
        listOf(failed(status = 503), failed(status = 409, code = 40911), failed(status = null)).forEach { outcome ->
            val (state, actions) = decide(outcome, state = before)
            assertEquals(before, state)
            assertEquals(SwitchActions(retry = true), actions)
        }
    }

    @Test
    fun tooManyRequestsHonorsRetryAfter() {
        val (_, actions) = decide(failed(status = 429, code = 42901, retryAfterMillis = 600_000L), state = onDevice())
        assertEquals(SwitchActions(retry = true, retryAfterMillis = 600_000L), actions)
    }

    @Test
    fun newDeviceLimitOnTopicRetries() {
        val (state, actions) = decide(failed(status = 429, code = 42912, retryAfterMillis = 60_000L))
        assertEquals(Delivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(retry = true, retryAfterMillis = 60_000L), actions)
    }

    // More than 100 topics

    @Test
    fun overLimitOnTopicStaysOnTopicEvenIfServerWantsDevice() {
        val (state, actions) = decide(registered(wants = Delivery.DEVICE), overLimit = true)
        assertEquals(Delivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun overLimitOnDeviceGoesBackToTopic() {
        val (_, actions) = decide(registered(wants = Delivery.DEVICE), state = onDevice(), overLimit = true)
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    @Test
    fun overLimitBeatsPreferredDevice() {
        val (_, actions) = decide(registered(wants = Delivery.DEVICE), preferred = Delivery.DEVICE, overLimit = true)
        assertEquals(SwitchActions(), actions)
    }

    // Delivery setting (follow the server, or always device or FCM topics)

    @Test
    fun preferredDeviceSwitchesWhateverTheServerSays() {
        val (_, step1) = decide(registered(wants = Delivery.TOPIC), preferred = Delivery.DEVICE)
        assertEquals(SwitchActions(deliveryToReport = Delivery.DEVICE), step1)
        val (state, step2) = decide(registered(wants = Delivery.TOPIC), reported = Delivery.DEVICE, preferred = Delivery.DEVICE)
        assertEquals(Delivery.DEVICE, state.delivery)
        assertEquals(SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true), step2)
        val (_, stays) = decide(registered(id = "d_x", wants = Delivery.TOPIC), state = onDevice(), preferred = Delivery.DEVICE)
        assertEquals(SwitchActions(), stays)
    }

    @Test
    fun preferredTopicStaysOnTopicWhateverTheServerSays() {
        val (state, actions) = decide(registered(wants = Delivery.DEVICE), preferred = Delivery.TOPIC)
        assertEquals(Delivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun preferredTopicTakesADeviceBackToTopic() {
        val (_, actions) = decide(registered(id = "d_x", wants = Delivery.DEVICE), state = onDevice(), preferred = Delivery.TOPIC)
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    @Test
    fun noPreferenceFollowsServerAgain() {
        val (_, actions) = decide(registered(id = "d_x", wants = Delivery.TOPIC), state = onDevice(), preferred = null)
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    // Delete

    @Test
    fun deleteSuccessForgetsDevice() {
        val before = onDevice()
        listOf(RegisterOutcome.Deleted, RegisterOutcome.NotFound).forEach { outcome ->
            val (state, actions) = DeviceRegistrar.decideAfterDelete(outcome, before, "fp", now)
            assertNull(state.id)
            assertEquals("fp", state.fingerprint)
            assertEquals(Delivery.DEVICE, state.delivery)
            assertEquals(SwitchActions(), actions)
        }
        val (failedState, actions) = DeviceRegistrar.decideAfterDelete(failed(status = 503), before, "fp", now)
        assertEquals(before, failedState)
        assertTrue(actions.retry)
    }

    // Timing

    @Test
    fun retryDelayHasJitterAroundCappedBackoff() {
        listOf(0, 1, 2, 5, 20, 1000).forEach { attempt ->
            val low = DeviceRegistrar.retryDelay(attempt, random = 0.0)
            val high = DeviceRegistrar.retryDelay(attempt, random = 0.999)
            val base = minOf(DeviceRegistrar.RETRY_BASE_DELAY_MILLIS shl minOf(attempt, 20), DeviceRegistrar.RETRY_MAX_DELAY_MILLIS)
            assertEquals("attempt $attempt", base / 2, low)
            assertTrue("attempt $attempt", high < base * 3 / 2)
            assertTrue("attempt $attempt", high > low)
        }
    }

    @Test
    fun retryDelayWaitsAtLeastRetryAfter() {
        assertTrue(DeviceRegistrar.retryDelay(0, random = 0.0, retryAfterMillis = 600_000L) >= 600_000L)
        assertTrue(DeviceRegistrar.retryDelay(0, random = 0.999, retryAfterMillis = 600_000L) < 666_000L)
        // A short Retry-After never undercuts the backoff
        assertEquals(DeviceRegistrar.retryDelay(10, random = 0.0), DeviceRegistrar.retryDelay(10, random = 0.0, retryAfterMillis = 1_000L))
    }

    @Test
    fun retryWorkWaitsForNetworkAndCarriesTheAttempt() {
        val work = DeviceRegistrar.retryWork(delayMillis = 45_000L, attempt = 3)
        assertEquals(45_000L, work.workSpec.initialDelay)
        assertEquals(NetworkType.CONNECTED, work.workSpec.constraints.requiredNetworkType)
        assertEquals(3, work.workSpec.input.getInt(DeviceRegistrationWorker.KEY_ATTEMPT, 0))
    }

    @Test
    fun refreshWorkRegistersEveryTwelveHoursWithNetwork() {
        val work = DeviceRegistrar.refreshWork()
        assertEquals(12 * hour, work.workSpec.intervalDuration)
        assertEquals(NetworkType.CONNECTED, work.workSpec.constraints.requiredNetworkType)
        assertTrue(work.workSpec.input.getBoolean(DeviceRegistrationWorker.KEY_REFRESH, false))
    }

    private fun subscription(baseUrl: String, topic: String, upAppId: String?): Subscription {
        return Subscription(
            id = 0,
            baseUrl = baseUrl,
            topic = topic,
            instant = false,
            mutedUntil = 0,
            minPriority = 0,
            autoDelete = 0,
            insistent = 0,
            lastNotificationId = null,
            icon = null,
            upAppId = upAppId,
            upConnectorToken = null,
            displayName = null,
            dedicatedChannels = false
        )
    }

    private fun request(
        topics: List<String> = listOf("alerts"),
        fid: String = "fid1",
        id: String? = null,
        delivery: Delivery = Delivery.TOPIC
    ): RegisterRequest {
        return DeviceRegistrar.makeRequest(
            subscriptions = topics.map { subscription(APP_BASE_URL, it, upAppId = null) },
            appBaseUrl = APP_BASE_URL,
            id = id,
            fid = fid,
            version = "1.26.0",
            delivery = delivery
        )
    }

    private fun registered(id: String = "d_new", wants: Delivery): RegisterOutcome {
        return RegisterOutcome.Registered(
            RegisterResponse(
                id = id,
                requestedDelivery = wants,
                rejected = emptyList()
            )
        )
    }

    private fun failed(status: Int?, code: Int? = null, retryAfterMillis: Long? = null): RegisterOutcome {
        return RegisterOutcome.Failed(
            RegisterError(
                status = status,
                code = code,
                retryAfterMillis = retryAfterMillis,
                reason = "test"
            )
        )
    }

    private fun onDevice(needsFcmUnsubscribe: Boolean = false): DeviceState {
        return DeviceState(
            id = "d_x",
            delivery = Delivery.DEVICE,
            needsFcmUnsubscribe = needsFcmUnsubscribe
        )
    }

    private fun decide(
        outcome: RegisterOutcome,
        state: DeviceState = DeviceState(),
        reported: Delivery? = null,
        preferred: Delivery? = null,
        overLimit: Boolean = false
    ): Decision {
        return DeviceRegistrar.decide(outcome, state, reported ?: state.delivery, preferred, overLimit, "fp", now)
    }

    companion object {
        private const val APP_BASE_URL = "https://ntfy.sh"
        private const val SELF_HOSTED = "https://ntfy.example.com"
    }
}
