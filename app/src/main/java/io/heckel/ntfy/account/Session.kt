package io.heckel.ntfy.account

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.heckel.ntfy.db.AccountSource
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User

/**
 * The ntfy account this phone is logged in to, if any: who, the token, and what was synced last.
 * Not part of ntfy's settings export (see Backuper), so importing a backup on another phone doesn't log it in.
 *
 * There is one account at a time. It lives on one server, but its subscription list can hold topics of any
 * server, so one login covers all topics. See AccountManager for what is done with it.
 */
class Session(private val sharedPrefs: SharedPreferences, private val cipher: TokenCipher) : AccountSource {
    private val gson = Gson()

    // Decrypting asks the Keystore, and the token is read for every request to the account's server
    @Volatile private var cachedToken: String? = null

    @Synchronized
    fun store(baseUrl: String, username: String, token: String, tokenExpires: Long) {
        sharedPrefs.edit {
            clear() // Start over: a new login needs a new first sync
            putString(PREF_BASE_URL, baseUrl)
            putString(PREF_USERNAME, username)
            putString(PREF_TOKEN, cipher.encrypt(token))
            putLong(PREF_TOKEN_EXPIRES, tokenExpires)
        }
        cachedToken = token
    }

    /**
     * Replaces the token (or just its expiry, after extending it), keeping the sync state.
     */
    @Synchronized
    fun setToken(token: String, tokenExpires: Long) {
        sharedPrefs.edit {
            putString(PREF_TOKEN, cipher.encrypt(token))
            putLong(PREF_TOKEN_EXPIRES, tokenExpires)
        }
        cachedToken = token
    }

    /**
     * Drops the token after the server rejected it (revoked, password changed, user deleted), but
     * remembers the user, so Settings can say why syncing stopped. The sync state goes too: nobody
     * knows what happened to the account meanwhile, so the next login starts with a first sync.
     */
    @Synchronized
    fun expire() {
        sharedPrefs.edit {
            remove(PREF_TOKEN)
            remove(PREF_TOKEN_EXPIRES)
            remove(PREF_SYNCED)
            remove(PREF_SYNCED_PREFS)
            remove(PREF_ACCOUNT)
            putBoolean(PREF_EXPIRED, true)
        }
        cachedToken = null
    }

    @Synchronized
    fun clear() {
        sharedPrefs.edit {
            clear()
        }
        cachedToken = null
    }

    fun loggedIn(): Boolean {
        return baseUrl() != null && username() != null && token() != null
    }

    fun baseUrl(): String? {
        return sharedPrefs.getString(PREF_BASE_URL, null)
    }

    fun username(): String? {
        return sharedPrefs.getString(PREF_USERNAME, null)
    }

    @Synchronized
    fun token(): String? {
        cachedToken?.let { return it }
        val encrypted = sharedPrefs.getString(PREF_TOKEN, null) ?: return null
        val token = cipher.decrypt(encrypted)
        if (token == null) {
            expire() // E.g. restored on another phone: the key to decrypt it stayed behind
            return null
        }
        cachedToken = token
        return token
    }

    /**
     * When the token expires on the server (Unix seconds), unless it is extended before, see AccountManager.
     */
    fun tokenExpires(): Long {
        return sharedPrefs.getLong(PREF_TOKEN_EXPIRES, 0)
    }

    fun expired(): Boolean {
        return sharedPrefs.getBoolean(PREF_EXPIRED, false)
    }

    /**
     * The subscriptions (and display names) as of the last sync, or null if this login never synced.
     */
    fun synced(): Map<SyncKey, String?>? {
        val json = sharedPrefs.getString(PREF_SYNCED, null) ?: return null
        val entries: List<SyncedEntry> = gson.fromJson(json, object : TypeToken<List<SyncedEntry>>() {}.type)
        return entries.associate { SyncKey(it.baseUrl, it.topic) to it.displayName }
    }

    fun setSynced(synced: Map<SyncKey, String?>) {
        val entries = synced.map { (key, displayName) -> SyncedEntry(key.baseUrl, key.topic, displayName) }
        sharedPrefs.edit {
            putString(PREF_SYNCED, gson.toJson(entries))
        }
    }

    /**
     * The global notification settings as of the last sync, or null if this login never synced.
     */
    fun syncedPrefs(): SyncedPrefs? {
        val json = sharedPrefs.getString(PREF_SYNCED_PREFS, null) ?: return null
        return gson.fromJson(json, SyncedPrefs::class.java)
    }

    fun setSyncedPrefs(prefs: SyncedPrefs) {
        sharedPrefs.edit {
            putString(PREF_SYNCED_PREFS, gson.toJson(prefs))
        }
    }

    /**
     * The account as the server last described it (plan, usage, sync topic), to show without a network round trip.
     */
    fun account(): AccountApi.Account? {
        val json = sharedPrefs.getString(PREF_ACCOUNT, null) ?: return null
        return gson.fromJson(json, AccountApi.Account::class.java)
    }

    fun setAccount(account: AccountApi.Account) {
        sharedPrefs.edit {
            putString(PREF_ACCOUNT, gson.toJson(account.copy(subscriptions = null))) // Those are what synced() is for
        }
    }

    // Synchronized like the methods that change the session: otherwise a login to another server in the
    // middle of this could pair that server's token with this base URL, and send it to the wrong server.
    @Synchronized
    override fun user(baseUrl: String): User? {
        if (baseUrl != baseUrl()) {
            return null
        }
        val username = username() ?: return null
        val token = token() ?: return null
        return User(baseUrl, username, password = "", token = token)
    }

    override fun syncSubscription(): Subscription? {
        val baseUrl = baseUrl() ?: return null
        if (token() == null) {
            return null
        }
        val syncTopic = account()?.syncTopic?.takeIf { it.isNotEmpty() } ?: return null
        return Subscription(
            id = Repository.SYNC_SUBSCRIPTION_ID,
            baseUrl = baseUrl,
            topic = syncTopic,
            instant = true,
            mutedUntil = 0,
            minPriority = Repository.MIN_PRIORITY_USE_GLOBAL,
            autoDelete = Repository.AUTO_DELETE_USE_GLOBAL,
            insistent = Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
            lastNotificationId = null,
            icon = null,
            upAppId = null,
            upConnectorToken = null,
            displayName = null,
            dedicatedChannels = false
        )
    }

    private data class SyncedEntry(val baseUrl: String, val topic: String, val displayName: String?)

    companion object {
        private const val SHARED_PREFS_ID = "NtfySession"
        private const val PREF_BASE_URL = "BaseUrl"
        private const val PREF_USERNAME = "Username"
        private const val PREF_TOKEN = "Token"
        private const val PREF_TOKEN_EXPIRES = "TokenExpires"
        private const val PREF_EXPIRED = "Expired"
        private const val PREF_SYNCED = "Synced"
        private const val PREF_SYNCED_PREFS = "SyncedPrefs"
        private const val PREF_ACCOUNT = "Account"

        @Volatile
        private var instance: Session? = null

        fun getInstance(context: Context): Session {
            return instance ?: synchronized(this) {
                val sharedPrefs = context.applicationContext.getSharedPreferences(SHARED_PREFS_ID, Context.MODE_PRIVATE)
                val newInstance = instance ?: Session(sharedPrefs, KeystoreTokenCipher())
                instance = newInstance
                newInstance
            }
        }
    }
}
