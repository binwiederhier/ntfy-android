package io.heckel.ntfy.account

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.db.Repository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SessionTest {
    private lateinit var context: Context
    private lateinit var cipher: FakeTokenCipher
    private lateinit var session: Session

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs().edit().clear().commit()
        cipher = FakeTokenCipher()
        session = Session(prefs(), cipher)
    }

    @Test
    fun loggedOutByDefault() {
        assertFalse(session.loggedIn())
        assertFalse(session.expired())
        assertNull(session.token())
        assertNull(session.user(BASE_URL))
        assertNull(session.syncSubscription())
    }

    @Test
    fun store_logsIn_andSurvivesRestart() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        val restarted = Session(prefs(), cipher)
        assertTrue(restarted.loggedIn())
        assertEquals(BASE_URL, restarted.baseUrl())
        assertEquals("sam", restarted.username())
        assertEquals("tk_abc", restarted.token())
        assertEquals(1000L, restarted.tokenExpires())
    }

    @Test
    fun token_isNotStoredInPlainText() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        prefs().all.values.forEach { value ->
            assertFalse("token found in plain text: $value", value.toString().contains("tk_abc"))
        }
    }

    @Test
    fun token_thatCannotBeDecrypted_expiresTheSession() {
        // E.g. the app data was restored on another phone, without the Keystore key
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        cipher.broken = true
        val restored = Session(prefs(), cipher)
        assertNull(restored.token())
        assertFalse(restored.loggedIn())
        assertTrue(restored.expired())
        assertEquals("sam", restored.username())
    }

    @Test
    fun user_isTheAccountOnItsServerOnly() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        val user = session.user(BASE_URL)
        assertEquals("sam", user?.username)
        assertEquals("tk_abc", user?.token)
        assertEquals("", user?.password) // The password is never stored
        assertNull(session.user("https://other.example.com"))
    }

    @Test
    fun expire_dropsTokenAndSyncState_butKeepsWhoItWas() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        session.setSynced(mapOf(SyncKey(BASE_URL, "mytopic") to "My topic"))
        session.setSyncedPrefs(SyncedPrefs(minPriority = 3, deleteAfter = 86400))
        session.setAccount(AccountApi.Account(username = "sam", syncTopic = "st_abc"))
        session.expire()
        assertFalse(session.loggedIn())
        assertTrue(session.expired())
        assertNull(session.token())
        assertNull(session.user(BASE_URL))
        assertNull(session.synced())
        assertNull(session.syncedPrefs())
        assertNull(session.syncSubscription())
        assertEquals("sam", session.username())
        assertEquals(BASE_URL, session.baseUrl())
    }

    @Test
    fun store_startsOver() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        session.setSynced(mapOf(SyncKey(BASE_URL, "mytopic") to null))
        session.expire()
        session.store(BASE_URL, "jane", "tk_def", tokenExpires = 2000)
        assertTrue(session.loggedIn())
        assertFalse(session.expired())
        assertNull(session.synced()) // A new login needs a new first sync
        assertEquals("tk_def", session.token())
    }

    @Test
    fun clear_forgetsEverything() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        session.clear()
        assertFalse(session.loggedIn())
        assertFalse(session.expired())
        assertNull(session.username())
        assertTrue(prefs().all.isEmpty())
    }

    @Test
    fun synced_roundTrips() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        assertNull(session.synced())
        assertNull(session.syncedPrefs())
        val synced = mapOf(SyncKey(BASE_URL, "a") to "Topic A", SyncKey("https://other.example.com", "b") to null)
        session.setSynced(synced)
        session.setSyncedPrefs(SyncedPrefs(minPriority = null, deleteAfter = 0))
        val restarted = Session(prefs(), cipher)
        assertEquals(synced, restarted.synced())
        assertEquals(SyncedPrefs(minPriority = null, deleteAfter = 0), restarted.syncedPrefs())
    }

    @Test
    fun setToken_replacesTokenOnly() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        session.setSynced(mapOf(SyncKey(BASE_URL, "a") to null))
        session.setToken("tk_new", tokenExpires = 5000)
        assertEquals("tk_new", Session(prefs(), cipher).token())
        assertEquals(5000L, session.tokenExpires())
        assertEquals(mapOf<SyncKey, String?>(SyncKey(BASE_URL, "a") to null), session.synced())
    }

    @Test
    fun syncSubscription_isTheAccountsSyncTopic() {
        session.store(BASE_URL, "sam", "tk_abc", tokenExpires = 1000)
        assertNull(session.syncSubscription()) // Not known before the account was fetched
        session.setAccount(AccountApi.Account(username = "sam", syncTopic = "st_abc"))
        val subscription = Session(prefs(), cipher).syncSubscription()
        assertEquals(Repository.SYNC_SUBSCRIPTION_ID, subscription?.id)
        assertEquals(BASE_URL, subscription?.baseUrl)
        assertEquals("st_abc", subscription?.topic)
        assertNotEquals(true, subscription?.id?.let { it > 0 }) // Never collides with a real subscription
    }

    private fun prefs() = context.getSharedPreferences("SessionTest", Context.MODE_PRIVATE)

    companion object {
        private const val BASE_URL = "https://ntfy.example.com"
    }
}

/** Reversible stand-in for the Keystore, which plain JVM tests don't have. */
class FakeTokenCipher : TokenCipher {
    var broken = false

    override fun encrypt(plain: String): String {
        return plain.reversed()
    }

    override fun decrypt(encrypted: String): String? {
        return if (broken) null else encrypted.reversed()
    }
}
