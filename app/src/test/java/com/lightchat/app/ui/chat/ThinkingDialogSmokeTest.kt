package com.lightchat.app.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.ui.MainActivity
import com.lightchat.app.ui.chat.ChatViewModel
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class ThinkingDialogSmokeTest {
    private fun renderDialog(name: String, withModel: Boolean = false): View {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        if (withModel) {
            val lazy = MainActivity::class.java.getDeclaredField("viewModel\$delegate")
                .apply { isAccessible = true }.get(activity) as Lazy<*>
            val viewModel = lazy.value as ChatViewModel
            val stateField = ChatViewModel::class.java.getDeclaredField("_state")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val stateFlow = stateField.get(viewModel) as MutableStateFlow<ChatUiState>
            val profile = ApiProfile(id = "p", name = "Test", baseUrl = "http://localhost")
            val model = ModelInfo(profileId = "p", modelId = "m", displayName = "Test Model")
            stateFlow.value = stateFlow.value.copy(
                loaded = true,
                profiles = listOf(profile),
                modelsByProfile = mapOf("p" to listOf(model)),
                selectedProfileId = "p",
                selectedModelId = "m",
                selectedModelLabel = "Test Model",
                thinkingLevel = ThinkingLevel.HIGH,
            )
        }
        val method = MainActivity::class.java.getDeclaredMethod("showThinkingDialog")
        method.isAccessible = true
        method.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotNull(dialog)
        val decor = dialog.window!!.decorView
        val width = activity.resources.displayMetrics.widthPixels
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        assertTrue("dialog should have content", decor.measuredHeight > 0)
        val bitmap = Bitmap.createBitmap(decor.measuredWidth, decor.measuredHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF202020.toInt())
        decor.draw(canvas)
        val out = File("build/renders").apply { mkdirs() }
        File(out, "$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        println("dialog $name size ${decor.measuredWidth}x${decor.measuredHeight}")
        return decor
    }

    @Test
    fun showDialogAndRenderLight() {
        renderDialog("dialog_thinking_360")
    }

    @Test
    fun showDialogWithModelAndRenderSupported() {
        renderDialog("dialog_thinking_supported_360", withModel = true)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp-night-xhdpi")
    fun showDialogAndRenderNight() {
        renderDialog("dialog_thinking_night_360")
    }
}
