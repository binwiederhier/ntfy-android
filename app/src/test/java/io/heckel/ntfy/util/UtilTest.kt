package io.heckel.ntfy.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UtilTest {
    @Test
    fun mimeTypeForSavedFile_usesTypeOfExtension() {
        assertEquals("application/pdf", mimeTypeForSavedFile("document.pdf", "application/octet-stream"))
        assertEquals("application/pdf", mimeTypeForSavedFile("document.pdf", null))
        assertEquals("text/plain", mimeTypeForSavedFile("notes.txt", "text/plain; charset=utf-8"))
        assertEquals("image/jpeg", mimeTypeForSavedFile("Photo.JPG", "image/jpeg"))
    }

    @Test
    fun mimeTypeForSavedFile_unknownExtension() {
        assertEquals("application/octet-stream", mimeTypeForSavedFile("backup.unknownext", "text/plain; charset=utf-8"))
    }

    @Test
    fun mimeTypeForSavedFile_noExtension() {
        assertEquals("text/plain", mimeTypeForSavedFile("README", "text/plain"))
        assertEquals("text/plain", mimeTypeForSavedFile(".bashrc", "text/plain"))
        assertEquals("text/plain", mimeTypeForSavedFile("file.", "text/plain"))
        assertNull(mimeTypeForSavedFile("README", null))
    }
}
