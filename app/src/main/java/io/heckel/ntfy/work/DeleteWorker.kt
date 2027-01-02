package io.heckel.ntfy.work

import android.content.Context
import androidx.core.content.FileProvider
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.db.ATTACHMENT_PROGRESS_DELETED
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.msg.DownloadIconWorker
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.maybeFileStat
import io.heckel.ntfy.util.topicShortUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import androidx.core.net.toUri

/**
 * Deletes notifications marked for deletion and attachments for deleted notifications.
 */
class DeleteWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    // IMPORTANT:
    //   Every time the worker is changed, the periodic work has to be REPLACEd.
    //   This is facilitated in the MainActivity using the VERSION below.

    init {
        Log.init(ctx) // Init in all entrypoints
    }

    override suspend fun doWork(): Result {
        return withContext(Dispatchers.IO) {
            // Run "expired icons" and "expired attachments" before notifications,
            // so we will also catch manually deleted notifications
            try {
                deleteExpiredIcons()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete expired icons", e)
            }
            try {
                deleteExpiredAttachments()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete expired attachments", e)
            }
            try {
                deleteExpiredNotifications()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete expired notifications", e)
            }
            return@withContext Result.success()
        }
    }

    private fun deleteExpiredAttachments() {
        Log.d(TAG, "Deleting attachments for deleted notifications")
        val resolver = applicationContext.contentResolver
        val repository = Repository.getInstance(applicationContext)
        val notifications = repository.getDeletedNotificationsWithAttachments()
        notifications.forEach { notification ->
            try {
                val attachment = notification.attachment ?: return
                val contentUri = (attachment.contentUri ?: return).toUri()
                Log.d(TAG, "Deleting attachment for notification ${notification.id}: ${attachment.contentUri} (${attachment.name})")
                val deleted = resolver.delete(contentUri, null, null) > 0
                if (!deleted) {
                    Log.w(TAG, "Unable to delete attachment for notification ${notification.id}")
                }
                val newAttachment = attachment.copy(
                    contentUri = null,
                    progress = ATTACHMENT_PROGRESS_DELETED
                )
                val newNotification = notification.copy(attachment = newAttachment)
                repository.updateNotification(newNotification)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete attachment for notification: ${e.message}", e)
            }
        }
    }

    private fun deleteExpiredIcons() {
        Log.d(TAG, "Deleting icons for deleted notifications")
        val repository = Repository.getInstance(applicationContext)
        val activeIconUris = repository.getActiveIconUris()
        val activeIconFilenames = activeIconUris
            .mapNotNull { maybeFileStat(applicationContext, it)?.filename }
            .toSet()
        val iconDir = File(applicationContext.cacheDir, DownloadIconWorker.ICON_CACHE_DIR)
        val allIconFilenames = iconDir.listFiles()?.map{ file -> file.name }.orEmpty()
        val filenamesToDelete = allIconFilenames.minus(activeIconFilenames)
        filenamesToDelete.forEach { filename ->
            try {
                val file = File(iconDir, filename)
                if (file.lastModified() > System.currentTimeMillis() - ICON_MIN_AGE_MILLIS) {
                    return@forEach // May still be downloading, and not yet linked to its notification
                }
                val deleted = file.delete()
                if (!deleted) {
                    Log.w(TAG, "Unable to delete icon: $filename")
                }
                val uri = FileProvider.getUriForFile(applicationContext,
                    DownloadIconWorker.FILE_PROVIDER_AUTHORITY, file).toString()
                repository.clearIconUri(uri)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete icon: ${e.message}", e)
            }
        }
    }

    private suspend fun deleteExpiredNotifications() {
        Log.d(TAG, "Deleting expired notifications")
        val repository = Repository.getInstance(applicationContext)
        val subscriptions = repository.getSubscriptions()
        subscriptions.forEach { subscription ->
            val logId = topicShortUrl(subscription.baseUrl, subscription.topic)
            val deleteAfterSeconds = if (subscription.autoDelete == Repository.AUTO_DELETE_USE_GLOBAL) {
                repository.getAutoDeleteSeconds()
            } else {
                subscription.autoDelete
            }
            if (deleteAfterSeconds == Repository.AUTO_DELETE_NEVER) {
                Log.d(TAG, "[$logId] Not deleting any notifications; global setting set to NEVER")
                return@forEach
            }

            // Mark as deleted
            val markDeletedOlderThanTimestamp = (System.currentTimeMillis()/1000) - deleteAfterSeconds
            Log.d(TAG, "[$logId] Marking notifications older than $markDeletedOlderThanTimestamp as deleted")
            repository.markAsDeletedIfOlderThan(subscription.id, markDeletedOlderThanTimestamp)

            // Hard delete
            val deleteOlderThanTimestamp = (System.currentTimeMillis()/1000) - HARD_DELETE_AFTER_SECONDS
            Log.d(TAG, "[$logId] Hard deleting notifications older than $markDeletedOlderThanTimestamp")
            repository.removeNotificationsIfOlderThan(subscription.id, deleteOlderThanTimestamp)
        }
    }

    companion object {
        const val VERSION = BuildConfig.VERSION_CODE
        const val TAG = "NtfyDeleteWorker"
        const val WORK_NAME_PERIODIC_ALL = "NtfyDeleteWorkerPeriodic" // Do not change
        const val WORK_NAME_ONCE = "NtfyDeleteWorkerOnce"

        private const val ONE_DAY_SECONDS = 24 * 60 * 60L
        const val HARD_DELETE_AFTER_SECONDS = 4 * 30 * ONE_DAY_SECONDS // 4 months
        private const val ICON_MIN_AGE_MILLIS = 60 * 60 * 1000L // 1 hour

        /**
         * Runs the worker once, right away. The periodic worker only runs every few hours (and Android
         * may delay it further), so this is used when the app is opened and when the setting changes.
         * REPLACE (not KEEP), so a run that already read the old setting is restarted with the new one.
         */
        fun runOnce(context: Context) {
            Log.d(TAG, "Enqueuing work to delete expired notifications now")
            val work = OneTimeWorkRequestBuilder<DeleteWorker>()
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_ONCE, ExistingWorkPolicy.REPLACE, work)
        }
    }
}
