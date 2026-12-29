package io.heckel.ntfy.account

import io.heckel.ntfy.db.CustomHeader
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class AccountApiTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var api: AccountApi
    private var customHeaders = listOf<CustomHeader>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
        api = AccountApi(object : AccountApi.Transport {
            override suspend fun client(baseUrl: String) = OkHttpClient()
            override suspend fun customHeaders(baseUrl: String) = customHeaders
        })
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun createToken_sendsBasicAuthLabelAndExpiry() = runBlocking {
        enqueue(200, """{"token":"tk_abc","label":"ntfy Android (Pixel)","expires":1700000000}""")
        val token = api.createToken(baseUrl, "sam", "sam-pass", label = "ntfy Android (Pixel)", expires = 1700000000)
        assertEquals("tk_abc", token.token)
        assertEquals(1700000000L, token.expires)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/account/token", request.url.encodedPath)
        assertEquals("Basic c2FtOnNhbS1wYXNz", request.headers["Authorization"])
        assertEquals("""{"label":"ntfy Android (Pixel)","expires":1700000000}""", request.body?.utf8())
    }

    @Test
    fun createToken_wrongPassword_isUnauthorized() = runBlocking {
        enqueue(401, """{"code":40101,"http":401,"error":"unauthorized","link":"https://ntfy.sh/docs/publish/#authentication"}""")
        try {
            api.createToken(baseUrl, "sam", "wrong", label = "x", expires = 1)
            fail("expected UnauthorizedException")
        } catch (_: AccountApi.UnauthorizedException) {
            // Expected
        }
    }

    @Test
    fun unauthorized_onlyForNtfysOwn401() = runBlocking {
        // A proxy, a captive portal or a ban page must not log the phone out
        enqueue(401, "<html>Login to the hotel Wi-Fi</html>")
        enqueue(403, """{"code":40301,"http":403,"error":"forbidden"}""")
        enqueue(500, "")
        repeat(3) {
            try {
                api.account(baseUrl, "tk_abc")
                fail("expected ApiException")
            } catch (e: AccountApi.UnauthorizedException) {
                fail("must not be treated as a rejected token: $e")
            } catch (_: AccountApi.ApiException) {
                // Expected
            }
        }
    }

    @Test
    fun account_thatIsNotAnAccount_isRejected() = runBlocking {
        // E.g. a proxy answering 200 with its own JSON: must not be read as an account without topics
        enqueue(200, "{}")
        enqueue(200, """{"status":"ok"}""")
        repeat(2) {
            try {
                api.account(baseUrl, "tk_abc")
                fail("expected ApiException")
            } catch (e: AccountApi.UnauthorizedException) {
                fail("not a rejected token")
            } catch (_: AccountApi.ApiException) {
                // Expected
            }
        }
    }

    @Test
    fun apiException_carriesNtfysError() = runBlocking {
        enqueue(409, """{"code":40901,"http":409,"error":"conflict: user already exists"}""")
        try {
            api.createAccount(baseUrl, "sam", "sam-pass", acceptTerms = true)
            fail("expected ApiException")
        } catch (e: AccountApi.ApiException) {
            assertEquals(409, e.status)
            assertEquals(40901, e.code)
            assertEquals("conflict: user already exists", e.error)
        }
    }

    @Test
    fun account_parsesWhatTheAppUses() = runBlocking {
        enqueue(200, """
            {"username":"sam","role":"user","sync_topic":"st_abc",
             "notification":{"min_priority":4,"delete_after":604800,"sound":"ding"},
             "subscriptions":[{"base_url":"https://ntfy.sh","topic":"a","display_name":"Topic A"},{"base_url":"https://other.example.com","topic":"b"}],
             "reservations":[{"topic":"a","everyone":"deny-all"}],
             "tier":{"code":"pro","name":"Pro"},
             "limits":{"basis":"tier","messages":5000,"emails":50,"calls":10,"reservations":5,"attachment_total_size":1000000,"attachment_file_size":500000},
             "stats":{"messages":12,"messages_remaining":4988,"emails":1,"emails_remaining":49,"calls":0,"calls_remaining":10,"reservations":1,"reservations_remaining":4,"attachment_total_size":100,"attachment_total_size_remaining":999900},
             "billing":{"customer":true,"subscription":true,"status":"active"},
             "some_future_field":{"x":1}}
        """)
        val account = api.account(baseUrl, "tk_abc")
        assertEquals("sam", account.username)
        assertEquals("st_abc", account.syncTopic)
        assertEquals(4, account.notification?.minPriority)
        assertEquals(604800L, account.notification?.deleteAfter)
        assertEquals(listOf(
            AccountApi.RemoteSubscription("https://ntfy.sh", "a", "Topic A"),
            AccountApi.RemoteSubscription("https://other.example.com", "b", null)
        ), account.subscriptions)
        assertEquals("deny-all", account.reservations?.first()?.everyone)
        assertEquals("Pro", account.tier?.name)
        assertEquals(5000L, account.limits?.messages)
        assertEquals(12L, account.stats?.messages)
        assertEquals(999900L, account.stats?.attachmentTotalSizeRemaining)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/account", request.url.encodedPath)
        assertEquals("Bearer tk_abc", request.headers["Authorization"])
    }

    @Test
    fun account_minimal() = runBlocking {
        enqueue(200, """{"username":"sam"}""")
        val account = api.account(baseUrl, "tk_abc")
        assertNull(account.syncTopic)
        assertNull(account.subscriptions)
        assertNull(account.notification)
    }

    @Test
    fun extendToken_patchesExpiry() = runBlocking {
        enqueue(200, """{"token":"tk_abc","expires":1800000000}""")
        val token = api.extendToken(baseUrl, "tk_abc", expires = 1800000000)
        assertEquals(1800000000L, token.expires)
        val request = server.takeRequest()
        assertEquals("PATCH", request.method)
        assertEquals("/v1/account/token", request.url.encodedPath)
        assertEquals("Bearer tk_abc", request.headers["Authorization"])
        assertEquals("""{"token":"tk_abc","expires":1800000000}""", request.body?.utf8())
    }

    @Test
    fun deleteToken_deletesItself() = runBlocking {
        enqueue(200, """{"success":true}""")
        api.deleteToken(baseUrl, "tk_abc")
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/v1/account/token", request.url.encodedPath)
        assertEquals("Bearer tk_abc", request.headers["Authorization"])
    }

    @Test
    fun addSubscription_postsIt_andTreatsConflictAsDone() = runBlocking {
        enqueue(200, """{"base_url":"https://ntfy.sh","topic":"a","display_name":"Topic A"}""")
        enqueue(409, """{"code":40903,"http":409,"error":"conflict: topic subscription already exists"}""")
        val subscription = AccountApi.RemoteSubscription("https://ntfy.sh", "a", "Topic A")
        api.addSubscription(baseUrl, "tk_abc", subscription)
        api.addSubscription(baseUrl, "tk_abc", subscription) // Already there: fine
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/account/subscription", request.url.encodedPath)
        assertEquals("""{"base_url":"https://ntfy.sh","topic":"a","display_name":"Topic A"}""", request.body?.utf8())
    }

    @Test
    fun updateSubscription_canClearTheDisplayName() = runBlocking {
        enqueue(200, """{"base_url":"https://ntfy.sh","topic":"a"}""")
        api.updateSubscription(baseUrl, "tk_abc", AccountApi.RemoteSubscription("https://ntfy.sh", "a", null))
        val request = server.takeRequest()
        assertEquals("PATCH", request.method)
        assertEquals("/v1/account/subscription", request.url.encodedPath)
        assertEquals("""{"base_url":"https://ntfy.sh","topic":"a","display_name":null}""", request.body?.utf8())
    }

    @Test
    fun deleteSubscription_namesItInHeaders() = runBlocking {
        enqueue(200, """{"success":true}""")
        api.deleteSubscription(baseUrl, "tk_abc", "https://other.example.com", "b")
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/v1/account/subscription", request.url.encodedPath)
        assertEquals("https://other.example.com", request.headers["X-BaseURL"])
        assertEquals("b", request.headers["X-Topic"])
    }

    @Test
    fun updateSettings_sendsOnlyWhatChanged() = runBlocking {
        enqueue(200, """{"success":true}""")
        enqueue(200, """{"success":true}""")
        api.updateSettings(baseUrl, "tk_abc", SyncedPrefs(minPriority = 4, deleteAfter = null))
        api.updateSettings(baseUrl, "tk_abc", SyncedPrefs(minPriority = null, deleteAfter = 0))
        val first = server.takeRequest()
        assertEquals("PATCH", first.method)
        assertEquals("/v1/account/settings", first.url.encodedPath)
        assertEquals("""{"notification":{"min_priority":4}}""", first.body?.utf8())
        assertEquals("""{"notification":{"delete_after":0}}""", server.takeRequest().body?.utf8())
    }

    @Test
    fun changePassword_sendsBoth() = runBlocking {
        enqueue(200, """{"success":true}""")
        api.changePassword(baseUrl, "tk_abc", "old-pass", "new-pass")
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/account/password", request.url.encodedPath)
        assertEquals("""{"password":"old-pass","new_password":"new-pass"}""", request.body?.utf8())
    }

    @Test
    fun createAccount_isAnonymous() = runBlocking {
        enqueue(200, """{"success":true}""")
        api.createAccount(baseUrl, "sam", "sam-pass", acceptTerms = true)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/account", request.url.encodedPath)
        assertNull(request.headers["Authorization"])
        assertEquals("""{"username":"sam","password":"sam-pass","accept_terms":true}""", request.body?.utf8())
    }

    @Test
    fun config_tellsWhatTheServerOffers() = runBlocking {
        enqueue(200, """{"base_url":"https://ntfy.example.com","enable_login":true,"enable_signup":true,"enable_payments":false,"enable_reservations":true,"terms_url":"https://ntfy.example.com/terms"}""")
        val config = api.config(baseUrl)
        assertTrue(config!!.enableSignup)
        assertFalse(config.enablePayments)
        assertEquals("https://ntfy.example.com/terms", config.termsUrl)
        assertEquals("/v1/config", server.takeRequest().url.encodedPath)
    }

    @Test
    fun config_olderServer_isUnknown() = runBlocking {
        enqueue(404, """{"code":40401,"http":404,"error":"page not found"}""")
        assertNull(api.config(baseUrl))
    }

    @Test
    fun customHeaders_areSent_butNeverTheirAuthorization() = runBlocking {
        customHeaders = listOf(
            CustomHeader(baseUrl, "X-Proxy-Secret", "letmein"),
            CustomHeader(baseUrl, "authorization", "Basic b3RoZXI6b3RoZXI=")
        )
        enqueue(200, """{"username":"sam"}""")
        api.account(baseUrl, "tk_abc")
        val request = server.takeRequest()
        assertEquals("letmein", request.headers["X-Proxy-Secret"])
        assertEquals(listOf("Bearer tk_abc"), request.headers.values("Authorization"))
    }

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse.Builder().code(code).body(body.trimIndent()).build())
    }
}
