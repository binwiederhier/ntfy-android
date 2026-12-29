package io.heckel.ntfy.account

import android.content.Context
import android.os.Build
import io.heckel.ntfy.BuildConfig
import io.heckel.ntfy.R
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.randomSubscriptionId
import io.heckel.ntfy.util.topicShortUrl
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date

/**
 * Logs this phone in to and out of an ntfy account, and syncs its subscriptions (topics and their
 * display names) and global notification settings with the account. UnifiedPush subscriptions are
 * never synced, since they belong to other apps on this phone.
 *
 * While logged in, the account is also the user for its server (see Repository.getUser): requests there
 * carry the account's token, and the password is never stored.
 *
 * The design, incl. what a port to iOS needs, is in the plan "261229-android-account-sync.md".
 */
class AccountManager(
    private val repository: Repository,
    private val session: Session,
    private val api: AccountApi,
    private val effects: Effects,
    private val deviceName: String,
    private val instantByDefault: (baseUrl: String) -> Boolean, // Whether a topic added from the account uses instant delivery
    private val now: () -> Long = { System.currentTimeMillis() / 1000 } // Unix seconds
) {
    private val syncMutex = Mutex() // One sync or session change at a time (worker, UI)

    /**
     * What the rest of the app has to do when the account or its topics change. Separate from the
     * logic here, so that logic can be tested without services, workers and Firebase.
     */
    interface Effects {
        /** A topic was added from the account: start delivery and fetch what is cached. */
        suspend fun subscriptionAdded(subscription: Subscription)

        /** A topic was removed because the account no longer has it (or on logout): stop delivery, clean up. */
        suspend fun subscriptionRemoved(subscription: Subscription)

        /** Topics were added or removed: the instant delivery connections need a refresh. */
        fun subscriptionsChanged()

        /** Logged in (or the sync topic changed): credentials for the account's server changed, start syncing. */
        fun loggedIn(syncSubscription: Subscription?)

        /** Logged out, or the server rejected the token: credentials changed, stop syncing. */
        fun loggedOut(syncSubscription: Subscription?)
    }

    sealed class SyncResult {
        object Done : SyncResult()
        data class NeedsFirstSyncChoice(val phoneOnly: Int, val accountOnly: Int) : SyncResult() // Topics that differ, see FirstSyncMode
        object NotLoggedIn : SyncResult()
        object Expired : SyncResult() // The server rejected the token
    }

    fun loggedIn(): Boolean {
        return session.loggedIn()
    }

    fun expired(): Boolean {
        return session.expired()
    }

    fun username(): String? {
        return session.username()
    }

    fun baseUrl(): String? {
        return session.baseUrl()
    }

    /**
     * The account as of the last sync (plan, usage, reserved topics), or null if logged out.
     */
    fun account(): AccountApi.Account? {
        return if (session.loggedIn()) session.account() else null
    }

    suspend fun serverConfig(baseUrl: String): AccountApi.ServerConfig? {
        return api.config(baseUrl)
    }

    /**
     * Logs in by creating a token for this device. The token expires on its own if the phone stops
     * syncing (lost, app removed); every sync extends it, see [maybeExtendToken].
     */
    suspend fun login(baseUrl: String, username: String, password: String) {
        val token = api.createToken(baseUrl, username, password, tokenLabel(), now() + TOKEN_LIFETIME_SECONDS)
        val account = try {
            api.account(baseUrl, token.token)
        } catch (e: Exception) {
            revokeToken(baseUrl, token.token)
            throw e
        }
        syncMutex.withLock {
            // The server knows the user by one name, even if they typed something else (e.g. an email address)
            session.store(baseUrl, account.username ?: username, token.token, token.expires)
            session.setAccount(account)
        }
        Log.d(TAG, "Logged in as ${session.username()} at $baseUrl")
        effects.loggedIn(session.syncSubscription())
    }

    suspend fun signup(baseUrl: String, username: String, password: String, acceptTerms: Boolean) {
        api.createAccount(baseUrl, username, password, acceptTerms)
        Log.d(TAG, "Signed up as $username at $baseUrl")
        login(baseUrl, username, password)
    }

    /**
     * Logs out and revokes the token. The topics stay on the phone and just stop syncing, unless
     * [removeTopics] is set: then the ones that were synced with the account are removed.
     */
    suspend fun logout(removeTopics: Boolean = false) {
        val baseUrl = session.baseUrl()
        val token = session.token()
        val syncSubscription = session.syncSubscription()
        var removed = 0
        syncMutex.withLock {
            if (removeTopics) {
                val synced = session.synced()?.keys ?: emptySet()
                repository.getSubscriptions()
                    .filter { it.upAppId == null && synced.contains(SyncKey(it.baseUrl, it.topic)) }
                    .forEach {
                        removeLocal(it)
                        removed++
                    }
            }
            session.clear()
        }
        effects.loggedOut(syncSubscription)
        if (removed > 0) {
            effects.subscriptionsChanged()
        }
        if (baseUrl != null && token != null) {
            revokeToken(baseUrl, token)
        }
        Log.d(TAG, "Logged out")
    }

    /**
     * Changes the account's password, and swaps this phone's token for a new one, in case the server
     * drops tokens along with the old password.
     */
    suspend fun changePassword(password: String, newPassword: String) {
        val baseUrl = session.baseUrl() ?: throw IllegalStateException("Not logged in")
        val username = session.username() ?: throw IllegalStateException("Not logged in")
        // Not while a sync runs: it would still use the old token, and take its rejection for a revoked login
        syncMutex.withLock {
            val oldToken = session.token() ?: throw IllegalStateException("Not logged in")
            api.changePassword(baseUrl, oldToken, password, newPassword)
            Log.d(TAG, "Changed password of $username at $baseUrl")
            try {
                val token = api.createToken(baseUrl, username, newPassword, tokenLabel(), now() + TOKEN_LIFETIME_SECONDS)
                session.setToken(token.token, token.expires)
                revokeToken(baseUrl, oldToken)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to replace token after changing the password, keeping the old one", e)
            }
        }
    }

    /**
     * Syncs subscriptions and settings in both directions. On the first sync after logging in, [firstSyncMode]
     * says how to reconcile the phone and the account; without it, the sync stops with
     * [SyncResult.NeedsFirstSyncChoice] if there is anything to decide.
     *
     * Remote changes that fail (e.g. offline) are retried on the next sync. If the account cannot be read at
     * all, the error is thrown and nothing changes. A rejected token ends the session ([SyncResult.Expired]):
     * there is nothing to retry until the user logs in again.
     */
    suspend fun sync(firstSyncMode: FirstSyncMode? = null): SyncResult {
        return syncMutex.withLock {
            val baseUrl = session.baseUrl()
            val token = session.token()
            if (baseUrl == null || token == null) {
                return@withLock SyncResult.NotLoggedIn
            }
            try {
                syncNoLock(baseUrl, token, firstSyncMode)
            } catch (_: AccountApi.UnauthorizedException) {
                Log.w(TAG, "Token for ${session.username()} at $baseUrl was rejected, stopping sync")
                val syncSubscription = session.syncSubscription()
                session.expire()
                effects.loggedOut(syncSubscription)
                SyncResult.Expired
            }
        }
    }

    private suspend fun syncNoLock(baseUrl: String, token: String, firstSyncMode: FirstSyncMode?): SyncResult {
        // Fetch the account, and remember it for the account screen
        val account = api.account(baseUrl, token)
        val oldSyncTopic = session.syncSubscription()?.topic
        session.setAccount(account)
        if (session.syncSubscription()?.topic != oldSyncTopic) {
            effects.loggedIn(session.syncSubscription())
        }

        // Gather both sides. A topic that a UnifiedPush app uses on this phone is left alone on both.
        val allLocalSubscriptions = repository.getSubscriptions()
        val unifiedPushKeys = allLocalSubscriptions
            .filter { it.upAppId != null }
            .map { SyncKey(it.baseUrl, it.topic) }
            .toSet()
        val localSubscriptions = allLocalSubscriptions
            .filter { it.upAppId == null }
            .associateBy { SyncKey(it.baseUrl, it.topic) }
        val local = localSubscriptions.mapValues { it.value.displayName }
        val remote = (account.subscriptions ?: emptyList())
            .associate { SyncKey(it.baseUrl, it.topic) to it.displayName }
            .filterKeys { !unifiedPushKeys.contains(it) }
        val synced = session.synced()
        if (synced == null && firstSyncMode == null && SyncPlanner.needsFirstSyncChoice(local.keys, remote.keys)) {
            return SyncResult.NeedsFirstSyncChoice(
                phoneOnly = (local.keys - remote.keys).size,
                accountOnly = (remote.keys - local.keys).size
            )
        }

        // Sync
        syncSubscriptions(baseUrl, token, localSubscriptions, local, remote, synced, firstSyncMode ?: FirstSyncMode.MERGE)
        syncPrefs(baseUrl, token, account, firstSyncMode ?: FirstSyncMode.MERGE)
        maybeExtendToken(baseUrl, token)
        return SyncResult.Done
    }

    private suspend fun syncSubscriptions(
        baseUrl: String,
        token: String,
        localSubscriptions: Map<SyncKey, Subscription>,
        local: Map<SyncKey, String?>,
        remote: Map<SyncKey, String?>,
        synced: Map<SyncKey, String?>?,
        firstSyncMode: FirstSyncMode
    ) {
        val plan = SyncPlanner.plan(local, remote, synced, firstSyncMode)
        if (plan.isEmpty()) {
            session.setSynced(plan.synced)
            return
        }
        Log.d(TAG, "Syncing: ${plan.addLocal.size}/${plan.removeLocal.size}/${plan.renameLocal.size} local and " +
                "${plan.addRemote.size}/${plan.removeRemote.size}/${plan.renameRemote.size} remote adds/removes/renames")

        // Apply remote changes first; failures are remembered and retried next time
        val failed = mutableSetOf<SyncKey>()
        plan.addRemote.forEach { (key, displayName) ->
            tryRemote(key, failed) {
                api.addSubscription(baseUrl, token, AccountApi.RemoteSubscription(key.baseUrl, key.topic, displayName))
            }
        }
        plan.renameRemote.forEach { (key, displayName) ->
            tryRemote(key, failed) {
                api.updateSubscription(baseUrl, token, AccountApi.RemoteSubscription(key.baseUrl, key.topic, displayName))
            }
        }
        plan.removeRemote.forEach { key ->
            tryRemote(key, failed) {
                api.deleteSubscription(baseUrl, token, key.baseUrl, key.topic)
            }
        }

        // Apply local changes
        plan.addLocal.forEach { (key, displayName) ->
            addLocal(key, displayName)
        }
        plan.renameLocal.forEach { (key, displayName) ->
            // Read again: the user may have changed the topic (e.g. muted it) since this sync started
            repository.getSubscription(key.baseUrl, key.topic)?.let { repository.updateSubscription(it.copy(displayName = displayName)) }
        }
        plan.removeLocal.forEach { key ->
            localSubscriptions[key]?.let { removeLocal(it) }
        }
        if (plan.addLocal.isNotEmpty() || plan.removeLocal.isNotEmpty()) {
            effects.subscriptionsChanged()
        }
        session.setSynced(plan.syncedAfter(failed))
    }

    private suspend fun syncPrefs(baseUrl: String, token: String, account: AccountApi.Account, firstSyncMode: FirstSyncMode) {
        val local = SyncedPrefs(
            minPriority = repository.getMinPriority(),
            deleteAfter = repository.getAutoDeleteSeconds()
        )
        val remote = SyncedPrefs(
            minPriority = account.notification?.minPriority?.takeIf { it in MIN_PRIORITY_RANGE }, // Ignore what this app cannot apply
            deleteAfter = account.notification?.deleteAfter?.takeIf { it >= 0 }
        )
        val plan = PrefsPlanner.plan(local, remote, session.syncedPrefs(), firstSyncMode)
        if (plan.isEmpty()) {
            session.setSyncedPrefs(plan.synced)
            return
        }
        Log.d(TAG, "Syncing settings: local ${plan.setLocal}, remote ${plan.setRemote}")
        var pushFailed = false
        if (!plan.setRemote.isEmpty()) {
            try {
                api.updateSettings(baseUrl, token, plan.setRemote)
            } catch (e: AccountApi.UnauthorizedException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Unable to sync settings to account, will retry", e)
                pushFailed = true
            }
        }
        plan.setLocal.minPriority?.let { repository.setMinPriority(it) }
        plan.setLocal.deleteAfter?.let { repository.setAutoDeleteSeconds(it) }
        session.setSyncedPrefs(if (pushFailed) plan.syncedAfterFailedPush() else plan.synced)
    }

    /**
     * Pushes the token's expiry out again once a third of its lifetime has passed. A phone that syncs (at least
     * hourly, while it is online) never gets logged out, while the token of a phone that is gone expires on its own.
     */
    private suspend fun maybeExtendToken(baseUrl: String, token: String) {
        val expires = session.tokenExpires()
        if (expires == 0L || expires - now() >= TOKEN_EXTEND_BELOW_SECONDS) {
            return // Never expires, or still fresh
        }
        try {
            val extended = api.extendToken(baseUrl, token, now() + TOKEN_LIFETIME_SECONDS)
            session.setToken(token, extended.expires)
            Log.d(TAG, "Extended token until ${Date(extended.expires * 1000)}")
        } catch (e: AccountApi.UnauthorizedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to extend token, will retry", e)
        }
    }

    private suspend fun tryRemote(key: SyncKey, failed: MutableSet<SyncKey>, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: AccountApi.UnauthorizedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to sync ${topicShortUrl(key.baseUrl, key.topic)} to account, will retry", e)
            failed.add(key)
        }
    }

    /**
     * Subscribes like a deep link does (see DetailActivity): instant delivery for other servers,
     * Firebase for ntfy.sh, and fetches cached messages.
     */
    private suspend fun addLocal(key: SyncKey, displayName: String?) {
        if (repository.getSubscription(key.baseUrl, key.topic) != null) {
            return // Already there
        }
        Log.d(TAG, "Adding subscription ${topicShortUrl(key.baseUrl, key.topic)} from account")
        val subscription = Subscription(
            id = randomSubscriptionId(),
            baseUrl = key.baseUrl,
            topic = key.topic,
            instant = instantByDefault(key.baseUrl),
            dedicatedChannels = false,
            mutedUntil = 0,
            minPriority = Repository.MIN_PRIORITY_USE_GLOBAL,
            autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
            insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
            lastNotificationId = null,
            icon = null,
            upAppId = null,
            upConnectorToken = null,
            displayName = displayName,
            totalCount = 0,
            newCount = 0,
            lastActive = now()
        )
        repository.addSubscription(subscription)
        effects.subscriptionAdded(subscription)
    }

    /**
     * Unsubscribes like deleting a topic in the app does (see SubscriptionsViewModel.remove).
     */
    private suspend fun removeLocal(subscription: Subscription) {
        Log.d(TAG, "Removing subscription ${topicShortUrl(subscription.baseUrl, subscription.topic)}, removed from account")
        repository.removeSubscription(subscription)
        effects.subscriptionRemoved(subscription)
    }

    private suspend fun revokeToken(baseUrl: String, token: String) {
        try {
            api.deleteToken(baseUrl, token)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to revoke token, ignoring; it expires on its own", e)
        }
    }

    private fun tokenLabel(): String {
        return "ntfy Android ($deviceName)"
    }

    companion object {
        private const val TAG = "NtfyAccountManager"
        private const val ONE_DAY_SECONDS = 24 * 60 * 60L
        private const val TOKEN_LIFETIME_SECONDS = 90 * ONE_DAY_SECONDS
        private const val TOKEN_EXTEND_BELOW_SECONDS = 60 * ONE_DAY_SECONDS
        private val MIN_PRIORITY_RANGE = 1..5

        @Volatile
        private var instance: AccountManager? = null

        fun getInstance(context: Context): AccountManager {
            return instance ?: synchronized(this) {
                val appContext = context.applicationContext
                val appBaseUrl = appContext.getString(R.string.app_base_url)
                val newInstance = instance ?: AccountManager(
                    repository = Repository.getInstance(appContext),
                    session = Session.getInstance(appContext),
                    api = AccountApi.create(appContext),
                    effects = AccountEffects(appContext),
                    deviceName = Build.MODEL ?: "Android",
                    instantByDefault = { baseUrl -> baseUrl != appBaseUrl || !BuildConfig.FIREBASE_AVAILABLE }
                )
                instance = newInstance
                newInstance
            }
        }
    }
}
