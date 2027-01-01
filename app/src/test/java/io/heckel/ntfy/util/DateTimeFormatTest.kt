package io.heckel.ntfy.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.heckel.ntfy.db.Repository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DateTimeFormatTest {
    private val timestamp = 1700000000L // 2023-11-14 22:13:20 UTC
    private val systemTimeZone = TimeZone.getDefault()
    private lateinit var context: Context
    private lateinit var repository: Repository

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        context = ApplicationProvider.getApplicationContext()
        repository = Repository.getInstance(context)
    }

    @After
    fun tearDown() {
        repository.setDateTimeFormat(Repository.DATETIME_FORMAT_LOCALE)
        TimeZone.setDefault(systemTimeZone)
    }

    @Test
    fun localeFormatIsTheDefault() {
        val date = Date(timestamp * 1000)
        assertEquals(Repository.DATETIME_FORMAT_LOCALE, repository.getDateTimeFormat())
        assertEquals(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(date), formatDateShort(context, timestamp))
        assertEquals(DateFormat.getDateInstance(DateFormat.SHORT).format(date), formatDate(context, timestamp))
        assertEquals(DateFormat.getTimeInstance(DateFormat.SHORT).format(date), formatTime(context, timestamp))
    }

    @Test
    fun iso8601Format() {
        repository.setDateTimeFormat(Repository.DATETIME_FORMAT_ISO8601)
        assertEquals("2023-11-14 22:13", formatDateShort(context, timestamp))
        assertEquals("2023-11-14", formatDate(context, timestamp))
        assertEquals("22:13", formatTime(context, timestamp))
    }
}
