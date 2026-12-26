package io.heckel.ntfy.firebase

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.heckel.ntfy.util.Log

/**
 * Retries a failed device registration (see DeviceRegistrar.scheduleRetry). WorkManager runs it after the backoff,
 * once there is a network, and also if the process was killed in between.
 */
class DeviceRegistrationWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    init {
        Log.init(ctx) // Init in all entrypoints
    }

    override suspend fun doWork(): Result {
        DeviceRegistrar.getInstance(applicationContext).retry(inputData.getInt(KEY_ATTEMPT, 0))
        return Result.success()
    }

    companion object {
        const val KEY_ATTEMPT = "attempt"
    }
}
