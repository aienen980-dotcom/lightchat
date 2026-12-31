package com.lightchat.app.domain

import java.util.Locale

/**
 * Derives a short conversation title from the first user message.
 */
object TitleGenerator {

    /** Maximum title length in Unicode code points, including the ellipsis. */
    const val MAX_TITLE_CODE_POINTS: Int = 32

    private const val ELLIPSIS = "…"

    /**
     * Returns a title built from the first non-blank line of [text]:
     * whitespace inside the line is collapsed to single spaces and the result
     * is cut to [MAX_TITLE_CODE_POINTS] code points with a trailing ellipsis.
     * Returns [fallback] when [text] is blank.
     */
    fun fromFirstMessage(text: String, fallback: String): String {
        if (text.isBlank()) return fallback
        val line = firstNonBlankLine(text) ?: return fallback
        val collapsed = collapseWhitespace(line)
        if (collapsed.isEmpty()) return fallback
        return truncate(collapsed, MAX_TITLE_CODE_POINTS)
    }

    private fun firstNonBlankLine(text: String): String? {
        val length = text.length
        var start = 0
        while (start <= length) {
            var end = start
            while (end < length && text[end] != '\n' && text[end] != '\r') end++
            val line = text.substring(start, end).trim()
            if (line.isNotEmpty()) return line
            if (end >= length) break
            start = if (text[end] == '\r' && end + 1 < length && text[end + 1] == '\n') end + 2 else end + 1
        }
        return null
    }

    private fun collapseWhitespace(line: String): String {
        val builder = StringBuilder(line.length)
        var pendingSpace = false
        for (ch in line) {
            if (ch.isWhitespace()) {
                if (builder.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    builder.append(' ')
                    pendingSpace = false
                }
                builder.append(ch)
            }
        }
        return builder.toString()
    }

    private fun truncate(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        val count = text.codePointCount(0, text.length)
        if (count <= maxCodePoints) return text
        val end = text.offsetByCodePoints(0, maxCodePoints - 1)
        return text.substring(0, end) + ELLIPSIS
    }
}

/**
 * Locale-dependent default title for a conversation without a first message.
 *
 * @param localeLanguage a language tag or language code such as `"zh"`,
 *   `"zh-CN"` or `"zh_Hans"`; Chinese variants return `"新对话"`, everything
 *   else returns `"New chat"`.
 */
fun defaultConversationTitle(localeLanguage: String = Locale.getDefault().language): String {
    val language = localeLanguage.trim().lowercase(Locale.ROOT)
    val chinese = language == "zh" || language.startsWith("zh-") || language.startsWith("zh_")
    return if (chinese) "新对话" else "New chat"
}
