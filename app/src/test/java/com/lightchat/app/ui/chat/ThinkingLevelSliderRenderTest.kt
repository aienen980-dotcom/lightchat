package com.lightchat.app.ui.chat

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.lightchat.app.R
import com.lightchat.app.model.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class ThinkingLevelSliderRenderTest {

    private val outDir = File("build/renders").apply { mkdirs() }

    private fun contextFor(night: Boolean): android.content.Context {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return app.createConfigurationContext(config)
    }

    private fun render(
        name: String,
        level: ThinkingLevel,
        widthDp: Int,
        night: Boolean,
        supported: Boolean = true,
    ): ThinkingLevelSlider {
        val context = contextFor(night)
        val slider = ThinkingLevelSlider(context).apply {
            this.level = level
            this.supported = supported
        }
        val density = context.resources.displayMetrics.density
        val width = (widthDp * density).toInt()
        slider.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        slider.layout(0, 0, slider.measuredWidth, slider.measuredHeight)
        assertTrue("slider should measure", slider.measuredWidth > 0 && slider.measuredHeight > 0)
        val bitmap = Bitmap.createBitmap(slider.measuredWidth, slider.measuredHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(context.getColor(R.color.lc_chat_card))
        slider.draw(canvas)
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return slider
    }

    @Test
    fun rendersAllLevelsLightAndDarkAndNarrowWidth() {
        for (level in listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.POWER)) {
            render("slider_${level.name.lowercase()}_light_360", level, 360, night = false)
            render("slider_${level.name.lowercase()}_dark_360", level, 360, night = true)
        }
        render("slider_power_light_280", ThinkingLevel.POWER, 280, night = false)
        render("slider_high_dark_280", ThinkingLevel.HIGH, 280, night = true)
        render("slider_unsupported_light_360", ThinkingLevel.LOW, 360, night = false, supported = false)
    }

    @Test
    fun dragMovesThumbAndChangesLevelWithHapticCallback() {
        val context = contextFor(false)
        val slider = ThinkingLevelSlider(context)
        slider.level = ThinkingLevel.LOW
        val density = context.resources.displayMetrics.density
        val width = (360 * density).toInt()
        slider.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        slider.layout(0, 0, slider.measuredWidth, slider.measuredHeight)
        var changed: ThinkingLevel? = null
        slider.onLevelChange = { changed = it }
        val pillLeft = 2f * density
        val pillRight = slider.measuredWidth - 2f * density
        val railInset = 5f * density
        val railRadius = 17f * density
        val trackLeft = pillLeft + railInset + railRadius
        val trackRight = pillRight - railInset - railRadius
        val xHigh = trackLeft + (trackRight - trackLeft) * (2f / 3f)
        val now = SystemClock.uptimeMillis()
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, xHigh, 10f, 0))
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, xHigh, 10f, 0))
        assertEquals(ThinkingLevel.HIGH, slider.level)
        assertEquals(ThinkingLevel.HIGH, changed)
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, xHigh, 10f, 0))
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(ThinkingLevel.HIGH, slider.level)
    }

    @Test
    fun unsupportedSliderIgnoresTouch() {
        val context = contextFor(false)
        val slider = ThinkingLevelSlider(context)
        slider.level = ThinkingLevel.LOW
        slider.supported = false
        val density = context.resources.displayMetrics.density
        slider.measure(
            View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        slider.layout(0, 0, slider.measuredWidth, slider.measuredHeight)
        val now = SystemClock.uptimeMillis()
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, slider.measuredWidth.toFloat(), 10f, 0))
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, slider.measuredWidth.toFloat(), 10f, 0))
        slider.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, slider.measuredWidth.toFloat(), 10f, 0))
        assertEquals(ThinkingLevel.LOW, slider.level)
    }
}
