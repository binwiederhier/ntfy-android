package io.heckel.ntfy.firebase

import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Attachment
import io.heckel.ntfy.db.Icon
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.NotificationDispatcher
import io.heckel.ntfy.msg.NotificationParser
import io.heckel.ntfy.msg.NotificationService
import io.heckel.ntfy.service.SubscriberService
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.deriveNotificationId
import io.heckel.ntfy.util.nullIfZero
import io.heckel.ntfy.util.toPriority
import io.heckel.ntfy.util.topicShortUrl
import io.heckel.ntfy.work.AccountSyncWorker
import io.heckel.ntfy.work.PollWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class FirebaseService : FirebaseMessagingService() {
    private val repository by lazy { (application as Application).repository }
    private val dispatcher by lazy { NotificationDispatcher(this, repository) }
    private val job = SupervisorJob()
    private val messenger = FirebaseMessenger()
    private val parser = NotificationParser()

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // Init log (this is done in all entrypoints)
        Log.init(this)

        // We only process data messages
        if (remoteMessage.data.isEmpty()) {
            Log.d(TAG, "Discarding unexpected message (1): from=${remoteMessage.from}")
            return
        }

        // Dispatch event
        //
        // This logic is (partially) duplicated in
        // - Android: SubscriberService::onNotificationReceived()
        // - Android: FirebaseService::onMessageReceived()
        // - Web app: hooks.js:handleNotification()
        // - Web app: sw.js:handleMessage(), sw.js:handleMessageClear(), ...
        val data = remoteMessage.data
        if (repository.isSyncTopic(getString(R.string.app_base_url), data["topic"])) {
            // Not a notification: the ntfy account changed on another device (as a message, or as a poll request
            // if the topic is not public). Either way there is nothing to show or fetch, only to sync.
            Log.d(TAG, "Account changed, syncing: from=${remoteMessage.from}")
            AccountSyncWorker.syncSoon(this)
            return
        }
        when (data["event"]) {
            ApiService.EVENT_MESSAGE -> handleMessage(remoteMessage)
            ApiService.EVENT_MESSAGE_DELETE -> handleMessageDelete(remoteMessage)
            ApiService.EVENT_MESSAGE_CLEAR -> handleMessageClear(remoteMessage)
            ApiService.EVENT_KEEPALIVE -> handleKeepalive(remoteMessage)
            ApiService.EVENT_POLL_REQUEST -> handlePollRequest(remoteMessage)
            else -> Log.d(TAG, "Discarding unexpected message (2): from=${remoteMessage.from}, data=${data}")
        }
    }

    private fun handleKeepalive(remoteMessage: RemoteMessage) {
        Log.d(TAG, "Keepalive received, sending auto restart broadcast for foregrounds service")
        sendBroadcast(Intent(this, SubscriberService.AutoRestartReceiver::class.java)) // Restart it if necessary!
        val topic = remoteMessage.data["topic"]
        if (topic != ApiService.CONTROL_TOPIC) {
            Log.d(TAG, "Keepalive on non-control topic $topic received, subscribing to control topic ${ApiService.CONTROL_TOPIC}")
            CoroutineScope(job).launch {
                messenger.subscribe(ApiService.CONTROL_TOPIC)
            }
        }
    }

    private fun handlePollRequest(remoteMessage: RemoteMessage) {
        val baseUrl = getString(R.string.app_base_url) // Everything from Firebase comes from main service URL!
        val topic = remoteMessage.data["topic"] ?: return
        CoroutineScope(job).launch {
            // The push arrived, it just didn't carry the message
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@launch
            DeviceRegistrar.getInstance(this@FirebaseService).messageReceived(subscription, receivedVia(remoteMessage))
        }
        schedulePoll(baseUrl, topic)
    }

    private fun schedulePoll(baseUrl: String, topic: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val workName = "${PollWorker.WORK_NAME_ONCE_SINGE_PREFIX}_${baseUrl}_${topic}"
        val workManager = WorkManager.getInstance(this)
        val workRequest = OneTimeWorkRequest.Builder(PollWorker::class.java)
            .setInputData(workDataOf(
                PollWorker.INPUT_DATA_BASE_URL to baseUrl,
                PollWorker.INPUT_DATA_TOPIC to topic
            ))
            .setConstraints(constraints)
            .build()
        Log.d(TAG, "Scheduling unique poll worker for ${topicShortUrl(baseUrl, topic)} with name $workName")

        workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, workRequest)
    }

    private fun handleMessageDelete(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"] ?: return
        val topic = data["topic"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        Log.d(TAG, "Received message_delete: from=${remoteMessage.from}, id=$id, topic=$topic, sequenceId=$sequenceId")

        CoroutineScope(job).launch {
            val baseUrl = getString(R.string.app_base_url)
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@launch

            // Mark all notifications with this sequenceId as deleted
            repository.markAsDeletedBySequenceId(subscription.id, sequenceId)

            // Do not update lastNotificationId: only polls and stream reads move it

            // Cancel the Android notification (scoped by baseUrl/topic/sequenceId)
            val notificationId = deriveNotificationId(baseUrl, topic, sequenceId)
            val notifier = NotificationService(this@FirebaseService)
            notifier.cancel(notificationId)
        }
    }

    private fun handleMessageClear(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"] ?: return
        val topic = data["topic"] ?: return
        val sequenceId = data["sequence_id"] ?: return
        Log.d(TAG, "Received message_clear: from=${remoteMessage.from}, id=$id, topic=$topic, sequenceId=$sequenceId")

        CoroutineScope(job).launch {
            val baseUrl = getString(R.string.app_base_url)
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@launch

            // Mark all notifications with this sequenceId as read
            repository.markAsReadBySequenceId(subscription.id, sequenceId)

            // Do not update lastNotificationId: only polls and stream reads move it

            // Cancel the Android notification (scoped by baseUrl/topic/sequenceId)
            val notificationId = deriveNotificationId(baseUrl, topic, sequenceId)
            val notifier = NotificationService(this@FirebaseService)
            notifier.cancel(notificationId)
        }
    }

    private fun handleMessage(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val id = data["id"]
        val timestamp = data["time"]?.toLongOrNull()
        val topic = data["topic"]
        val title = data["title"]
        val message = data["message"]
        val priority = data["priority"]?.toIntOrNull()
        val tags = data["tags"]
        val click = data["click"]
        val iconUrl = data["icon"]
        val actions = data["actions"] // JSON array as string, sigh ...
        val contentType = data["content_type"]
        val encoding = data["encoding"]
        val attachmentName = data["attachment_name"] ?: "attachment.bin"
        val attachmentType = data["attachment_type"]
        val attachmentSize = data["attachment_size"]?.toLongOrNull()?.nullIfZero()
        val attachmentExpires = data["attachment_expires"]?.toLongOrNull()?.nullIfZero()
        val attachmentUrl = data["attachment_url"]
        val sequenceId = data["sequence_id"]
        val truncated = (data["truncated"] ?: "") == "1"
        if (id == null || topic == null || message == null || timestamp == null) {
            Log.d(TAG, "Discarding unexpected message: from=${remoteMessage.from}, fcmprio=${remoteMessage.priority}, fcmprio_orig=${remoteMessage.originalPriority}, data=${data}")
            return
        }
        Log.d(TAG, "Received message: from=${remoteMessage.from}, fcmprio=${remoteMessage.priority}, fcmprio_orig=${remoteMessage.originalPriority}, data=${data}")

        CoroutineScope(job).launch {
            val baseUrl = getString(R.string.app_base_url) // Everything from Firebase comes from main service URL!

            // Check if notification was truncated (Firebase messages are capped at ~4KB). If so, discard
            // this copy and fetch the full message instead: via the already-open instant-delivery connection,
            // or, if that's not enabled, by scheduling a one-off poll against the plain HTTP API (which is not
            // subject to Firebase's size limit). Never keep the truncated copy, since addNotification() would
            // then permanently block the untruncated version from being stored under the same ID.
            val subscription = repository.getSubscription(baseUrl, topic) ?: return@launch

            // Counted even if truncated or already there (e.g. via instant delivery), since only the FCM path matters
            DeviceRegistrar.getInstance(this@FirebaseService).messageReceived(subscription, receivedVia(remoteMessage))
            if (truncated) {
                if (subscription.instant) {
                    Log.d(TAG, "Discarding truncated message that did/will arrive via instant delivery: from=${remoteMessage.from}, fcmprio=${remoteMessage.priority}, fcmprio_orig=${remoteMessage.originalPriority}, data=${data}")
                } else {
                    Log.d(TAG, "Discarding truncated message and scheduling poll to fetch full message: from=${remoteMessage.from}, fcmprio=${remoteMessage.priority}, fcmprio_orig=${remoteMessage.originalPriority}, data=${data}")
                    schedulePoll(baseUrl, topic)
                }
                return@launch
            }

            // Add notification
            val attachment = if (attachmentUrl != null) {
                Attachment(
                    name = attachmentName,
                    type = attachmentType,
                    size = attachmentSize,
                    expires = attachmentExpires,
                    url = attachmentUrl,
                )
            } else null
            val icon: Icon? = if (iconUrl != null && iconUrl != "") Icon(url = iconUrl) else null
            val actualSequenceId = sequenceId ?: id
            val notification = Notification(
                id = id,
                subscriptionId = subscription.id,
                timestamp = timestamp,
                sequenceId = actualSequenceId,
                title = title ?: "",
                message = message,
                contentType = contentType ?: "",
                encoding = encoding ?: "",
                priority = toPriority(priority),
                tags = tags ?: "",
                click = click ?: "",
                icon = icon,
                actions = parser.parseActions(actions),
                attachment = attachment,
                notificationId = deriveNotificationId(baseUrl, topic, actualSequenceId),
                deleted = false,
                event = ApiService.EVENT_MESSAGE
            )

            val added = repository.addNotification(notification)
            if (added) {
                Log.d(TAG, "Dispatching notification: from=${remoteMessage.from}, fcmprio=${remoteMessage.priority}, fcmprio_orig=${remoteMessage.originalPriority}, data=${data}")
                dispatcher.dispatch(subscription, notification)
            }
        }
    }

    // Topic messages come "from" /topics/<topic>, messages to the FID from the sender ID
    private fun receivedVia(remoteMessage: RemoteMessage): ReceivedVia {
        return if (remoteMessage.from?.startsWith("/topics/") == true) ReceivedVia.TOPIC else ReceivedVia.DEVICE
    }

    override fun onRegistered(installationId: String) {
        // Called with the Firebase installation ID (FID), since installation IDs are enabled in the manifest:
        // after FirebaseMessenger.register() and whenever the FID changes
        DeviceRegistrar.getInstance(this).fidReceived(installationId)
    }

    override fun onDestroy() {
        super.onDestroy()
        job.cancel()
    }

    companion object {
        private const val TAG = "NtfyFirebase"
    }
}
