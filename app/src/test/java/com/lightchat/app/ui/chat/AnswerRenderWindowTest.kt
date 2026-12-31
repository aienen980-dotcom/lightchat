package com.lightchat.app.ui.chat

import com.lightchat.app.markdown.MarkdownParseCache
import com.lightchat.app.network.search.SearchSources
import org.junit.Assert.*
import org.junit.Test

class AnswerRenderWindowTest {
    private val owner=MessageHolderKey(ChatTarget.Persisted("chat"),"reply")
    private val other=MessageHolderKey(ChatTarget.Temporary("chat",2),"reply")
    private val appendix="\n\n---\n**Sources**\n1. Example — example.invalid"

    @Test fun ordinaryAnswerPreservesActualMarkdownAndSourceAppendixSemantics() {
        val markdown="# Heading\n\n| A | B |\n| --- | --- |\n| one | two |\n\n~~~kt\nx\n~~~\n\n\\[\ny^2\n\\]"
        val raw=markdown+appendix
        val result=AnswerRenderSession().update(owner,raw)
        assertFalse(result.limited)
        assertEquals(markdown,result.markdown)
        assertEquals(1,result.sources.size)
        assertEquals("Example",result.sources.single().title)
        assertEquals(SearchSources.parse(raw).sources,result.sources)
        assertEquals(raw.length,result.receivedChars)
    }

    @Test fun exactThresholdStillUsesFullExistingMarkdownPath() {
        val raw="x".repeat(MAX_INLINE_ANSWER_CHARS)
        val result=AnswerRenderSession().update(owner,raw)
        assertFalse(result.limited)
        assertEquals(raw,result.markdown)
    }

    @Test fun aboveThresholdIsExplicitBoundedPrefixWithActualWholeInputCount() {
        val raw="head "+"a".repeat(80000)+" end"
        val result=AnswerRenderSession().update(owner,raw)
        assertTrue(result.limited)
        assertEquals(raw.take(MAX_INLINE_ANSWER_CHARS),result.markdown)
        assertEquals(raw.length,result.receivedChars)
        assertEquals(0,result.sourceScanChars)
    }

    @Test fun longOpenCodeChunkTicksNoLongerFeedUnboundedParserOrRepeatStablePreview() {
        val session=AnswerRenderSession()
        val cache=MarkdownParseCache()
        var raw="~~~kt\n"+"x".repeat(60000)
        var totalTokensScanned=0L
        var totalSourceInput=0L
        repeat(12) {
            raw += "delta$it"
            val window=session.update(owner,raw)
            cache.update(window.markdown)
            totalTokensScanned += cache.lastTokenizedCharCount
            totalSourceInput += window.sourceScanChars
        }
        assertTrue("actual block parser tokenizer only sees one bounded prefix: $totalTokensScanned",
            totalTokensScanned <= MAX_INLINE_ANSWER_CHARS.toLong())
        assertEquals(0L,totalSourceInput)
    }

    @Test fun longAnswerSourceScannerNeverReceivesGrowingFullPayloadEachTick() {
        val session=AnswerRenderSession()
        var raw="body".repeat(20000)
        var work=0L
        repeat(8) {
            raw += "more"
            work += session.update(owner,raw).sourceScanChars
        }
        assertEquals(0L,work)
    }
    @Test fun unchangedShortSnapshotDoesNotRescanWholeSourceAppendixOnUsageOnlyRebind() {
        val session=AnswerRenderSession()
        val raw="answer"+appendix
        val first=session.update(owner,raw)
        val same=session.update(owner,raw)
        assertEquals(first.markdown,same.markdown)
        assertEquals(first.sources,same.sources)
        assertEquals(0,same.sourceScanChars)
    }

    @Test fun longPreviewDoesNotRebuildMarkdownStringForIdenticalPrefixAndTerminalSnapshot() {
        val session=AnswerRenderSession()
        val start="a".repeat(40000)
        val first=session.update(owner,start)
        val more=session.update(owner,start+"tail")
        val terminal=session.update(owner,start+"tail"+appendix)
        assertTrue(first.limited)
        assertTrue(terminal.limited)
        assertSame(first.markdown,more.markdown)
        assertSame(first.markdown,terminal.markdown)
        assertTrue(terminal.sources.isEmpty())
        assertEquals((start+"tail"+appendix).length,terminal.receivedChars)
    }

    @Test fun changedPrefixOrShrinkUpdatesToExactCurrentContentNotStalePreview() {
        val session=AnswerRenderSession()
        session.update(owner,"A".repeat(40000))
        val revised=session.update(owner,"B".repeat(40000))
        assertTrue(revised.limited)
        assertEquals("B".repeat(MAX_INLINE_ANSWER_CHARS),revised.markdown)
        val short=session.update(owner,"small"+appendix)
        assertFalse(short.limited)
        assertEquals("small",short.markdown)
        assertEquals(1,short.sources.size)
    }

    @Test fun differentTypedOwnerAndRecycledSessionDoNotInheritSourceCache() {
        val session=AnswerRenderSession()
        val raw="same"+appendix
        session.update(owner,raw)
        assertEquals(raw.length,session.update(other,raw).sourceScanChars)
        session.clear()
        assertEquals(raw.length,session.update(other,raw).sourceScanChars)
    }

    @Test fun prefixBoundaryCannotSplitUtf16SurrogatePair() {
        val raw="x".repeat(MAX_INLINE_ANSWER_CHARS-1)+"😀"+"more"
        val window=AnswerRenderSession().update(owner,raw)
        assertTrue(window.limited)
        assertEquals(MAX_INLINE_ANSWER_CHARS-1,window.markdown.length)
        assertFalse(Character.isHighSurrogate(window.markdown.last()))
    }

    @Test fun giantAnswerRequiresSafePageCopyAndPagerPreservesAllActualMarkdownAndSources() {
        val raw="a".repeat(REASONING_WHOLE_COPY_CHARS+1)+appendix
        val window=AnswerRenderSession().update(owner,raw)
        assertTrue(window.limited)
        assertFalse(window.wholeCopyAllowed)
        val pages=ReasoningTextPages(raw)
        assertEquals(raw,(0 until pages.count).joinToString(""){pages.page(it)!!})
        assertNull(pages.wholeCopy())
        assertTrue(pages.page(pages.count-1)!!.contains("example.invalid"))
    }
}
