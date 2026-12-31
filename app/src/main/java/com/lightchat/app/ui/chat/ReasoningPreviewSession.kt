package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageStatus

/** Native live viewport guards, not network, storage or model token limits. */
internal const val MAX_REASONING_PREVIEW_CHARS = 8192
internal const val MAX_STRUCTURED_REASONING_INPUT_CHARS = 4096
internal const val REASONING_PAGE_CHARS = 8192
internal const val REASONING_WHOLE_COPY_CHARS = 128_000

internal data class ReasoningPlainHint(val owner: MessageHolderKey, val receivedChars: Int)
internal enum class ReasoningViewportMode { FULL, LEADING, LATEST, HELD }
internal sealed interface ReasoningTextChange {
    data object None : ReasoningTextChange
    data class Append(val suffix: String) : ReasoningTextChange
    data class Replace(val text: String) : ReasoningTextChange
}
internal data class ReasoningPreview(
    val text: String, val mode: ReasoningViewportMode, val receivedChars: Int,
    val sourceChars: Int, val change: ReasoningTextChange,
)

/** UTF-16 limits never split a genuine surrogate pair at either viewport edge. */
internal fun boundedTextEnd(text: String, end: Int): Int =
    if (end in 1 until text.length && Character.isHighSurrogate(text[end - 1]) &&
        Character.isLowSurrogate(text[end])) end - 1 else end

private fun boundedTextStart(text: String, start: Int): Int =
    if (start in 1 until text.length && Character.isLowSurrogate(text[start]) &&
        Character.isHighSurrogate(text[start - 1])) start + 1 else start

internal fun boundedTextPrefix(text: String, size: Int): String =
    if (text.length <= size) text else text.substring(0, boundedTextEnd(text, size))

/**
 * One bounded local render cache per holder, never thirty-two growing raw
 * message snapshots. The full actual reasoning remains owned by MessageNode.
 * A tail is selected only from the current exact live plain-text proof. If no
 * trusted proof exists, a bounded leading excerpt uses the existing sanitizer.
 * Truncated or interrupted tool markers cannot be rendered as raw arguments.
 */
internal class ReasoningPreviewSession {
    private data class Window(
        val source: String, val start: Int, val mode: ReasoningViewportMode,
        val sanitizeStreaming: Boolean, val fragment: Boolean,
    )

    private var owner: MessageHolderKey? = null
    private var lastWindow: Window? = null
    private var lastDisplay = ""
    private var lastDisplayClipped = false
    private var lastReceived = 0
    private var lastStreaming = false
    var lastSanitizedInputChars: Int = 0
        private set
    val retainedRawChars: Long get() = lastWindow?.source?.length?.toLong() ?: 0L

    fun update(
        owner: MessageHolderKey, raw: String, streaming: Boolean, hint: ReasoningPlainHint? = null,
        holdSelection: Boolean = false, terminalIncomplete: Boolean = false,
        label: (ReasoningSanitizer.Part.Tool, Boolean) -> String,
    ): ReasoningPreview {
        val sameOwner = this.owner == owner
        if (!sameOwner) clear()
        this.owner = owner
        lastSanitizedInputChars = 0
        val previousWindow = lastWindow
        // Selection is on the actual currently bound buffer. Keep it only
        // while that bounded source region still belongs to the same live
        // message. Shrink, replacement, terminal state or owner change wins.
        if (sameOwner && holdSelection && streaming && lastStreaming &&
            previousWindow != null && raw.length >= lastReceived &&
            raw.regionMatches(previousWindow.start, previousWindow.source, 0, previousWindow.source.length)) {
            lastReceived = raw.length
            return ReasoningPreview(lastDisplay, ReasoningViewportMode.HELD, raw.length,
                previousWindow.source.length, ReasoningTextChange.None)
        }

        val window = select(owner, raw, streaming, hint, terminalIncomplete)
        val reuse = sameOwner && previousWindow != null &&
            previousWindow.source == window.source &&
            previousWindow.sanitizeStreaming == window.sanitizeStreaming && previousWindow.fragment == window.fragment
        var displayClipped = lastDisplayClipped
        val display = if (reuse) lastDisplay else {
            val rendered = if ('<' !in window.source) {
                // Every sanitizer marker starts '<'; bounded plain prose
                // already has exactly the existing display representation.
                window.source
            } else {
                lastSanitizedInputChars = window.source.length
                ReasoningSanitizer.render(ReasoningSanitizer.parse(window.source, window.sanitizeStreaming)) {
                    label(it, window.fragment)
                }
            }
            displayClipped = rendered.length > MAX_REASONING_PREVIEW_CHARS
            boundedTextPrefix(rendered, MAX_REASONING_PREVIEW_CHARS)
        }
        // Structured tool summaries can expand the source text. If that
        // display also reaches the cap, make the limited view explicit.
        val mode = if (window.mode == ReasoningViewportMode.FULL && displayClipped) {
            ReasoningViewportMode.LEADING
        } else window.mode
        val change = when {
            !sameOwner -> ReasoningTextChange.Replace(display)
            display == lastDisplay -> ReasoningTextChange.None
            lastDisplay.isNotEmpty() && display.startsWith(lastDisplay) ->
                ReasoningTextChange.Append(display.substring(lastDisplay.length))
            else -> ReasoningTextChange.Replace(display)
        }
        lastWindow = window
        lastDisplay = display
        lastDisplayClipped = displayClipped
        lastReceived = raw.length
        lastStreaming = streaming
        return ReasoningPreview(display, mode, raw.length, window.source.length, change)
    }

    private fun select(
        owner: MessageHolderKey, raw: String, streaming: Boolean, hint: ReasoningPlainHint?,
        terminalIncomplete: Boolean,
    ): Window {
        var start = 0
        var end = boundedTextEnd(raw, minOf(raw.length, MAX_REASONING_PREVIEW_CHARS))
        if (streaming && raw.length > MAX_REASONING_PREVIEW_CHARS &&
            hint?.owner == owner && hint.receivedChars == raw.length) {
            val candidate = boundedTextStart(raw, raw.length - MAX_REASONING_PREVIEW_CHARS)
            // The VM verifies the entire prefix incrementally; also reject a
            // matching-length hint if the selected bounded tail has a marker.
            if ('<' !in raw.substring(candidate)) {
                start = candidate
                end = raw.length
            }
        }

        var source = if (start == 0 && end == raw.length) raw else raw.substring(start, end)
        if (start == 0 && source.length > MAX_STRUCTURED_REASONING_INPUT_CHARS && '<' in source) {
            end = boundedTextEnd(raw, MAX_STRUCTURED_REASONING_INPUT_CHARS)
            source = raw.substring(0, end)
        }
        val mode = when {
            start > 0 -> ReasoningViewportMode.LATEST
            end < raw.length -> ReasoningViewportMode.LEADING
            else -> ReasoningViewportMode.FULL
        }
        val fragment = mode != ReasoningViewportMode.FULL || terminalIncomplete
        return Window(source, start, mode, streaming || fragment, fragment)
    }

    fun clear() {
        owner = null
        lastWindow = null
        lastDisplay = ""
        lastDisplayClipped = false
        lastReceived = 0
        lastStreaming = false
        lastSanitizedInputChars = 0
    }
}

internal object ReasoningDisclosureRules {
    fun hasReasoning(raw: String?): Boolean =
        raw != null && (raw.length > MAX_REASONING_PREVIEW_CHARS || raw.isNotBlank())

    fun expanded(explicit: Boolean?, streaming: Boolean, answer: String): Boolean = explicit ?: false

    fun terminalPartial(status: MessageStatus, answer: String, reasoning: String?): Boolean =
        (status == MessageStatus.INTERRUPTED || status == MessageStatus.FAILED || status == MessageStatus.CANCELLED) &&
            (answer.isNotBlank() || !reasoning.isNullOrBlank())
}

/** Full already-received display text, prepared on demand off the UI thread.
 * Only one bounded page ever enters a selectable widget or page copy. */
internal class ReasoningTextPages(private val display: String) {
    private val boundaries: IntArray = buildList {
        add(0)
        var start = 0
        while (start < display.length) {
            val end = boundedTextEnd(display,
                start + minOf(REASONING_PAGE_CHARS, display.length - start))
            add(end)
            start = end
        }
    }.toIntArray()

    val count: Int get() = maxOf(1, boundaries.size - 1)
    val length: Int get() = display.length
    fun page(index: Int): String? {
        if (index !in 0 until count) return null
        if (display.isEmpty()) return ""
        return display.substring(boundaries[index], boundaries[index + 1])
    }
    fun wholeCopy(): String? = display.takeIf { it.length <= REASONING_WHOLE_COPY_CHARS }
}
