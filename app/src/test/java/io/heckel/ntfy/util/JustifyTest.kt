package io.heckel.ntfy.util

import android.content.Context
import android.text.Layout
import android.text.util.Linkify
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import me.saket.bettermovementmethod.BetterLinkMovementMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Real text measurement and line breaking
class JustifyTest {
    private val width = 300
    private val textView = TextView(ApplicationProvider.getApplicationContext<Context>()).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 24f)
    }

    @Test
    fun justifiedLinesFillTheWidth() {
        bind("The backup finished at 02:14 and copied 18,204 files in 37 minutes. Three files were skipped.", justified = true)
        val layout = textView.layout
        assertTrue(layout.lineCount > 2)
        for (line in 0 until layout.lineCount - 1) { // The last line is never justified
            assertEquals(width.toFloat(), layout.getLineMax(line), 1f)
        }
    }

    @Test
    fun messageWithLinkIsNotJustifiedAndStaysClickable() {
        bind("A new release is available, see https://ntfy.sh for the details of all the changes in it.", justified = true)
        assertEquals(Layout.JUSTIFICATION_MODE_NONE, textView.justificationMode)
        assertEquals(BetterLinkMovementMethod.getInstance(), textView.movementMethod)
    }

    @Test
    fun reusedViewIsNoLongerJustified() {
        bind("First message", justified = true)
        bind("Second message", justified = false)
        assertEquals(Layout.JUSTIFICATION_MODE_NONE, textView.justificationMode)
        assertEquals(BetterLinkMovementMethod.getInstance(), textView.movementMethod)
    }

    // The same steps as DetailAdapter
    private fun bind(message: String, justified: Boolean) {
        textView.autoLinkMask = Linkify.WEB_URLS
        textView.text = message
        textView.movementMethod = BetterLinkMovementMethod.getInstance()
        setJustified(textView, justified)
        textView.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
    }
}
