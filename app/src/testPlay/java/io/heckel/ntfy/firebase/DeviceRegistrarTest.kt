package io.heckel.ntfy.firebase

import androidx.work.NetworkType
import io.heckel.ntfy.util.sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DeviceRegistrarTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    // Request

    @Test
    fun requestHasAppServerTopicsOnly() {
        val request = DeviceRegistrar.makeRequest(
            subscriptions = listOf(
                DeviceSubscription(APP_BASE_URL, "alerts", upAppId = null),
                DeviceSubscription(SELF_HOSTED, "backups", upAppId = null),
                DeviceSubscription(APP_BASE_URL, "upAbc123", upAppId = "org.example.chat")
            ),
            appBaseUrl = APP_BASE_URL,
            id = "d_abc",
            fid = "fid1",
            version = "1.26.0",
            delivery = DeviceDelivery.DEVICE
        )
        assertEquals("d_abc", request.id)
        assertEquals("fid1", request.fid)
        assertEquals("android", request.platform)
        assertEquals("1.26.0", request.version)
        assertEquals(DeviceDelivery.DEVICE, request.delivery)
        assertEquals(listOf(DeviceTopic("alerts")), request.topics)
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

    // FCM topic rounds

    @Test
    fun topicRoundsPickUpTopicsAddedMeanwhile() = runBlocking {
        val subscriptions = mutableListOf("a")
        val called = mutableListOf<String>()
        val succeeded = DeviceRegistrar.forEachTopicInRounds({ subscriptions.toList() }) { topic ->
            called.add(topic)
            if (topic == "a") subscriptions.add("b") // Subscribed while the first round runs
            true
        }
        assertTrue(succeeded)
        assertEquals(listOf("a", "b"), called)
    }

    @Test
    fun topicRoundsStopOnFailure() = runBlocking {
        val subscriptions = mutableListOf("a")
        val called = mutableListOf<String>()
        val succeeded = DeviceRegistrar.forEachTopicInRounds({ subscriptions.toList() }) { topic ->
            called.add(topic)
            subscriptions.add("b")
            false
        }
        assertFalse(succeeded)
        assertEquals(listOf("a"), called)
    }

    @Test
    fun fcmTopicsAreAppServerTopicsWithoutCap() {
        val subscriptions = (0 until 150).map { DeviceSubscription(APP_BASE_URL, "t%03d".format(it), upAppId = null) } +
            DeviceSubscription(SELF_HOSTED, "backups", upAppId = null) +
            DeviceSubscription(APP_BASE_URL, "t000", upAppId = null)
        val topics = DeviceRegistrar.fcmTopics(subscriptions, APP_BASE_URL)
        assertEquals(150, topics.size)
        assertFalse(topics.contains("$SELF_HOSTED/backups".sha256()))
        assertFalse(topics.contains("backups"))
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

    // Fingerprint and plan

    @Test
    fun fingerprintIgnoresIdButNotTopicsFidDeliveryOrUser() {
        val base = DeviceRegistrar.fingerprint(request(), authorization = null)
        assertEquals(base, DeviceRegistrar.fingerprint(request(id = "d_x"), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(topics = listOf("other")), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(fid = "fid2"), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(delivery = DeviceDelivery.DEVICE), authorization = null))
        assertNotEquals(base, DeviceRegistrar.fingerprint(request(), authorization = "Basic abc"))
    }

    @Test
    fun planRegistersWhenNeverRegistered() {
        val req = request()
        val fp = DeviceRegistrar.fingerprint(req, null)
        assertEquals(RegistrationPlan.Register, DeviceRegistrar.plan(req, DeviceState(), fp, now, force = false))
    }

    @Test
    fun planSkipsUnchangedStateWithinThreeHours() {
        val req = request()
        val fp = DeviceRegistrar.fingerprint(req, null)
        val state = DeviceState(id = "d_x", fingerprint = fp, lastRegisteredAt = now - 2 * hour)
        assertEquals(RegistrationPlan.Skip, DeviceRegistrar.plan(req, state, fp, now, force = false))
        assertEquals(RegistrationPlan.Register, DeviceRegistrar.plan(req, state, fp, now, force = true))
        assertEquals(RegistrationPlan.Register, DeviceRegistrar.plan(req, state, "changed", now, force = false))
    }

    @Test
    fun planRefreshesAfterThreeHours() {
        val req = request()
        val fp = DeviceRegistrar.fingerprint(req, null)
        val state = DeviceState(fingerprint = fp, lastRegisteredAt = now - 3 * hour)
        assertEquals(3 * hour, DeviceRegistrar.REFRESH_INTERVAL_MILLIS)
        assertEquals(RegistrationPlan.Register, DeviceRegistrar.plan(req, state, fp, now, force = false))
    }

    @Test
    fun planDeletesWhenNoSubscriptionsAreLeft() {
        val req = request(topics = emptyList())
        val fp = DeviceRegistrar.fingerprint(req, null)
        assertEquals(RegistrationPlan.Skip, DeviceRegistrar.plan(req, DeviceState(), fp, now, force = true))
        assertEquals(RegistrationPlan.Delete("d_x"), DeviceRegistrar.plan(req, DeviceState(id = "d_x"), fp, now, force = false))
    }

    // Staying put

    @Test
    fun topicWhileOnTopicStays() {
        val (state, actions) = decide(registered(wants = DeviceDelivery.TOPIC))
        assertEquals("d_new", state.id)
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertEquals("fp", state.fingerprint)
        assertEquals(now, state.lastRegisteredAt)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun deviceWhileOnDeviceDoesNothingMore() {
        val (state, actions) = decide(registered(id = "d_x", wants = DeviceDelivery.DEVICE), state = onDevice())
        assertEquals(DeviceDelivery.DEVICE, state.delivery)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun deviceWhileOnDeviceRetriesFailedUnsubscribe() {
        val (state, actions) = decide(registered(id = "d_x", wants = DeviceDelivery.DEVICE), state = onDevice(needsFcmUnsubscribe = true))
        assertTrue(state.needsFcmUnsubscribe) // Cleared only once the unsubscribe worked
        assertEquals(SwitchActions(unsubscribeFcmTopics = true), actions)
    }

    @Test
    fun alwaysStoresReturnedId() {
        val (state, _) = decide(registered(id = "d_fresh", wants = DeviceDelivery.TOPIC), state = DeviceState(id = "d_expired"))
        assertEquals("d_fresh", state.id)
    }

    // Switch to device

    @Test
    fun deviceWhileOnTopicReportsDeviceFirst() {
        // Step 1: the server wants device, the app reports device first and stays on its FCM topics meanwhile
        val (state, actions) = decide(registered(wants = DeviceDelivery.DEVICE))
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertFalse(state.needsFcmUnsubscribe)
        assertEquals(SwitchActions(report = DeviceDelivery.DEVICE), actions)
    }

    @Test
    fun deviceReportAcceptedLeavesFcmTopicsAndPollsLater() {
        // Step 2: only after the 200 for "device" does the app leave its FCM topics, and polls a minute later
        val (state, actions) = decide(registered(wants = DeviceDelivery.DEVICE), reported = DeviceDelivery.DEVICE)
        assertEquals(DeviceDelivery.DEVICE, state.delivery)
        assertTrue(state.needsFcmUnsubscribe)
        assertEquals(SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true), actions)
    }

    @Test
    fun deviceReportFailedStaysOnTopicAndRetries() {
        val (state, actions) = decide(failed(status = 503), reported = DeviceDelivery.DEVICE)
        assertEquals(DeviceState(), state)
        assertEquals(SwitchActions(retry = true), actions)
    }

    @Test
    fun deviceReportAnsweredWithTopicReportsTopicAgain() {
        val (state, actions) = decide(registered(wants = DeviceDelivery.TOPIC), reported = DeviceDelivery.DEVICE)
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(report = DeviceDelivery.TOPIC), actions)
    }

    // Switch back to topic

    @Test
    fun topicWhileOnDeviceSubscribesFirst() {
        val (state, actions) = decide(registered(id = "d_x", wants = DeviceDelivery.TOPIC), state = onDevice())
        assertEquals(DeviceDelivery.DEVICE, state.delivery) // Until every subscribe worked
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    @Test
    fun subscribeSucceededReportsTopic() {
        val (state, actions) = DeviceRegistrar.afterFcmSubscribe(succeeded = true, state = onDevice(needsFcmUnsubscribe = true))
        assertEquals(SwitchActions(report = DeviceDelivery.TOPIC), actions)
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertFalse(state.needsFcmUnsubscribe)
    }

    @Test
    fun subscribeFailedStaysOnDeviceAndRetries() {
        val before = onDevice().copy(fingerprint = "fp", lastRegisteredAt = now)
        val (state, actions) = DeviceRegistrar.afterFcmSubscribe(succeeded = false, state = before)
        assertEquals(SwitchActions(retry = true), actions) // Else nothing tries again before the next open or change
        assertEquals(DeviceDelivery.DEVICE, state.delivery)
        assertNull(state.fingerprint) // So the next trigger registers (and tries again) even within 3h
    }

    // Failures

    @Test
    fun failureStatusOnDeviceGoesBackToTopic() {
        listOf(DeviceRegistrationOutcome.NotFound, failed(status = 401)).forEach { outcome ->
            val (state, actions) = decide(outcome, state = onDevice())
            assertEquals(DeviceDelivery.DEVICE, state.delivery)
            assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
        }
    }

    @Test
    fun failureCodeOnDeviceGoesBackToTopic() {
        listOf(429 to 42912, 507 to 50702).forEach { (status, code) ->
            val (_, actions) = decide(failed(status = status, code = code), state = onDevice())
            assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
        }
    }

    @Test
    fun permanentClientErrorOnDeviceGoesBackToTopic() {
        listOf(failed(status = 400, code = 40070), failed(status = 400, code = 40072), failed(status = 403, code = 40301)).forEach { outcome ->
            val (state, actions) = decide(outcome, state = onDevice())
            assertEquals(DeviceDelivery.DEVICE, state.delivery)
            assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
        }
    }

    @Test
    fun permanentClientErrorOnTopicIsNotRetried() {
        val before = DeviceState(fingerprint = "old")
        listOf(failed(status = 400, code = 40070), failed(status = 401), failed(status = 403, code = 40301)).forEach { outcome ->
            val (state, actions) = decide(outcome, state = before)
            assertEquals(before, state)
            assertEquals(SwitchActions(), actions)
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
    fun notFoundOnTopicStaysAndWaits() {
        val (state, actions) = decide(DeviceRegistrationOutcome.NotFound)
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertEquals(now, state.lastRegisteredAt)
        assertEquals("fp", state.fingerprint)
        assertEquals(SwitchActions(), actions)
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
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(retry = true, retryAfterMillis = 60_000L), actions)
    }

    // More than 100 topics

    @Test
    fun overLimitOnTopicStaysOnTopicEvenIfServerWantsDevice() {
        val (state, actions) = decide(registered(wants = DeviceDelivery.DEVICE), overLimit = true)
        assertEquals(DeviceDelivery.TOPIC, state.delivery)
        assertEquals(SwitchActions(), actions)
    }

    @Test
    fun overLimitOnDeviceGoesBackToTopic() {
        val (_, actions) = decide(registered(wants = DeviceDelivery.DEVICE), state = onDevice(), overLimit = true)
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    @Test
    fun overLimitBeatsAlwaysDevice() {
        val (_, actions) = decide(registered(wants = DeviceDelivery.DEVICE), alwaysDevice = true, overLimit = true)
        assertEquals(SwitchActions(), actions)
    }

    // Always use device delivery (experimental setting)

    @Test
    fun alwaysDeviceSwitchesWhateverTheServerSays() {
        val (_, step1) = decide(registered(wants = DeviceDelivery.TOPIC), alwaysDevice = true)
        assertEquals(SwitchActions(report = DeviceDelivery.DEVICE), step1)
        val (state, step2) = decide(registered(wants = DeviceDelivery.TOPIC), reported = DeviceDelivery.DEVICE, alwaysDevice = true)
        assertEquals(DeviceDelivery.DEVICE, state.delivery)
        assertEquals(SwitchActions(unsubscribeFcmTopics = true, pollAllLater = true), step2)
        val (_, stays) = decide(registered(id = "d_x", wants = DeviceDelivery.TOPIC), state = onDevice(), alwaysDevice = true)
        assertEquals(SwitchActions(), stays)
    }

    @Test
    fun alwaysDeviceOffFollowsServerAgain() {
        val (_, actions) = decide(registered(id = "d_x", wants = DeviceDelivery.TOPIC), state = onDevice(), alwaysDevice = false)
        assertEquals(SwitchActions(subscribeFcmTopics = true), actions)
    }

    // Delete

    @Test
    fun deleteSuccessForgetsDevice() {
        val before = onDevice()
        listOf(DeviceRegistrationOutcome.Deleted, DeviceRegistrationOutcome.NotFound).forEach { outcome ->
            val (state, actions) = DeviceRegistrar.decideAfterDelete(outcome, before, "fp", now)
            assertNull(state.id)
            assertEquals("fp", state.fingerprint)
            assertEquals(DeviceDelivery.DEVICE, state.delivery)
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

    private fun request(
        topics: List<String> = listOf("alerts"),
        fid: String = "fid1",
        id: String? = null,
        delivery: DeviceDelivery = DeviceDelivery.TOPIC
    ): DeviceRegistrationRequest {
        return DeviceRegistrar.makeRequest(
            subscriptions = topics.map { DeviceSubscription(APP_BASE_URL, it, upAppId = null) },
            appBaseUrl = APP_BASE_URL,
            id = id,
            fid = fid,
            version = "1.26.0",
            delivery = delivery
        )
    }

    private fun registered(id: String = "d_new", wants: DeviceDelivery): DeviceRegistrationOutcome {
        return DeviceRegistrationOutcome.Registered(
            DeviceRegistrationResponse(
                success = true,
                id = id,
                requestedDelivery = wants,
                rejected = emptyList()
            )
        )
    }

    private fun failed(status: Int?, code: Int? = null, retryAfterMillis: Long? = null): DeviceRegistrationOutcome {
        return DeviceRegistrationOutcome.Failed(
            DeviceRegistrationError(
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
            delivery = DeviceDelivery.DEVICE,
            needsFcmUnsubscribe = needsFcmUnsubscribe
        )
    }

    private fun decide(
        outcome: DeviceRegistrationOutcome,
        state: DeviceState = DeviceState(),
        reported: DeviceDelivery? = null,
        alwaysDevice: Boolean = false,
        overLimit: Boolean = false
    ): Pair<DeviceState, SwitchActions> {
        return DeviceRegistrar.decide(outcome, state, reported ?: state.delivery, alwaysDevice, overLimit, "fp", now)
    }

    companion object {
        private const val APP_BASE_URL = "https://ntfy.sh"
        private const val SELF_HOSTED = "https://ntfy.example.com"
    }
}
