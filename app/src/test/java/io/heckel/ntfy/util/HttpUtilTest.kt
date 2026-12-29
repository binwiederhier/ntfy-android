package io.heckel.ntfy.util

import io.heckel.ntfy.db.CustomHeader
import io.heckel.ntfy.db.User
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpUtilTest {
    @Test
    fun requestBuilder_userWithPassword_sendsBasic() {
        val request = HttpUtil.requestBuilder("https://ntfy.example.com/mytopic", User("https://ntfy.example.com", "sam", "sam-pass")).build()
        assertEquals("Basic c2FtOnNhbS1wYXNz", request.header("Authorization"))
    }

    @Test
    fun requestBuilder_userWithToken_sendsBearer() {
        val user = User("https://ntfy.example.com", "sam", "", token = "tk_abc")
        val request = HttpUtil.requestBuilder("https://ntfy.example.com/mytopic", user).build()
        assertEquals("Bearer tk_abc", request.header("Authorization"))
    }

    @Test
    fun requestBuilder_noUser_sendsNoAuthorization() {
        val headers = listOf(CustomHeader("https://ntfy.example.com", "X-Proxy", "1"))
        val request = HttpUtil.requestBuilder("https://ntfy.example.com/mytopic", null, headers).build()
        assertNull(request.header("Authorization"))
        assertEquals("1", request.header("X-Proxy"))
    }
}
