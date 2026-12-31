package com.lightchat.app.ui.chat

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.lightchat.app.R
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Measure the production view tree without connecting to a model or starting a chat. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class Rc17ToolbarTest {
    private val actions = listOf(R.id.chat_menu_button, R.id.chat_new_button, R.id.chat_settings_button)

    private fun toolbar(widthDp: Int, font: Float = 1f, night: Boolean = false,
                        insetDp: Int = 0, longText: Boolean = false): ViewGroup {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply {
            screenWidthDp = widthDp
            fontScale = font
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        }
        val context = ContextThemeWrapper(app.createConfigurationContext(config), R.style.Theme_LightChat)
        val root = LayoutInflater.from(context).inflate(R.layout.activity_main, null)
        val bar = root.findViewById<ViewGroup>(R.id.chat_top_bar)
        bar.findViewById<TextView>(R.id.chat_title).text =
            if (longText) "这是一个很长的对话标题".repeat(10) else "LightChat"
        bar.findViewById<TextView>(R.id.chat_model_name).text =
            if (longText) "example-extended-model-".repeat(10) else "deepseek-flash"
        // Reproduce the status inset applied by MainActivity, independent of the simulated window.
        val density = context.resources.displayMetrics.density
        bar.setPadding(bar.paddingLeft, bar.paddingTop + (density * insetDp).roundToInt(),
            bar.paddingRight, bar.paddingBottom)
        bar.measure(View.MeasureSpec.makeMeasureSpec((density * widthDp).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
        return bar
    }

    private fun ViewGroup.bounds(id: Int): Rect {
        val view = findViewById<View>(id)
        assertEquals(View.VISIBLE, view.visibility)
        return Rect(0, 0, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }
    }

    private fun checkGeometry(bar: ViewGroup) {
        val target = (48 * bar.resources.displayMetrics.density).roundToInt()
        val area = Rect(0, bar.paddingTop, bar.width, bar.height - bar.paddingBottom)
        val hits = (actions + R.id.chat_model_picker).map { bar.bounds(it) }
        for ((index, hit) in hits.withIndex()) {
            assertTrue("Target too small: $hit", hit.width() >= target && hit.height() >= target)
            assertTrue("Outside toolbar: $hit in $area", area.contains(hit))
            for (other in hits.take(index)) assertFalse("Overlapping targets: $hit and $other", Rect.intersects(hit, other))
        }
        val gap = hits[2].left - hits[1].right
        assertTrue("New chat and settings must be visibly separated", gap >= (2 * bar.resources.displayMetrics.density).roundToInt())
        val title = bar.bounds(R.id.chat_title)
        val model = bar.bounds(R.id.chat_model_name)
        for (line in listOf(title, model)) {
            assertEquals("Misaligned $line", area.exactCenterX(), line.exactCenterX(), 1f)
            assertTrue(hits.last().contains(line))
        }
        assertTrue(title.bottom <= model.top)
        for (id in listOf(R.id.chat_title, R.id.chat_model_name)) {
            val label = bar.findViewById<TextView>(id)
            assertEquals(Gravity.CENTER_HORIZONTAL, label.gravity and Gravity.HORIZONTAL_GRAVITY_MASK)
            assertEquals(1, label.lineCount)
        }
    }

    @Test fun compactScreenKeepsDistinctTouchTargets() = checkGeometry(toolbar(320))
    @Test fun typicalPhoneCentersBothLinesDespiteUnequalActionCounts() = checkGeometry(toolbar(360))
    @Test fun widePhoneInDarkModeKeepsBothLinesCentered() = checkGeometry(toolbar(430, night = true))

    @Test fun longNamesAtLargeFontEllipsizeIndependently() {
        val bar = toolbar(320, font = 1.3f, longText = true, night = true)
        checkGeometry(bar)
        for (id in listOf(R.id.chat_title, R.id.chat_model_name)) {
            val label = bar.findViewById<TextView>(id)
            assertEquals(TextUtils.TruncateAt.END, label.ellipsize)
            assertTrue(label.layout.getEllipsisCount(0) > 0)
            assertTrue(label.height >= label.layout.height)
        }
    }

    @Test fun statusBarInsetMovesTheWholeToolbarWithoutCompressingIt() {
        val plain = toolbar(360)
        val inset = toolbar(360, insetDp = 32)
        val shift = (32 * plain.resources.displayMetrics.density).roundToInt()
        checkGeometry(inset)
        assertEquals(plain.height + shift, inset.height)
        for (id in actions + listOf(R.id.chat_title, R.id.chat_model_name, R.id.chat_model_picker)) {
            assertEquals(plain.bounds(id).apply { offset(0, shift) }, inset.bounds(id))
        }
    }

    @Test fun actionsKeepAccessibleNamesAndTransparentBoundedPressFeedback() {
        for (night in listOf(false, true)) {
            val bar = toolbar(360, night = night)
            val backgrounds = mutableSetOf<Drawable>()
            for (id in actions) {
                val button = bar.findViewById<View>(id)
                assertFalse(button.contentDescription.isNullOrBlank())
                val bg = requireNotNull(button.background)
                assertTrue(backgrounds.add(bg))
                val ripple = if (bg is InsetDrawable) bg.drawable else bg
                assertTrue(ripple is RippleDrawable && ripple.numberOfLayers > 0)
                val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
                try {
                    bg.setBounds(0, 0, button.width, button.height)
                    bg.draw(Canvas(bitmap))
                    assertEquals(0, bitmap.getPixel(button.width / 2, button.height / 2))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }
}
