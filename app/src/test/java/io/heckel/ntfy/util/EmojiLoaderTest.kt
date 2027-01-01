package io.heckel.ntfy.util

import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiLoaderTest {
    @Test
    fun loadEmojisWithoutStreamReturnsNoEmojis() {
        // Class.getResourceAsStream() sometimes returns null on Android; that must not crash the app
        assertTrue(EmojiLoader.loadEmojis(null).isEmpty())
    }
}
