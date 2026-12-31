package io.heckel.ntfy.msg

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationParserTest {
    @Test
    fun parseCutsLongMessages() {
        // Self-hosted servers allow messages up to 5 MB. Longer than a few hundred KB, they crash the
        // broadcast and the message list (ntfy#2424), so they're cut when they arrive.
        val json = """{"id":"a","time":1000,"event":"message","topic":"mytopic","message":"${"a".repeat(1_000_000)}"}"""
        val notification = NotificationParser().parse(json)!!
        assertEquals(NotificationParser.MESSAGE_MAX_LENGTH, notification.message.length)
    }

    @Test
    fun parseKeepsShortMessages() {
        val json = """{"id":"a","time":1000,"event":"message","topic":"mytopic","message":"${"a".repeat(5000)}"}"""
        assertEquals(5000, NotificationParser().parse(json)!!.message.length)
    }
}
