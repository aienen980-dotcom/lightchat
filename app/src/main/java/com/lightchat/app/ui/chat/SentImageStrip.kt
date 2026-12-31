package com.lightchat.app.ui.chat

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.data.AttachmentLimits
import com.lightchat.app.data.AttachmentStore
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One strip per RecyclerView holder. Keep bitmaps out of the conversation
 * tree, the database, and any cache shared between private owners. */
internal class SentImageStrip(view: View) {
    private val scroll = view.findViewById<HorizontalScrollView>(R.id.chat_user_images)
    private val row = view.findViewById<LinearLayout>(R.id.chat_user_image_row)
    private val label = view.findViewById<TextView>(R.id.chat_user_attachments)
    private val context get() = row.context
    private val binding = PendingThumbnailBinding<Pair<MessageHolderBinding.Ticket, List<String>>>()
    private var load: Job? = null
    private var viewer: Dialog? = null
    private var enlargement: Job? = null

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun clear() {
        binding.invalidate()
        load?.cancel()
        load = null
        closeViewer()
        row.removeAllViews()
        scroll.scrollTo(0, 0)
        scroll.visibility = View.GONE
        label.text = ""
        label.visibility = View.GONE
    }

    fun closeViewer() {
        enlargement?.cancel()
        enlargement = null
        viewer?.dismiss()
        viewer = null
    }

    fun bind(scope: CoroutineScope?, ticket: MessageHolderBinding.Ticket, message: MessageNode) {
        val ids = message.attachmentIds
        if (ids.isEmpty()) {
            clear()
            return
        }
        val owner = binding.begin(ticket to ids) ?: return
        load?.cancel()
        closeViewer()
        row.removeAllViews()
        scroll.scrollTo(0, 0)
        scroll.visibility = View.GONE
        label.text = context.getString(R.string.chat_user_attachments, ids.size)
        label.visibility = View.VISIBLE
        val target = ticket.key.target as? ChatTarget.Persisted ?: return
        if (message.role != Role.USER || target.id != message.conversationId ||
            message.id != ticket.key.messageId || scope == null) return
        val container = (context.applicationContext as? LightChatApp)?.container ?: return
        load = scope.launch {
            val records = try {
                container.attachments.attachmentsForMessages(listOf(message.id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            if (!binding.isCurrent(owner)) return@launch
            val owned = records.filter {
                it.conversationId == target.id && it.messageId == ticket.key.messageId
            }.associateBy { it.id }
            // Tied creation timestamps can produce a different DB order.
            val images = ids.mapNotNull { owned[it] }.filter {
                it.mimeType == AttachmentLimits.STORED_MIME_TYPE
            }.take(AttachmentLimits.MAX_PENDING_IMAGES)
            val missing = ids.any { it !in owned }
            val others = ids.size - images.size
            if (missing) label.setText(R.string.chat_user_file_missing)
            else if (others == 0) label.visibility = View.GONE
            else label.text = context.getString(R.string.chat_user_attachments, others)
            if (images.isEmpty()) return@launch
            val edge = dp(if (images.size == 1) 204 else 124)
            val tiles = images.indices.map { i ->
                ImageView(context).apply {
                    setBackgroundResource(R.drawable.chat_bg_user_bubble)
                    clipToOutline = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    contentDescription = context.getString(R.string.chat_user_image_view, i + 1, images.size)
                    row.addView(this, LinearLayout.LayoutParams(edge, edge).apply {
                        if (i > 0) marginStart = dp(6)
                    })
                }
            }
            scroll.visibility = View.VISIBLE
            val store = container.attachmentStore
            decodePendingThumbnailBatch(
                requests = images.indices.toList(),
                worker = AttachmentPreviews.worker,
                isCurrent = { binding.isCurrent(owner) },
                decode = { AttachmentPreviews.decode(store, images[it].localPath, edge) },
                onDecoded = { i, bitmap ->
                    val tile = tiles[i]
                    if (bitmap == null) {
                        val fallback = TextView(context).apply {
                            gravity = Gravity.CENTER
                            setText(R.string.chat_user_image_unavailable)
                            setTextColor(ContextCompat.getColor(context, R.color.lc_text_secondary))
                            setBackgroundResource(R.drawable.chat_bg_user_bubble)
                        }
                        row.removeViewAt(i)
                        row.addView(fallback, i, tile.layoutParams)
                    } else {
                        if (images.size == 1) {
                            // A screenshot should show its top and bottom together.
                            // Keep multi-image tiles uniform for horizontal scrolling.
                            val longest = maxOf(bitmap.width, bitmap.height)
                            tile.layoutParams = tile.layoutParams.apply {
                                width = (edge * bitmap.width / longest).coerceAtLeast(dp(64))
                                height = (edge * bitmap.height / longest).coerceAtLeast(dp(64))
                            }
                            tile.scaleType = ImageView.ScaleType.FIT_CENTER
                        }
                        tile.setImageBitmap(bitmap)
                        tile.setOnClickListener {
                            if (binding.isCurrent(owner) && tile.isAttachedToWindow) {
                                show(scope, store, images[i], bitmap) { binding.isCurrent(owner) }
                            }
                        }
                    }
                },
                onDiscard = { it.recycle() },
            )
        }
    }

    private fun show(scope: CoroutineScope, store: AttachmentStore, file: Attachment,
                     thumbnail: Bitmap, current: () -> Boolean) {
        closeViewer()
        val dialog = Dialog(context, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val frame = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val picture = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(thumbnail)
            contentDescription = context.getString(R.string.chat_user_image_close)
            setOnClickListener { dialog.dismiss() }
        }
        frame.addView(picture, MATCH_PARENT, MATCH_PARENT)
        val close = ImageButton(context).apply {
            setImageResource(R.drawable.ic_chat_close)
            setColorFilter(Color.WHITE)
            setBackgroundColor(0x80000000.toInt())
            contentDescription = context.getString(R.string.chat_user_image_close)
            setOnClickListener { dialog.dismiss() }
        }
        frame.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(24)
            marginEnd = dp(12)
        })
        dialog.setContentView(frame)
        dialog.setOnDismissListener {
            picture.setImageDrawable(null)
            if (viewer === dialog) {
                viewer = null
                enlargement?.cancel()
                enlargement = null
            }
        }
        viewer = dialog
        dialog.show()
        dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
        enlargement = scope.launch {
            val full = withContext(AttachmentPreviews.worker) {
                AttachmentPreviews.decode(store, file.localPath, null)
            } ?: return@launch
            if (current() && viewer === dialog && dialog.isShowing) picture.setImageBitmap(full)
            else full.recycle()
        }
    }
}
