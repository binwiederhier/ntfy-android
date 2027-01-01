package io.heckel.ntfy.util

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.util.Base64
import io.heckel.ntfy.msg.DownloadAttachmentWorker
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UtilTest {
    @Test
    fun readBitmapFromUriOrNull_missingFileReturnsNull() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val missingUri = "content://io.heckel.ntfy.provider/subscription_icons/does-not-exist.png"
        assertNull(missingUri.readBitmapFromUriOrNull(context))
    }

    @Test
    fun readBitmapFromUriOrNull_existingImageReturnsBitmap() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.filesDir, SUBSCRIPTION_ICONS)
        dir.mkdirs()
        val file = File(dir, "restored.png")
        // Minimal 1x1 PNG
        val png = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==",
            Base64.DEFAULT
        )
        file.writeBytes(png)
        val uri = FileProvider.getUriForFile(context, DownloadAttachmentWorker.FILE_PROVIDER_AUTHORITY, file)
        assertNotNull(uri.toString().readBitmapFromUriOrNull(context))
    }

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
