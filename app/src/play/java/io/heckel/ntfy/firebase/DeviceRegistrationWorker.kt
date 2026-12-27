package io.heckel.ntfy.firebase

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.heckel.ntfy.util.Log

/**
 * Retries a failed device registration (see DeviceRegistrar.scheduleRetry), or registers every 12 hours in the
 * background (KEY_REFRESH, see DeviceRegistrar.scheduleRefresh), re-subscribing the FCM topics once a month. WorkManager
 * runs it once there is a network, also if the process was killed in between.
 */
class DeviceRegistrationWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    init {
        Log.init(ctx) // Init in all entrypoints
    }

    override suspend fun doWork(): Result {
        val registrar = DeviceRegistrar.getInstance(applicationContext)
        if (inputData.getBoolean(KEY_REFRESH, false)) {
            registrar.refresh()
        } else {
            registrar.retry(inputData.getInt(KEY_ATTEMPT, 0))
        }
        return Result.success()
    }

    companion object {
        const val KEY_ATTEMPT = "attempt"
        const val KEY_REFRESH = "refresh"
    }
}
