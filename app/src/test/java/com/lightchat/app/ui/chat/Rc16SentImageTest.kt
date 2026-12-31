package com.lightchat.app.ui.chat

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.AttachmentLimits
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Rc16SentImageTest {
    private val callbacks = object : ChatAdapter.Callbacks {
        override fun onCopyClicked(target: ChatTarget?, message: MessageNode) = Unit
        override fun onReadReceivedText(target: ChatTarget?, message: MessageNode, reasoning: Boolean) = Unit
        override fun onRegenerateClicked(target: ChatTarget?, message: MessageNode) = Unit
        override fun onEditClicked(target: ChatTarget?, message: MessageNode) = Unit
        override fun onBranchClicked(target: ChatTarget?, messageId: String, siblingId: String) = Unit
        override fun canObservePresentation(target: ChatTarget?, message: MessageNode) = false
        override fun onAssistantPresentation(target: ChatTarget?, message: MessageNode, answer: Boolean, drawn: Boolean) = Unit
    }
    private val app get() = RuntimeEnvironment.getApplication() as LightChatApp
    private val repo get() = app.container.conversations
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter = ChatAdapter(callbacks, scope)
    private lateinit var parent: FrameLayout
    private lateinit var holder: RecyclerView.ViewHolder
    private lateinit var cid: String
    private val row get() = holder.itemView.findViewById<LinearLayout>(R.id.chat_user_image_row)
    private val text get() = holder.itemView.findViewById<TextView>(R.id.chat_user_text)
    private val label get() = holder.itemView.findViewById<TextView>(R.id.chat_user_attachments)
    private val store get() = app.container.attachmentStore
    private val dir get() = File(app.filesDir,AttachmentLimits.ATTACHMENTS_DIR).apply { mkdirs() }

    @Before fun setup() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_LightChat)
        parent = FrameLayout(activity)
        activity.setContentView(parent)
        cid = runBlocking { repo.createConversation("Photos",null,null).id }
    }
    @After fun cleanup() {
        adapter.clearAfterPrivateDetach()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun photo(name: String, color: Int = Color.GREEN, width: Int = 96, height: Int = 64): File {
        val file = File(dir, "$name.jpg")
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG,90,it)) }
        bitmap.recycle()
        return file
    }
    private fun message(vararg files: Pair<String, File>, id: String = "m", body: String = ""): MessageNode = runBlocking {
        val user = MessageNode(id, cid, null, Role.USER, body, attachmentIds = files.map { it.first })
        repo.insertMessageWithAttachments(user,files.map { (key,file) ->
            Attachment(key,cid,id,file.name,if (key == "doc") "text/plain" else "image/jpeg",file.length(),file.path,1)
        })
        requireNotNull(repo.message(user.id))
    }
    private fun bind(node: MessageNode, target: ChatTarget = ChatTarget.Persisted(cid), busy: Boolean = false) {
        adapter.submit(target,listOf(node),emptyMap(),null,busy)
        if (!::holder.isInitialized) {
            holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(0))
            parent.addView(holder.itemView)
        }
        adapter.onBindViewHolder(holder,0)
    }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16,TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(10)
        }
        fail("childCount=" + row.childCount + " tile=" + row.getChildAt(0)?.javaClass?.simpleName + " label=" + label.text)
    }
    private fun loaded(index: Int = 0) = (row.getChildAt(index) as? ImageView)?.drawable is BitmapDrawable

    @Test fun imageOnlyPersistedRowCanOpenAndCloseOnRecycle() {
        val node = message("attachment" to photo("private"))
        bind(node)
        await { loaded() }
        assertEquals(View.GONE, text.visibility)
        assertEquals(View.GONE, label.visibility)
        assertEquals(View.VISIBLE, (row.parent as View).visibility)
        assertTrue(row.getChildAt(0).performClick())
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        adapter.onViewRecycled(holder)
        assertFalse(dialog.isShowing)
        assertEquals(0,row.childCount)
    }

    @Test fun albumRespectsAttachmentOrderAndDoesNotHideCaptionOrDocument() {
        val node = message("z" to photo("first", Color.RED), "doc" to File(dir,"doc.txt"),
            "a" to photo("second", Color.BLUE), body = "caption")
        bind(node)
        await { loaded(1) }
        assertEquals(2,row.childCount)
        assertEquals("caption",text.text.toString())
        assertEquals(app.getString(R.string.chat_user_attachments,1),label.text.toString())
        fun pixel(i: Int) = ((row.getChildAt(i) as ImageView).drawable as BitmapDrawable).bitmap.getPixel(0,0)
        assertTrue(Color.red(pixel(0)) > 200)
        assertTrue(Color.blue(pixel(1)) > 200)
        val first = row.getChildAt(0)
        bind(node,busy = true)
        assertSame(first,row.getChildAt(0))
    }

    @Test fun recycledAndReboundHolderDoesNotShowOldPicture() {
        val photos = message("one" to photo("one"))
        val other = message(id = "two",body = "just text")
        bind(photos)
        bind(other)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0,row.childCount)
        bind(photos)
        await { loaded() }
        val old = row.getChildAt(0)
        bind(other)
        old.performClick()
        assertTrue(ShadowDialog.getLatestDialog()?.isShowing != true)
        assertEquals(0,row.childCount)
        assertEquals("just text",text.text.toString())
    }

    @Test fun switchingOwnersClearsPrivateImagesAndDisallowsWrongTarget() {
        val node = message("a" to photo("a"))
        bind(node)
        await { loaded() }
        bind(node,ChatTarget.Persisted("other"))
        assertEquals(0,row.childCount)
        bind(node,ChatTarget.Temporary(cid,1L))
        assertEquals(0,row.childCount)
        bind(node)
        await { loaded() }
        adapter.clearAfterPrivateDetach()
        assertEquals(0,row.childCount)
    }

    @Test fun missingOrDamagedFilesYieldVisibleFallback() {
        bind(message("a" to File(dir,"missing.jpg"),"b" to File(dir,"broken.jpg").apply { writeText("bad") }))
        await { row.getChildAt(1) is TextView }
        assertTrue(row.getChildAt(0) is TextView)
        assertEquals(app.getString(R.string.chat_user_image_unavailable),(row.getChildAt(1) as TextView).text)
    }

    @Test fun siblingWithNewIdSharesExistingPrivateFile() {
        val file = photo("original")
        message("old" to file)
        bind(message("new" to file,id="sibling",body="edit"))
        await { loaded() }
        assertEquals("edit",text.text.toString())
    }

    @Test fun decoderRejectsOutsidePathsAndOversizeImages() {
        val valid = photo("original")
        val outside = valid.copyTo(File(app.filesDir,"elsewhere.jpg"),overwrite=true)
        assertNull(AttachmentPreviews.decode(store,outside.path,64))
        assertNull(AttachmentPreviews.decode(store,File(dir,"../elsewhere.jpg").path,64))
        assertNull(AttachmentPreviews.decode(store,photo("wide",width=2049).path,64))
        val large = photo("large",width=2048,height=768)
        val tiny = requireNotNull(AttachmentPreviews.decode(store,large.path,256))
        val big = requireNotNull(AttachmentPreviews.decode(store,large.path,null))
        assertTrue(tiny.width <= 512 && tiny.allocationByteCount <= 1048576)
        assertTrue(big.width in (tiny.width + 1)..1536)
    }
}
