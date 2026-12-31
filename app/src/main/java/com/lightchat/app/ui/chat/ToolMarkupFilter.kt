package com.lightchat.app.ui.chat

/**
 * Some providers stream their private tool syntax as ordinary assistant text.
 * Drop these blocks before presentation and checkpoints. No tag, name or value
 * handled here can create a tool call. Only the wire protocol can do that.
 */
internal class ToolMarkupFilter {
    private val pending = StringBuilder()
    private var outer: String? = null
    private var seenBar = false
    private var depth = 0
    private var delimiter = ' '
    private var delimiterSize = 0
    private var runChar = ' '
    private var runSize = 0
    var removed = false
        private set

    fun append(text: String): String {
        if (pending.isEmpty() && outer == null && runSize == 0 && delimiterSize == 0 &&
            text.none { it == '<' || it == BACKTICK || it == '~' }) return text
        val out = StringBuilder()
        for (ch in text) {
            if (pending.isNotEmpty()) {
                if (ch == '<') {
                    flush(out)
                } else {
                    pending.append(ch)
                    if (ch == '|' || ch == '｜') seenBar = true
                    if (ch == '>' || pending.length >= HEADER_LIMIT ||
                        (!seenBar && ch != '/' && !ch.isWhitespace())) flush(out)
                    continue
                }
            }
            if (outer == null) {
                if (runSize != 0 && ch != runChar) endDelimiter()
                if (ch == BACKTICK || ch == '~') {
                    runChar = ch
                    runSize++
                }
                if (delimiterSize in 1..2 && ch == '\n') delimiterSize = 0
                if (delimiterSize != 0 || ch != '<') {
                    out.append(ch)
                    continue
                }
            }
            if (ch == '<') pending.append(ch)
        }
        return out.toString()
    }

    // Preserve literal examples in Markdown code, even across SSE frames.
    private fun endDelimiter() {
        if (delimiterSize == 0 && (runChar == BACKTICK || runSize >= 3)) {
            delimiter = runChar
            delimiterSize = runSize
        } else if (delimiter == runChar && (runSize == delimiterSize ||
                (delimiterSize >= 3 && runSize >= delimiterSize))) {
            delimiterSize = 0
        }
        runSize = 0
    }

    private fun flush(out: StringBuilder) {
        val match = HEADER.find(pending)
        if (match != null) {
            removed = true
            val name = match.groupValues[2].lowercase()
            if (match.groupValues[1].isNotEmpty()) {
                if (name == outer && --depth == 0) outer = null
            } else if (!pending.endsWith("/>") && (outer == null || name == outer)) {
                outer = name
                depth++
            }
        } else if (outer == null) {
            if (pending.last() != '>' && PREFIX.containsMatchIn(pending)) {
                removed = true
            } else {
                out.append(pending)
            }
        }
        pending.clear()
        seenBar = false
    }

    fun finish(): String = buildString { if (pending.isNotEmpty()) flush(this) }

    companion object {
        private const val HEADER_LIMIT = 512
        private const val BACKTICK = '\u0060'
        private const val START = """^<\s*(/?)\s*(?:[|｜]\s*){1,2}DSML"""
        private val PREFIX = Regex(START, RegexOption.IGNORE_CASE)
        private val HEADER = Regex(
            START + """\s*(?:[|｜]\s*){1,2}(function_calls|tool_calls|calls|invoke|parameter)(?=[\s/>]|$)""",
            RegexOption.IGNORE_CASE,
        )

        /** Only for bounded assistant text in older rows. Never rewrite stored history. */
        fun historical(text: String, empty: () -> String): String {
            if (!text.contains("DSML", ignoreCase = true)) return text
            val filter = ToolMarkupFilter()
            val visible = filter.append(text) + filter.finish()
            return if (filter.removed) visible.ifBlank(empty) else text
        }
    }
}
