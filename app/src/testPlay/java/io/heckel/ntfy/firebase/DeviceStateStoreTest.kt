package io.heckel.ntfy.firebase

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class) // android.util.AtomicFile
@Config(sdk = [34], application = android.app.Application::class)
class DeviceStateStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun missingFileIsDefaultState() {
        assertEquals(DeviceState(), DeviceStateStore(File(folder.root, "device.json")).load())
    }

    @Test
    fun stateSurvivesRoundTrip() {
        val file = File(folder.root, "device.json")
        val state = DeviceState(
            id = "d_x",
            delivery = Delivery.DEVICE,
            needsFcmUnsubscribe = true,
            lastRegisteredAt = 1_800_000_000_000L,
            fingerprint = "fp",
            fid = "fid1",
            received = listOf(ReceivedHour(hour = 500_000, topic = 1, device = 2)),
            fcmResubscribedAt = 1_799_000_000_000L
        )
        DeviceStateStore(file).save(state)
        assertEquals(state, DeviceStateStore(file).load())
    }

    @Test
    fun corruptFileIsDefaultState() {
        val file = File(folder.root, "device.json")
        file.writeText("{not json")
        assertEquals(DeviceState(), DeviceStateStore(file).load())
    }
}
