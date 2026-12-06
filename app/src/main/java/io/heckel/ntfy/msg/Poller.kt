package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.Log

/**
 * Polls the server for notifications and updates the repository.
 * Groups notifications by sequenceId and only keeps the latest for each sequence.
 * Deletes sequences where the latest notification is marked as deleted.
 */
class Poller(
    private val api: ApiService,
    private val repository: Repository,
    private val eventProcessor: NotificationEventProcessor? = null
) {
    /**
     * Polls for notifications and updates the repository.
     * Returns the list of new notifications that were added.
     *
     * @param subscription The subscription to poll
     * @param onEventApplied Optional callback invoked (under the event serialization lock) for each
     *                       applied event (new message, message_clear, or message_delete)
     */
    suspend fun poll(
        subscription: Subscription,
        onEventApplied: ((Notification) -> Unit)? = null
    ): List<Notification> {
        val notifications = api.poll(subscription)
        return if (eventProcessor != null) {
            eventProcessor.serialized {
                processNotifications(notifications, onEventApplied)
            }
        } else {
            processNotifications(notifications, onEventApplied)
        }
    }

    /**
     * Processes a list of notifications: groups by sequenceId, applies clear/delete events,
     * and adds only non-deleted latest notifications.
     * Returns the list of notifications that were added.
     */
    private suspend fun processNotifications(
        notifications: List<Notification>,
        onEventApplied: ((Notification) -> Unit)? = null
    ): List<Notification> {
        return applyPolledNotifications(notifications, repository::applyNotification, onEventApplied)
    }

    companion object {
        private const val TAG = "NtfyPoller"

        /**
         * Groups polled notifications by sequenceId (falling back to id) and keeps only the latest
         * event per sequence. Ties on 1-second timestamps break in favor of the later element in
         * stream order so same-second updates, message_clear, and message_delete are not dropped.
         * Surviving events are returned in chronological/stream order.
         */
        internal fun latestNotificationsBySequenceId(notifications: List<Notification>): List<Notification> {
            return notifications
                .withIndex()
                .groupBy { (_, notification) -> notification.sequenceId.ifEmpty { notification.id } }
                .values
                .map { indexed ->
                    indexed.reduce { latest, candidate ->
                        if (candidate.value.timestamp >= latest.value.timestamp) candidate else latest
                    }
                }
                .sortedWith(compareBy<IndexedValue<Notification>> { it.value.timestamp }.thenBy { it.index })
                .map { it.value }
        }

        internal suspend fun applyPolledNotifications(
            notifications: List<Notification>,
            applyNotification: suspend (Notification) -> Boolean,
            onEventApplied: ((Notification) -> Unit)? = null
        ): List<Notification> {
            val latestBySequenceId = latestNotificationsBySequenceId(notifications)
            val addedNotifications = mutableListOf<Notification>()
            latestBySequenceId.forEach { notification ->
                val sequenceId = notification.sequenceId.ifEmpty { notification.id }
                when (notification.event) {
                    ApiService.EVENT_MESSAGE_DELETE -> Log.d(TAG, "Deleting notifications with sequenceId $sequenceId")
                    ApiService.EVENT_MESSAGE_CLEAR -> Log.d(TAG, "Marking notifications as read with sequenceId $sequenceId")
                }
                if (applyNotification(notification)) {
                    if (notification.event == ApiService.EVENT_MESSAGE) {
                        addedNotifications.add(notification)
                    }
                    onEventApplied?.invoke(notification)
                }
            }
            return addedNotifications
        }
    }
}
