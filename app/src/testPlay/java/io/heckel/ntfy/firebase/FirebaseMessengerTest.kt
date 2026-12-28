package io.heckel.ntfy.firebase

import com.google.android.gms.tasks.TaskCompletionSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FirebaseMessengerTest {
    @Test(timeout = 10_000)
    fun callThatNeverCompletesTimesOutAsFailed() = runBlocking {
        // Without a network FCM keeps the call queued and the task open until it is back online
        val neverCompletes = TaskCompletionSource<Void>().task
        assertFalse(FirebaseMessenger.await(neverCompletes, "Subscribing to topic test", timeoutMillis = 100))
    }
}
