package io.heckel.ntfy.account

import android.content.Context
import androidx.core.net.toUri
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.firebase.DeviceRegistrar
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.msg.Poller
import io.heckel.ntfy.service.SubscriberServiceManager
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.topicShortUrl
import io.heckel.ntfy.work.AccountSyncWorker

/**
 * What the app does when the account or its topics change, see [AccountManager.Effects].
 */
class AccountEffects(private val context: Context) : AccountManager.Effects {
    private val repository = Repository.getInstance(context)
    private val registrar = DeviceRegistrar.getInstance(context)

    override suspend fun subscriptionAdded(subscription: Subscription) {
        registrar.maybeSubscribe(subscription)
        try {
            Poller(ApiService(context), repository).poll(subscription)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to fetch cached messages for ${topicShortUrl(subscription.baseUrl, subscription.topic)}", e)
        }
    }

    override suspend fun subscriptionRemoved(subscription: Subscription) {
        if (subscription.icon != null) {
            try {
                context.contentResolver.delete(subscription.icon.toUri(), null, null)
            } catch (_: Exception) {
                // Don't care
            }
        }
        registrar.maybeUnsubscribe(subscription)
    }

    override fun subscriptionsChanged() {
        SubscriberServiceManager.refresh(context)
    }

    override fun loggedIn(syncSubscription: Subscription?) {
        syncSubscription?.let { registrar.maybeSubscribe(it) }
        credentialsChanged()
        AccountSyncWorker.schedulePeriodic(context)
    }

    override fun loggedOut(syncSubscription: Subscription?) {
        syncSubscription?.let { registrar.maybeUnsubscribe(it) }
        credentialsChanged()
        AccountSyncWorker.cancel(context)
    }

    /**
     * The user for the account's server is now a different one: register the device again, and reconnect.
     */
    private fun credentialsChanged() {
        repository.accountChanged()
        SubscriberServiceManager.refresh(context)
    }

    companion object {
        private const val TAG = "NtfyAccountEffects"
    }
}
