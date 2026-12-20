package io.heckel.ntfy.msg

import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Serializes notification event ingestion (message, message_clear, message_delete) across all
 * delivery paths (SubscriberService, FirebaseService, Poller) in strict FIFO arrival order.
 *
 * Without a single serialized consumer, concurrent bursts for the same sequence_id can interleave
 * DB updates and notification shade display/cancel calls, leaving duplicate rows or uncleared
 * popups.
 */
class NotificationEventProcessor(
    private val applyNotification: suspend (Notification) -> Boolean,
    private val dispatchNotification: (Subscription, Notification) -> Unit,
    scope: CoroutineScope
) {
    constructor(
        repository: Repository,
        dispatcher: NotificationDispatcher,
        scope: CoroutineScope
    ) : this(repository::applyNotification, dispatcher::dispatch, scope)

    private data class QueuedEvent(
        val block: suspend () -> Unit,
        val deferred: CompletableDeferred<Unit>? = null,
        val onFinally: (() -> Unit)? = null
    )

    private val channel = Channel<QueuedEvent>(Channel.UNLIMITED)

    init {
        scope.launch {
            try {
                for (event in channel) {
                    try {
                        event.block()
                        event.deferred?.complete(Unit)
                    } catch (e: CancellationException) {
                        event.deferred?.cancel(e)
                        currentCoroutineContext().ensureActive()
                    } catch (t: Throwable) {
                        if (event.deferred != null) {
                            event.deferred.completeExceptionally(t)
                        } else {
                            Log.w(TAG, "Error processing notification event: ${t.message}", t)
                        }
                    } finally {
                        event.onFinally?.invoke()
                    }
                }
            } finally {
                channel.close()
                while (true) {
                    val remaining = channel.tryReceive().getOrNull() ?: break
                    remaining.deferred?.cancel()
                    remaining.onFinally?.invoke()
                }
            }
        }
    }

    /**
     * Enqueues a notification event for strict FIFO processing without blocking the caller.
     * [onFinally] is guaranteed to run after processing completes, fails, or if the queue is closed.
     */
    fun enqueue(subscription: Subscription, notification: Notification, onFinally: (() -> Unit)? = null) {
        val result = channel.trySend(
            QueuedEvent(
                block = { handleNotification(subscription, notification) },
                onFinally = onFinally
            )
        )
        if (result.isFailure) {
            onFinally?.invoke()
        }
    }

    /**
     * Enqueues a notification event on the same FIFO queue and suspends until it finishes.
     * Used by FirebaseService so FCM holds its wake lock until DB persistence and dispatch finish.
     */
    suspend fun process(subscription: Subscription, notification: Notification) {
        val deferred = CompletableDeferred<Unit>()
        val result = channel.trySend(
            QueuedEvent(
                block = { handleNotification(subscription, notification) },
                deferred = deferred
            )
        )
        if (result.isFailure) {
            throw IllegalStateException("NotificationEventProcessor channel is closed")
        }
        deferred.await()
    }

    /**
     * Runs [block] on the same FIFO queue so batch operations (such as polling) cannot interleave
     * with live notification events.
     */
    suspend fun <T> serialized(block: suspend () -> T): T {
        val deferred = CompletableDeferred<T>()
        val result = channel.trySend(
            QueuedEvent(
                block = {
                    try {
                        deferred.complete(block())
                    } catch (e: CancellationException) {
                        deferred.cancel(e)
                        currentCoroutineContext().ensureActive()
                    } catch (t: Throwable) {
                        deferred.completeExceptionally(t)
                    }
                }
            )
        )
        if (result.isFailure) {
            throw IllegalStateException("NotificationEventProcessor channel is closed")
        }
        return deferred.await()
    }

    private suspend fun handleNotification(subscription: Subscription, notification: Notification) {
        val applied = applyNotification(notification)
        if (applied) {
            dispatchNotification(subscription, notification)
        }
    }

    companion object {
        private const val TAG = "NtfyEventProcessor"
    }
}
