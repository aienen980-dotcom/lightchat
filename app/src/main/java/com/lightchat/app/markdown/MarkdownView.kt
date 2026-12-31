package com.lightchat.app.markdown

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Selection
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.ArrowKeyMovementMethod
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import com.lightchat.app.R

/**
 * Native Markdown renderer for assistant messages.
 *
 * Use it from XML or code; every [setMarkdown] call replaces what is shown:
 *
 * ```
 * val view = MarkdownView(context)
 * view.setMarkdown("**Hello** `world`\n\n```kotlin\nprintln(1)\n```")
 * view.setMarkdown(partialText, streaming = true) // shows a trailing cursor
 * ```
 *
 * Rendering is built on plain [TextView]s and [Spanned] text: paragraphs and
 * headings get inline bold/italic/code/link spans, lists get hanging indents,
 * blockquotes get an accent bar, dividers are thin rules, and code blocks are
 * monospace, horizontally scrollable, labeled with their language and copyable
 * (copy shows a short toast). Only `http://`/`https://` links are clickable.
 *
 * While [streaming] is true the last block shows a cursor (including after a
 * divider or inside an empty quote). Growing text is parsed incrementally:
 * [MarkdownParseCache] only reparses the trailing top-level block, and block
 * views are reused by position for the longest equal prefix of blocks (quotes
 * apply the same prefix reuse to their inner blocks). Unchanged leading blocks
 * are neither rebound nor re-inline-parsed; a streaming tick binds only blocks
 * whose value or cursor changed. Verified same-owner compatible tail growth
 * reuses the existing holder and fully rebinds it instead of rebuilding its subtree.
 */
class MarkdownView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private enum class Tone { NORMAL, QUOTE }

    private interface BlockHolder {
        val view: View
        fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean = false)
    }

    private class InlineCache {
        private var source: String? = null
        private var cached: List<InlineSpan> = emptyList()

        fun spansFor(text: String): List<InlineSpan> {
            if (source != text) {
                cached = MarkdownInline.parse(text)
                source = text
            }
            return cached
        }
    }

    private class ItemsInlineCache {
        private var source: List<String>? = null
        private var cached: List<List<InlineSpan>> = emptyList()

        fun spansFor(items: List<String>): List<List<InlineSpan>> {
            if (source != items) {
                cached = items.map { MarkdownInline.parse(it) }
                source = items.toList()
            }
            return cached
        }
    }

    private class TableRowState(
        val row: TableRow,
        val textViews: ArrayList<TextView>,
        val caches: ArrayList<InlineCache>,
        var cells: List<String> = emptyList(),
        var cursor: Boolean = false,
    )

    private val holders = ArrayList<BlockHolder>()
    private val boundBlocks = ArrayList<MarkdownBlock>()
    private val boundCursors = ArrayList<Boolean>()
    private val renderSession = MarkdownRenderSession()
    private var plainFallbackShown = false

    /** Callback after a real body draw traversal, not a pre-draw or display guarantee. */
    internal var onPresentationDraw: (() -> Unit)? = null

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        onPresentationDraw?.invoke()
    }

    init {
        orientation = VERTICAL
        layoutParams?.let { params ->
            if (params is LinearLayout.LayoutParams) {
                params.width = LinearLayout.LayoutParams.MATCH_PARENT
            }
        } ?: run {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /**
     * Renders [text] as finished Markdown (no streaming cursor). `null` is
     * treated like the empty string.
     */
    fun setMarkdown(text: String?) {
        setMarkdown(text, false)
    }

    /**
     * Renders [text] as Markdown. When [streaming] is true a cursor block is
     * appended after the last piece of text. Calling this repeatedly with the
     * same arguments is a cheap no-op; growing text only rebinds the blocks
     * that actually changed. `null` is treated like the empty string.
     */
    fun setMarkdown(text: String?, streaming: Boolean) {
        renderMarkdown(null, text, streaming)
    }

    /** Adapter-only overload: a different message never inherits interactive children. */
    internal fun setOwnedMarkdown(owner: MarkdownOwnerToken, text: String?, streaming: Boolean) {
        renderMarkdown(owner, text, streaming)
    }

    private fun renderMarkdown(owner: MarkdownOwnerToken?, text: String?, streaming: Boolean) {
        val source = text ?: ""
        val update = renderSession.update(owner, source, streaming) ?: return
        if (update.resetViews) clearBoundViews()
        try {
            renderBlocks(update.blocks, streaming,
                reuseGrowingTail = streaming && update.incremental && !update.resetViews)
        } catch (_: RuntimeException) {
            fallbackToPlainText(source)
        }
    }

    /** Explicit recycle clears even an identical future owner's parser and views. */
    internal fun clearForRecycle() {
        onPresentationDraw = null
        renderSession.clear()
        clearBoundViews()
    }

    private fun clearBoundViews() {
        // End selection on the outgoing children before replacing the whole
        // subtree. No work here on ordinary same-message streaming ticks.
        for (index in 0 until childCount) {
            clearOutgoingSelection(getChildAt(index))
        }
        removeAllViews()
        holders.clear()
        boundBlocks.clear()
        boundCursors.clear()
        plainFallbackShown = false
    }

    private fun clearOutgoingSelection(view: View) {
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) clearOutgoingSelection(view.getChildAt(index))
        }
        if (view is TextView) {
            // Selection is a property of the old view/spans, not the new owner.
            try {
                (view.text as? Spannable)?.let { Selection.removeSelection(it) }
                if (view.isFocused) view.clearFocus()
            } catch (_: RuntimeException) {
                // The old subtree will still be removed even on device-specific
                // text editor/selection edge cases.
            }
        }
    }

    private fun renderBlocks(blocks: List<MarkdownBlock>, streaming: Boolean, reuseGrowingTail: Boolean) {
        if (plainFallbackShown) {
            plainFallbackShown = false
            removeAllViews()
            holders.clear()
            boundBlocks.clear()
            boundCursors.clear()
        }
        val keep = MarkdownBlockReuse.retainedPrefixLength(
            boundBlocks, blocks, reuseGrowingTail,
        ).coerceAtMost(holders.size)
        if (holders.size > keep) {
            for (index in keep until holders.size) clearOutgoingSelection(holders[index].view)
            removeViews(keep, holders.size - keep)
            while (holders.size > keep) holders.removeAt(holders.lastIndex)
            while (boundBlocks.size > keep) boundBlocks.removeAt(boundBlocks.lastIndex)
            while (boundCursors.size > keep) boundCursors.removeAt(boundCursors.lastIndex)
        }
        for (index in 0 until keep) {
            val wantCursor = streaming && index == blocks.lastIndex
            if (boundBlocks[index] != blocks[index] || boundCursors[index] != wantCursor) {
                holders[index].bind(blocks[index], wantCursor, reuseGrowingTail)
                boundBlocks[index] = blocks[index]
                boundCursors[index] = wantCursor
            }
        }
        for (index in keep until blocks.size) {
            val block = blocks[index]
            val holder = createHolder(block, Tone.NORMAL, 0)
            val blockView = holder.view
            blockView.layoutParams = blockLayoutParams(block, first = index == 0, compact = false)
            addView(blockView)
            val wantCursor = streaming && index == blocks.lastIndex
            holder.bind(block, wantCursor, reuseGrowingTail)
            holders.add(holder)
            boundBlocks.add(block)
            boundCursors.add(wantCursor)
        }
    }

    private fun createHolder(block: MarkdownBlock, tone: Tone, depth: Int): BlockHolder = when (block) {
        is MarkdownBlock.Paragraph -> ParagraphHolder(tone)
        is MarkdownBlock.Heading -> HeadingHolder(tone)
        is MarkdownBlock.CodeBlock -> CodeHolder()
        is MarkdownBlock.BulletList -> ListHolder(ordered = false, tone = tone)
        is MarkdownBlock.OrderedList -> ListHolder(ordered = true, tone = tone)
        is MarkdownBlock.Quote -> QuoteHolder(depth)
        MarkdownBlock.Divider -> DividerHolder()
        is MarkdownBlock.MathBlock -> MathHolder()
        is MarkdownBlock.Table -> TableHolder()
    }

    private fun blockLayoutParams(block: MarkdownBlock, first: Boolean, compact: Boolean): LinearLayout.LayoutParams {
        val unit = if (compact) dp(6) else dp(10)
        val top = if (first) {
            0
        } else {
            when (block) {
                is MarkdownBlock.Heading -> if (compact) dp(10) else dp(16)
                is MarkdownBlock.CodeBlock -> if (compact) dp(8) else dp(12)
                is MarkdownBlock.Quote -> if (compact) dp(8) else dp(12)
                is MarkdownBlock.MathBlock -> if (compact) dp(8) else dp(12)
                is MarkdownBlock.Table -> if (compact) dp(8) else dp(12)
                is MarkdownBlock.Divider -> unit
                else -> unit
            }
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.topMargin = top
        if (block is MarkdownBlock.Divider) {
            params.height = dp(1)
            params.bottomMargin = if (compact) 0 else dp(2)
        }
        return params
    }

    private fun appendSpans(
        target: SpannableStringBuilder,
        spans: List<InlineSpan>,
        showCursor: Boolean,
    ): Boolean {
        var hasLink = false
        val codeBackground = colorOf(R.color.lc_code_bg)
        val codeTextColor = colorOf(R.color.lc_text)
        val linkColor = colorOf(R.color.lc_control)
        val citationColor = colorOf(R.color.lc_accent)
        for (span in spans) {
            if (span.text.isEmpty()) continue
            val start = target.length
            target.append(span.text)
            val end = target.length
            if (span.bold) {
                target.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.italic) {
                target.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.code) {
                target.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(BackgroundColorSpan(codeBackground), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(ForegroundColorSpan(codeTextColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.citation) {
                target.setSpan(SuperscriptSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(RelativeSizeSpan(0.78f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(ForegroundColorSpan(citationColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.math) {
                target.setSpan(TypefaceSpan("serif"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val link = span.link
            if (link != null) {
                val safe = MarkdownLinks.normalizeHttpUrl(link)
                if (safe != null) {
                    val owner = renderSession.currentOwner()
                    val linkSpan = HttpLinkSpan(context, safe, linkColor) { widget ->
                        widget.isAttachedToWindow && renderSession.isCurrent(owner)
                    }
                    target.setSpan(linkSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    hasLink = true
                }
            }
        }
        if (showCursor) {
            val start = target.length
            target.append(STREAMING_CURSOR)
            target.setSpan(
                ForegroundColorSpan(colorOf(R.color.lc_control)),
                start,
                target.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return hasLink
    }

    private fun fallbackToPlainText(text: String) {
        try {
            plainFallbackShown = false
            removeAllViews()
            holders.clear()
            boundBlocks.clear()
            boundCursors.clear()
            if (text.isEmpty()) return
            val fallback = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setLineSpacing(0f, 1.25f)
                setIncludeFontPadding(false)
                setTextColor(colorOf(R.color.lc_text))
                this.text = text
            }
            addView(
                fallback,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            plainFallbackShown = true
        } catch (_: RuntimeException) {
            // Nothing more can be rendered safely.
        }
    }

    private fun copyCode(code: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val copied = try {
            clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.markdown_code_label), code))
            true
        } catch (_: Exception) {
            false
        }
        if (copied) {
            try {
                Toast.makeText(context, R.string.markdown_copied, Toast.LENGTH_SHORT).show()
            } catch (_: RuntimeException) {
                // The code is already on the clipboard; the toast is best-effort.
            }
        }
    }

    private fun colorOf(resId: Int): Int = context.getColor(resId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private inner class ParagraphHolder(private val tone: Tone) : BlockHolder {
        private val inlineCache = InlineCache()
        private val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(0f, 1.25f)
            setIncludeFontPadding(false)
        }

        override val view: View get() = textView

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val paragraph = block as MarkdownBlock.Paragraph
            textView.setTextColor(
                colorOf(if (tone == Tone.QUOTE) R.color.lc_text_secondary else R.color.lc_text),
            )
            val builder = SpannableStringBuilder()
            val hasLink = appendSpans(builder, inlineCache.spansFor(paragraph.text), showCursor)
            textView.text = builder
            textView.applySelectableText(hasLink)
        }
    }

    private inner class HeadingHolder(private val tone: Tone) : BlockHolder {
        private val inlineCache = InlineCache()
        private val textView = TextView(context).apply {
            setLineSpacing(0f, 1.15f)
            setIncludeFontPadding(false)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorOf(if (tone == Tone.QUOTE) R.color.lc_text_secondary else R.color.lc_text))
        }

        override val view: View get() = textView

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val heading = block as MarkdownBlock.Heading
            textView.setTextColor(
                colorOf(if (tone == Tone.QUOTE) R.color.lc_text_secondary else R.color.lc_text),
            )
            textView.setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                when (heading.level) {
                    1 -> 22f
                    2 -> 19f
                    3 -> 17f
                    else -> 16f
                },
            )
            val builder = SpannableStringBuilder()
            val hasLink = appendSpans(builder, inlineCache.spansFor(heading.text), showCursor)
            textView.text = builder
            textView.applySelectableText(hasLink)
        }
    }

    private inner class ListHolder(private val ordered: Boolean, private val tone: Tone) : BlockHolder {
        private val itemsCache = ItemsInlineCache()
        private val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(0f, 1.25f)
            setIncludeFontPadding(false)
        }
        private val indentPx = dp(22)

        override val view: View get() = textView

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val items: List<String> = when (block) {
                is MarkdownBlock.BulletList -> block.items
                is MarkdownBlock.OrderedList -> block.items
                else -> emptyList()
            }
            textView.setTextColor(
                colorOf(if (tone == Tone.QUOTE) R.color.lc_text_secondary else R.color.lc_text),
            )
            val builder = SpannableStringBuilder()
            val markerColor = colorOf(R.color.lc_text_secondary)
            val spansByItem = itemsCache.spansFor(items)
            var hasLink = false
            for ((index, item) in items.withIndex()) {
                if (index > 0) builder.append("\n")
                val itemStart = builder.length
                builder.append(if (ordered) "${index + 1}. " else "• ")
                builder.setSpan(
                    ForegroundColorSpan(markerColor),
                    itemStart,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                val lastItem = index == items.lastIndex
                if (appendSpans(builder, spansByItem[index], showCursor && lastItem)) hasLink = true
                val itemEnd = builder.length
                builder.setSpan(
                    LeadingMarginSpan.Standard(0, indentPx),
                    itemStart,
                    itemEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            textView.text = builder
            textView.applySelectableText(hasLink)
        }
    }

    private inner class CodeHolder : BlockHolder {
        private val labelView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(colorOf(R.color.lc_text_secondary))
            setIncludeFontPadding(false)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        private val copyView = TextView(context).apply {
            setText(R.string.markdown_copy)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(colorOf(R.color.lc_control))
            setIncludeFontPadding(false)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(8), 0, dp(8), 0)
            contentDescription = context.getString(R.string.markdown_code_copy_description)
        }

        private val codeView = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.2f)
            setIncludeFontPadding(false)
            setTextColor(colorOf(R.color.lc_text))
            setTextIsSelectable(true)
            setHorizontallyScrolling(true)
            setPadding(dp(12), dp(4), dp(12), 0)
        }

        private val codeScroll = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            addView(
                codeView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            addView(
                labelView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                copyView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private val rootView = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                setColor(colorOf(R.color.lc_code_bg))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(0, 0, 0, dp(8))
            addView(
                header,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                codeScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private val boundOwner = renderSession.currentOwner()
        private var currentCode: String = ""
        private var selectable: Boolean = true

        init {
            val outValue = TypedValue()
            if (context.theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless,
                    outValue,
                    true,
                ) && outValue.resourceId != 0
            ) {
                copyView.setBackgroundResource(outValue.resourceId)
            }
            copyView.setOnClickListener {
                if (copyView.isAttachedToWindow && renderSession.isCurrent(boundOwner)) {
                    copyCode(currentCode)
                }
            }
        }

        override val view: View get() = rootView

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val codeBlock = block as MarkdownBlock.CodeBlock
            currentCode = codeBlock.code
            labelView.text = codeBlock.language.ifBlank { context.getString(R.string.markdown_code_label) }
            val plain = MarkdownRenderingPolicy.usePlainTextForCode(codeBlock.code.length)
            if (selectable != !plain) {
                selectable = !plain
                codeView.setTextIsSelectable(selectable)
            }
            if (!showCursor) {
                codeView.text = codeBlock.code
                return
            }
            if (plain) {
                // Very large code blocks skip SpannableStringBuilder entirely;
                // the full text is still in currentCode for copying.
                codeView.text = codeBlock.code + STREAMING_CURSOR
                return
            }
            val builder = SpannableStringBuilder(codeBlock.code)
            val start = builder.length
            builder.append(STREAMING_CURSOR)
            builder.setSpan(
                ForegroundColorSpan(colorOf(R.color.lc_control)),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            codeView.text = builder
        }
    }

    private inner class QuoteHolder(private val depth: Int) : BlockHolder {
        private val content = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                marginStart = dp(12)
            }
        }

        private val accent = View(context).apply {
            background = GradientDrawable().apply {
                setColor(colorOf(R.color.lc_accent))
                cornerRadius = dp(2).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(3), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        private val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(accent)
            addView(content)
        }

        private val emptyCursorView = TextView(context).apply {
            text = STREAMING_CURSOR
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setIncludeFontPadding(false)
            setTextColor(colorOf(R.color.lc_control))
        }

        private val innerHolders = ArrayList<BlockHolder>()
        private val innerBlocks = ArrayList<MarkdownBlock>()
        private val innerCursors = ArrayList<Boolean>()

        override val view: View get() = row

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val quote = block as MarkdownBlock.Quote
            val inner = quote.blocks
            if (inner.isEmpty()) {
                if (innerHolders.isNotEmpty()) {
                    content.removeAllViews()
                    innerHolders.clear()
                    innerBlocks.clear()
                    innerCursors.clear()
                }
                if (showCursor) {
                    row.visibility = View.VISIBLE
                    if (emptyCursorView.parent !== content) {
                        content.removeAllViews()
                        content.addView(
                            emptyCursorView,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                } else {
                    if (emptyCursorView.parent === content) content.removeView(emptyCursorView)
                    row.visibility = View.GONE
                }
                return
            }
            if (emptyCursorView.parent != null) content.removeView(emptyCursorView)
            row.visibility = View.VISIBLE
            val keep = MarkdownBlockReuse.retainedPrefixLength(
                innerBlocks, inner, reuseGrowingTail,
            ).coerceAtMost(innerHolders.size)
            if (innerHolders.size > keep) {
                for (index in keep until innerHolders.size) clearOutgoingSelection(innerHolders[index].view)
                content.removeViews(keep, innerHolders.size - keep)
                while (innerHolders.size > keep) innerHolders.removeAt(innerHolders.lastIndex)
                while (innerBlocks.size > keep) innerBlocks.removeAt(innerBlocks.lastIndex)
                while (innerCursors.size > keep) innerCursors.removeAt(innerCursors.lastIndex)
            }
            for (index in 0 until keep) {
                val wantCursor = showCursor && index == inner.lastIndex
                if (innerBlocks[index] != inner[index] || innerCursors[index] != wantCursor) {
                    innerHolders[index].bind(inner[index], wantCursor, reuseGrowingTail)
                    innerBlocks[index] = inner[index]
                    innerCursors[index] = wantCursor
                }
            }
            for (index in keep until inner.size) {
                val child = inner[index]
                val holder = createHolder(child, Tone.QUOTE, depth + 1)
                val childView = holder.view
                childView.layoutParams = blockLayoutParams(child, first = index == 0, compact = true)
                content.addView(childView)
                val wantCursor = showCursor && index == inner.lastIndex
                holder.bind(child, wantCursor, reuseGrowingTail)
                innerHolders.add(holder)
                innerBlocks.add(child)
                innerCursors.add(wantCursor)
            }
        }
    }

    private inner class DividerHolder : BlockHolder {
        private val divider = View(context).apply {
            setBackgroundColor(colorOf(R.color.lc_border))
        }

        private val cursorView = TextView(context).apply {
            text = STREAMING_CURSOR
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setIncludeFontPadding(false)
            setTextColor(colorOf(R.color.lc_control))
            visibility = View.GONE
        }

        private val root = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(
                divider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)),
            )
            addView(
                cursorView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        override val view: View get() = root

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            cursorView.visibility = if (showCursor) View.VISIBLE else View.GONE
            val params = root.layoutParams
            if (params is LinearLayout.LayoutParams) {
                val targetHeight = if (showCursor) LinearLayout.LayoutParams.WRAP_CONTENT else dp(1)
                if (params.height != targetHeight) {
                    params.height = targetHeight
                    root.layoutParams = params
                }
            }
        }
    }

    private inner class MathHolder : BlockHolder {
        private var cachedTex: String? = null
        private var cachedFormatted: String = ""

        private val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(0f, 1.25f)
            setIncludeFontPadding(false)
            typeface = Typeface.SERIF
            gravity = Gravity.CENTER_HORIZONTAL
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextColor(colorOf(R.color.lc_text))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
        }

        private val scroll = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            addView(
                textView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private val root = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                setColor(colorOf(R.color.lc_surface))
                cornerRadius = dp(10).toFloat()
            }
            addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        override val view: View get() = root

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val math = block as MarkdownBlock.MathBlock
            if (math.tex != cachedTex) {
                cachedTex = math.tex
                cachedFormatted = LatexFormatter.format(math.tex)
            }
            if (!showCursor) {
                textView.text = cachedFormatted
                return
            }
            val builder = SpannableStringBuilder(cachedFormatted)
            val start = builder.length
            builder.append(STREAMING_CURSOR)
            builder.setSpan(
                ForegroundColorSpan(colorOf(R.color.lc_control)),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            textView.text = builder
        }
    }

    private inner class TableHolder : BlockHolder {
        private val table = TableLayout(context)
        private val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(
                table,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        private val emptyCursorView = TextView(context).apply {
            text = STREAMING_CURSOR
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setIncludeFontPadding(false)
            setTextColor(colorOf(R.color.lc_control))
            visibility = View.GONE
        }
        private val root = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                emptyCursorView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        private val footerView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setIncludeFontPadding(false)
            setTextColor(colorOf(R.color.lc_text_secondary))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = cellBackground(header = false)
        }
        private val footerRow = TableRow(context).apply {
            addView(
                footerView,
                TableRow.LayoutParams(
                    TableRow.LayoutParams.WRAP_CONTENT,
                    TableRow.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private var boundHeaders: List<String>? = null
        private var boundAlignments: List<TableAlignment>? = null
        private var shownColumns = 0
        private var truncatedColumns = false
        private var footerAttached = false
        private val bodyStates = ArrayList<TableRowState>()

        override val view: View get() = root

        override fun bind(block: MarkdownBlock, showCursor: Boolean, reuseGrowingTail: Boolean) {
            val blockTable = block as MarkdownBlock.Table
            val headers = blockTable.headers
            val alignments = blockTable.alignments
            if (boundHeaders != headers || boundAlignments != alignments) {
                rebuildHeader(headers, alignments)
            }

            val totalRows = blockTable.rows.size
            val visibleRowCount = MarkdownRenderingPolicy.tableVisibleRows(totalRows)
            val rows = blockTable.rows
            val rowAlignments = if (truncatedColumns) {
                alignments.take(shownColumns) + TableAlignment.DEFAULT
            } else {
                alignments
            }

            var keep = 0
            val limit = minOf(bodyStates.size, visibleRowCount)
            while (keep < limit && bodyStates[keep].cells == rows[keep]) keep++

            if (footerAttached) {
                table.removeView(footerRow)
                footerAttached = false
            }
            while (bodyStates.size > keep) {
                val state = bodyStates.removeAt(bodyStates.lastIndex)
                table.removeView(state.row)
            }
            for (index in 0 until keep) {
                val wantCursor = showCursor && index == visibleRowCount - 1
                val state = bodyStates[index]
                if (state.cursor != wantCursor) {
                    bindRow(
                        state,
                        rows[index],
                        rowAlignments,
                        showCursor = wantCursor,
                    )
                }
            }
            for (index in keep until visibleRowCount) {
                val displayCells = displayCells(rows[index])
                val state = createRow(displayCells, isHeader = false)
                val wantCursor = showCursor && index == visibleRowCount - 1
                bindRow(
                    state,
                    rows[index],
                    rowAlignments,
                    showCursor = wantCursor,
                )
                table.addView(
                    state.row,
                    TableLayout.LayoutParams(
                        TableLayout.LayoutParams.WRAP_CONTENT,
                        TableLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                bodyStates.add(state)
            }

            if (totalRows > visibleRowCount) {
                val hiddenCount = totalRows - visibleRowCount
                footerView.text = "\u2026 +$hiddenCount"
                table.addView(
                    footerRow,
                    TableLayout.LayoutParams(
                        TableLayout.LayoutParams.WRAP_CONTENT,
                        TableLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                footerAttached = true
            }
            emptyCursorView.visibility =
                if (showCursor && visibleRowCount == 0) View.VISIBLE else View.GONE
        }

        private fun rebuildHeader(headers: List<String>, alignments: List<TableAlignment>) {
            table.removeAllViews()
            bodyStates.clear()
            footerAttached = false
            boundHeaders = headers
            boundAlignments = alignments
            truncatedColumns = MarkdownRenderingPolicy.tableIsColumnTruncated(headers.size)
            shownColumns = MarkdownRenderingPolicy.tableVisibleColumns(headers.size)
            val headerAlignments = if (truncatedColumns) {
                alignments.take(shownColumns) + TableAlignment.DEFAULT
            } else {
                alignments
            }
            val state = createRow(displayCells(headers), isHeader = true)
            bindRow(
                state,
                headers,
                headerAlignments,
                showCursor = false,
            )
            table.addView(
                state.row,
                TableLayout.LayoutParams(
                    TableLayout.LayoutParams.WRAP_CONTENT,
                    TableLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private fun displayCells(cells: List<String>): List<String> {
            if (!truncatedColumns) return cells
            val result = ArrayList<String>(shownColumns + 1)
            for (column in 0 until shownColumns) {
                result.add(cells.getOrElse(column) { "" })
            }
            result.add("\u2026")
            return result
        }

        private fun capCellText(text: String): String {
            val limit = MarkdownRenderingPolicy.MAX_TABLE_CELL_CHARS
            return if (text.length <= limit) text else text.substring(0, limit) + "\u2026"
        }

        private fun cellBackground(header: Boolean): GradientDrawable = GradientDrawable().apply {
            setColor(colorOf(if (header) R.color.lc_code_bg else R.color.lc_surface_raised))
            setStroke(dp(1), colorOf(R.color.lc_border))
        }

        private fun createRow(cells: List<String>, isHeader: Boolean): TableRowState {
            val row = TableRow(context)
            val views = ArrayList<TextView>(cells.size)
            val caches = ArrayList<InlineCache>(cells.size)
            for (index in cells.indices) {
                val cell = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(0f, 1.2f)
                    setIncludeFontPadding(false)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    maxWidth = dp(280)
                    minWidth = dp(64)
                    setTextColor(colorOf(R.color.lc_text))
                    if (isHeader) typeface = Typeface.DEFAULT_BOLD
                    background = cellBackground(header = isHeader)
                }
                row.addView(
                    cell,
                    TableRow.LayoutParams(
                        TableRow.LayoutParams.WRAP_CONTENT,
                        TableRow.LayoutParams.WRAP_CONTENT,
                    ),
                )
                views.add(cell)
                caches.add(InlineCache())
            }
            return TableRowState(row, views, caches)
        }

        private fun bindRow(
            state: TableRowState,
            cells: List<String>,
            alignments: List<TableAlignment>,
            showCursor: Boolean,
        ) {
            val display = displayCells(cells)
            val last = display.lastIndex
            state.cells = cells
            state.cursor = showCursor
            for (index in state.textViews.indices) {
                val view = state.textViews[index]
                val alignment = alignments.getOrElse(index) { TableAlignment.DEFAULT }
                view.gravity = when (alignment) {
                    TableAlignment.CENTER -> Gravity.CENTER
                    TableAlignment.RIGHT -> Gravity.END or Gravity.CENTER_VERTICAL
                    else -> Gravity.START or Gravity.CENTER_VERTICAL
                }
                val builder = SpannableStringBuilder()
                val spans = state.caches[index].spansFor(capCellText(display.getOrElse(index) { "" }))
                val hasLink = appendSpans(builder, spans, showCursor && index == last)
                view.text = builder
                view.applySelectableText(hasLink)
            }
        }
    }

    /**
     * Makes rendered markdown text selectable while keeping clickable links
     * working. Setting only `textIsSelectable` is not enough: a null movement
     * method removes keyboard/selection handling, so we always install one.
     */
    private fun TextView.applySelectableText(hasLink: Boolean) {
        setTextIsSelectable(true)
        movementMethod = if (hasLink) {
            LinkMovementMethod.getInstance()
        } else {
            ArrowKeyMovementMethod.getInstance()
        }
    }
}

/** Characters shown at the end of a streaming message. */
private const val STREAMING_CURSOR = "▍"

/**
 * Link span that validates its target again on click and silently ignores any
 * failure (no browser installed, activity lost, ...).
 */
private class HttpLinkSpan(
    private val context: Context,
    private val url: String,
    private val color: Int,
    private val canOpen: (View) -> Boolean,
) : ClickableSpan() {

    override fun onClick(widget: View) {
        if (!canOpen(widget)) return
        // Ignore a stale span from a previously bound/removed text buffer.
        val content = (widget as? TextView)?.text as? Spanned ?: return
        if (content.getSpanStart(this) < 0) return
        val safe = MarkdownLinks.normalizeHttpUrl(url) ?: return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safe))
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            // No browser or the activity refused the intent.
        }
    }

    override fun updateDrawState(ds: TextPaint) {
        super.updateDrawState(ds)
        ds.color = color
        ds.linkColor = color
        ds.isUnderlineText = true
        ds.bgColor = 0
    }
}
