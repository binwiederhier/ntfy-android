package io.heckel.ntfy.service

import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowService

/**
 * Tests that the service answers every start with startForeground(). Android crashes the app with
 * ForegroundServiceDidNotStartInTimeException if a Context.startForegroundService() call is not followed
 * by Service.startForeground(), and that applies to every call that finds the service outside of the
 * foreground, not only to the call that creates it (see binwiederhier/ntfy#1520).
 *
 * Most starts in these tests have a null intent, as in a restart by the system. The device is offline, so that the
 * service opens no connections (and doesn't need the database).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SubscriberServiceTest {
    private lateinit var service: SubscriberService
    private lateinit var shadow: ShadowService

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).setDefaultNetworkActive(false)
        service = Robolectric.buildService(SubscriberService::class.java).create().get()
        shadow = shadowOf(service)
    }

    @Test
    fun startEntersForeground() {
        service.onStartCommand(null, 0, 1)

        assertTrue(shadow.isLastForegroundNotificationAttached)
        assertFalse(shadow.isStoppedBySelf)
    }

    @Test
    fun startReentersForegroundAfterAndroidDemotedTheService() {
        service.onStartCommand(null, 0, 1)

        // Android takes the service of a background restricted app out of the foreground when the app
        // leaves the screen; the service keeps running
        service.stopForeground(Service.STOP_FOREGROUND_DETACH)
        assertFalse(shadow.isLastForegroundNotificationAttached)

        service.onStartCommand(null, 0, 2)

        assertTrue(shadow.isLastForegroundNotificationAttached)
        assertFalse(shadow.isStoppedBySelf)
    }

    @Test
    fun startStopsOnlyItselfIfForegroundIsNotAllowed() {
        shadow.setThrowInStartForeground(ForegroundServiceStartNotAllowedException("not allowed"))

        val result = service.onStartCommand(null, 0, 7)

        // stopSelf(startId) and not stopSelf(): a start that arrives in the meantime must not be stopped with it
        assertEquals(7, shadow.stopSelfId)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun startKeepsRunningIfReenteringForegroundIsNotAllowed() {
        service.onStartCommand(null, 0, 1)
        service.stopForeground(Service.STOP_FOREGROUND_DETACH) // Demoted by Android, see above
        shadow.setThrowInStartForeground(ForegroundServiceStartNotAllowedException("not allowed"))

        val result = service.onStartCommand(null, 0, 2)

        assertFalse(shadow.isStoppedBySelf)
        assertEquals(Service.START_STICKY, result)
    }

    @Test
    fun restartBySystemStartsTheService() {
        // Android restarts the sticky service with a null intent after it killed the process (task removed on some
        // OEM Android versions, the backup agent after a full backup). Before, the service then stayed in the
        // foreground without any connections (ntfy#1829).
        assertNull(ShadowPowerManager.getLatestWakeLock())

        service.onStartCommand(null, 0, 1)

        assertNotNull(ShadowPowerManager.getLatestWakeLock()) // Created by startService(), which opens the connections
    }

    @Test
    fun taskRemovedSchedulesAStart() {
        service.onTaskRemoved(Intent())

        val alarm = shadowOf(service.getSystemService(Context.ALARM_SERVICE) as AlarmManager).peekNextScheduledAlarm()
        assertNotNull(alarm)
        assertEquals(SubscriberService.Action.START.name, shadowOf(alarm!!.operation).savedIntent.action)
    }
}
