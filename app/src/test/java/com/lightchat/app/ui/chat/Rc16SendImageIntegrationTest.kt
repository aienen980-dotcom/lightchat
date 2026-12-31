package com.lightchat.app.ui.chat

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.ui.MainActivity
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

/** Drive the production attachment importer, composer, first draft commit,
 * OpenAI request and visible RecyclerView with no physical picker or service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Rc16SendImageIntegrationTest {
    private class Picture(private val jpeg: File) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/jpeg"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(jpeg, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    @Test fun sendingJustAPictureClearsComposerButShowsStoredImageInTheActualChat() {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val file = File(app.cacheDir, "picked.jpg")
        val pixels = Bitmap.createBitmap(320,640,Bitmap.Config.ARGB_8888)
        pixels.eraseColor(Color.MAGENTA)
        file.outputStream().use { assertTrue(pixels.compress(Bitmap.CompressFormat.JPEG,90,it)) }
        pixels.recycle()
        val provider = Picture(file)
        provider.attachInfo(app,android.content.pm.ProviderInfo().apply { authority = "test.picture" })
        ShadowContentResolver.registerProviderInternal("test.picture",provider)
        val uri = Uri.parse("content://test.picture/one.jpg")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
        assertEquals("image/jpeg", app.contentResolver.getType(uri))
        assertEquals(file.length(), app.contentResolver.openInputStream(uri)!!.use { it.readBytes().size.toLong() })
        MockWebServer().use { model ->
            model.start()
            val profile = runBlocking { app.container.apiProfiles.saveProfile(ApiProfile(name = "Fixture",
                baseUrl = model.url("/v1").toString(), allowInsecureHttp = true,
                defaultModelId = "test-vision", timeoutSeconds = 8)) }
            app.container.preferences.defaultProfileId = profile.id
            model.enqueue(MockResponse().setHeader("Content-Type","text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup().visible()
            try {
                val activity = controller.get()
                val vm = ViewModelProvider(activity)[ChatViewModel::class.java]
                fun waitFor(step: String, predicate: () -> Boolean) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                    do {
                        shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                        if (predicate()) return
                        Thread.sleep(15)
                    } while (System.nanoTime() < deadline)
                    fail("$step, notice=" + vm.state.value.notice?.message + " messages=" + vm.state.value.messages.size)
                }
                val send = activity.findViewById<View>(R.id.chat_send_button)
                waitFor("initialization") { vm.state.value.loaded && vm.state.value.selectedModelId == "test-vision" }
                vm.addAttachment(uri,vm.composerDraft.value.token)
                waitFor("import") { vm.state.value.pendingAttachments.size == 1 && send.isEnabled }
                val imported = vm.state.value.pendingAttachments.single()
                assertNotEquals(file.path,imported.localPath)
                assertTrue(file.delete())
                assertTrue(send.performClick())
                waitFor("answer") { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status == MessageStatus.COMPLETED
                } == true }
                assertTrue(vm.state.value.pendingAttachments.isEmpty())
                val user = vm.state.value.messages.single { it.role == Role.USER }
                assertEquals(listOf(imported.id),user.attachmentIds)
                val list = activity.findViewById<RecyclerView>(R.id.chat_message_list)
                waitFor("chat image") {
                    val row = list.findViewHolderForAdapterPosition(0)?.itemView
                        ?.findViewById<LinearLayout>(R.id.chat_user_image_row)
                    val tile = row?.getChildAt(0) as? ImageView
                    tile != null && tile.drawable != null && tile.width > 0 && tile.height > tile.width &&
                        (row.parent as View).visibility == View.VISIBLE && tile.isAttachedToWindow
                }
                assertEquals(1,model.requestCount)
                assertTrue(model.takeRequest().body.readUtf8().contains("data:image/jpeg;base64,"))
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }
}
