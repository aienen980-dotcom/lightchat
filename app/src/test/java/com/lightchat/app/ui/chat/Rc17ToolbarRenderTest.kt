package com.lightchat.app.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.widget.TextView
import com.lightchat.app.R
import com.lightchat.app.ui.MainActivity
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Render the real toolbar (including AppCompat tint and the separator) with a fixed model label. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Rc17ToolbarRenderTest {
    private fun render(file: String) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val host = controller.get()
            val root = host.findViewById<View>(R.id.chat_root)
            val bar = root.findViewById<View>(R.id.chat_top_bar)
            val density = root.resources.displayMetrics.density
            fun dp(value: Int) = (density * value).roundToInt()
            root.findViewById<TextView>(R.id.chat_title).text = "LightChat"
            root.findViewById<TextView>(R.id.chat_model_name).text = "deepseek-flash"
            bar.setPadding(bar.paddingLeft, dp(24), bar.paddingRight, bar.paddingBottom)
            root.measure(View.MeasureSpec.makeMeasureSpec(dp(360), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dp(800), View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            val image = Bitmap.createBitmap(root.width, bar.bottom - dp(24) + dp(24), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.translate(0f, -dp(12).toFloat())
            root.draw(canvas)
            val out = File("build/renders").apply { mkdirs() }
            File(out, "$file.png").outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
            for (id in listOf(R.id.chat_menu_button, R.id.chat_model_picker, R.id.chat_new_button, R.id.chat_settings_button)) {
                val target = bar.findViewById<View>(id)
                assertTrue(target.hasOnClickListeners())
                assertTrue(target.getGlobalVisibleRect(Rect()))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
    @Test fun dayMainToolbar() = render("toolbar_day")
    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-night-xhdpi")
    fun nightMainToolbar() = render("toolbar_night")
}
