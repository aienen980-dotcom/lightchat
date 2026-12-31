package com.lightchat.app.ui.chat

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lightchat.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lightchat.app.ui.PressAlertDialogBuilder

/**
 * A snapshot reader opened only by an exact, current message action. Full
 * received text is not put into a giant TextView or a saved view state.
 * Reasoning uses the existing display sanitizer, not a raw/hidden stream.
 */
internal class ChatReceivedTextReader(
    private val host: AppCompatActivity,
    val owner: MessageHolderKey,
    raw: String,
    reasoning: Boolean,
    live: Boolean,
    terminalIncomplete: Boolean,
    private val ownerCurrent: () -> Boolean,
    private val copyText: (String) -> Unit,
) : DefaultLifecycleObserver {
    private val body = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(8), dp(18), dp(8))
        isSaveEnabled = false
        setSaveFromParentEnabled(false)
    }
    private val snapshot = label().apply {
        setText(if (reasoning) R.string.chat_received_reasoning_snapshot else R.string.chat_received_answer_snapshot)
    }
    private val position = label().apply { setText(R.string.chat_received_loading) }
    private val text = TextView(host).apply {
        textSize = 15f
        setTextColor(ContextCompat.getColor(host, R.color.lc_text))
        setLineSpacing(0f, 1.2f)
        // Temporary copies go through the explicit sensitive Clipboard path;
        // no platform selection menu bypasses that flag in this reader.
        setTextIsSelectable(owner.target !is ChatTarget.Temporary)
        isSaveEnabled = false
        setSaveFromParentEnabled(false)
        setPadding(0, dp(8), 0, dp(8))
    }
    private val scroll = ScrollView(host).apply {
        isFillViewport = true
        isSaveEnabled = false
        setSaveFromParentEnabled(false)
        addView(text, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private val previous = button(R.string.chat_received_previous)
    private val next = button(R.string.chat_received_next)
    private val copyPage = button(R.string.chat_received_copy_page)
    private val copyAll = button(R.string.chat_received_copy_all)
    private val copyLimit = label().apply {
        setText(R.string.chat_received_copy_long)
        visibility = View.GONE
    }

    private val dialog = PressAlertDialogBuilder(host)
        .setTitle(if (reasoning) R.string.chat_received_reasoning_title else R.string.chat_received_answer_title)
        .setView(body)
        .setNegativeButton(R.string.common_close, null)
        .create()
    private var job: Job? = null
    private var pages: ReasoningTextPages? = null
    private var pageIndex = 0
    private var closed = false

    init {
        body.addView(snapshot)
        body.addView(position)
        body.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            minOf(dp(360), (host.resources.displayMetrics.heightPixels / 2).coerceAtLeast(dp(100)))))
        body.addView(buttonRow(previous, next))
        body.addView(buttonRow(copyPage, copyAll))
        body.addView(copyLimit)

        previous.setOnClickListener { if (isCurrent()) showPage(pageIndex - 1) }
        next.setOnClickListener { if (isCurrent()) showPage(pageIndex + 1) }
        copyPage.setOnClickListener { if (isCurrent()) pages?.page(pageIndex)?.let(copyText) }
        copyAll.setOnClickListener { if (isCurrent()) pages?.wholeCopy()?.let(copyText) }
        updateButtons()
        dialog.setOnDismissListener { dispose() }
        host.lifecycle.addObserver(this)
        if (!ownerCurrent() || !host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            dispose()
        } else {
            dialog.show()
            dialog.window?.decorView?.setSaveFromParentEnabled(false)
            // One worker: opening several large snapshots cannot start several
            // expensive full sanitizations at once. Cancellation and the exact
            // owner guard prevent a late result from reaching another screen.
            job = host.lifecycleScope.launch {
                try {
                    val result = withContext(READER_WORKER) {
                        ensureActive()
                        val display = if (reasoning) {
                            ReasoningSanitizer.render(
                                ReasoningSanitizer.parse(raw, streaming = live || terminalIncomplete),
                            ) { tool -> ReasoningDisplayLabels.tool(host, tool, terminalIncomplete) }
                        } else raw
                        ensureActive()
                        ReasoningTextPages(display)
                    }
                    if (isCurrent()) {
                        pages = result
                        showPage(0)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                    showFailure()
                } catch (_: StackOverflowError) {
                    // Malformed structured text can exceed a regex stack.
                    // Never fall back to displaying unsanitized reasoning.
                    showFailure()
                }
            }
        }
    }

    private fun isCurrent(): Boolean = !closed && dialog.isShowing &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && ownerCurrent()

    private fun showPage(index: Int) {
        val snapshotPages = pages ?: return
        val page = snapshotPages.page(index) ?: return
        pageIndex = index
        text.text = page
        scroll.scrollTo(0, 0)
        position.text = host.getString(R.string.chat_received_page, index + 1, snapshotPages.count)
        updateButtons()
    }

    private fun updateButtons() {
        val snapshotPages = pages
        previous.isEnabled = snapshotPages != null && pageIndex > 0
        next.isEnabled = snapshotPages != null && pageIndex < snapshotPages.count - 1
        copyPage.isEnabled = snapshotPages != null && snapshotPages.length > 0
        copyAll.isEnabled = snapshotPages != null && snapshotPages.length > 0 &&
            snapshotPages.wholeCopy() != null
        copyLimit.visibility = if (snapshotPages != null && snapshotPages.wholeCopy() == null) View.VISIBLE else View.GONE
    }

    private fun showFailure() {
        if (!isCurrent()) return
        pages = null
        text.text = ""
        position.setText(R.string.chat_received_load_failed)
        updateButtons()
    }

    fun close() {
        if (dialog.isShowing) dialog.dismiss() else dispose()
    }

    fun keepIfCurrent(): Boolean {
        if (isCurrent()) return true
        close()
        return false
    }

    private fun dispose() {
        if (closed) return
        closed = true
        job?.cancel()
        job = null
        pages = null
        text.text = ""
        previous.setOnClickListener(null)
        next.setOnClickListener(null)
        copyPage.setOnClickListener(null)
        copyAll.setOnClickListener(null)
        host.lifecycle.removeObserver(this)
    }

    override fun onStop(owner: LifecycleOwner) = close()
    override fun onDestroy(owner: LifecycleOwner) = close()

    private fun label() = TextView(host).apply {
        textSize = 12f
        setTextColor(ContextCompat.getColor(host, R.color.lc_text_secondary))
        isSaveEnabled = false
    }

    private fun button(label: Int) = AppCompatButton(host).apply {
        setText(label)
        minHeight = dp(48)
        setAllCaps(false)
    }

    private fun buttonRow(first: View, second: View) = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(second, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun dp(value: Int): Int = (value * host.resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        val READER_WORKER = Dispatchers.Default.limitedParallelism(1)
    }
}

