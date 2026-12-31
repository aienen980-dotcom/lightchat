package com.lightchat.app.ui.chat

import com.lightchat.app.network.search.SearchSources

/** This cap protects inline native layout only, never transport or storage. */
internal const val MAX_INLINE_ANSWER_CHARS = 32_768

internal data class AnswerRenderWindow(
    val markdown: String,
    val sources: List<SearchSources.Source>,
    val limited: Boolean,
    val receivedChars: Int,
    val sourceScanChars: Int,
    val wholeCopyAllowed: Boolean,
    val report: SearchSources.Report? = null,
)

/** Holder-local bounded inline projection. The original MessageNode is unchanged. */
internal class AnswerRenderSession {
    private var owner: MessageHolderKey? = null
    private var shortRaw: String? = null
    private var lastWindow: AnswerRenderWindow? = null

    fun unverified(raw: String): AnswerRenderWindow {
        clear()
        return AnswerRenderWindow(boundedTextPrefix(raw, MAX_INLINE_ANSWER_CHARS), emptyList(),
            raw.length > MAX_INLINE_ANSWER_CHARS, raw.length, 0, raw.length <= REASONING_WHOLE_COPY_CHARS)
    }

    fun update(owner: MessageHolderKey, raw: String): AnswerRenderWindow {
        if (this.owner != owner) clear()
        this.owner = owner
        val previous = lastWindow
        val wholeCopyAllowed = raw.length <= REASONING_WHOLE_COPY_CHARS
        val hasReport = raw.length in (MAX_INLINE_ANSWER_CHARS + 1)..78000 &&
            raw.endsWithReport()
        val window = if (raw.length <= MAX_INLINE_ANSWER_CHARS || hasReport) {
            if (shortRaw == raw && previous != null && !previous.limited) {
                previous.copy(sourceScanChars = 0)
            } else {
                val parsed = SearchSources.parse(raw)
                shortRaw = raw
                AnswerRenderWindow(boundedTextPrefix(parsed.body, MAX_INLINE_ANSWER_CHARS), parsed.sources,
                    parsed.body.length > MAX_INLINE_ANSWER_CHARS, raw.length,
                    raw.length, wholeCopyAllowed, parsed.report)
            }
        } else {
            // Do not search the entire growing answer for a source appendix,
            // or ask the Markdown parser to re-layout an unbounded open block.
            // The full original, including any source appendix, is available in
            // the explicit paged reader from the current MessageNode.
            shortRaw = null
            val end = boundedTextEnd(raw, MAX_INLINE_ANSWER_CHARS)
            val prefix = if (previous != null && previous.limited &&
                previous.markdown.length == end &&
                raw.regionMatches(0, previous.markdown, 0, end)) {
                previous.markdown
            } else boundedTextPrefix(raw, MAX_INLINE_ANSWER_CHARS)
            AnswerRenderWindow(prefix, emptyList(), true, raw.length, 0, wholeCopyAllowed)
        }
        lastWindow = window
        return window
    }

    private fun String.endsWithReport(): Boolean =
        takeLast(1400).contains("](<http") && contains("\n---\n**Sources** · ")

    fun clear() {
        owner = null
        shortRaw = null
        lastWindow = null
    }
}

