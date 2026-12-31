package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageStatus
import org.junit.Assert.*
import org.junit.Test

class ReasoningPreviewSessionTest {
    private val owner=MessageHolderKey(ChatTarget.Persisted("chat"),"reply")
    private val other=MessageHolderKey(ChatTarget.Temporary("chat",7),"reply")
    private val labels: (ReasoningSanitizer.Part.Tool,Boolean)->String = { part, fragment ->
        if (fragment && part.pending) "[fragment]" else if(part.pending) "[pending]" else "[${part.kind}:${part.target.orEmpty()}]"
    }
    private fun hint(raw:String,key:MessageHolderKey=owner)=ReasoningPlainHint(key,raw.length)
    private fun preview(raw:String,hint:ReasoningPlainHint?=null,streaming:Boolean=true)=
        ReasoningPreviewSession().update(owner,raw,streaming,hint,label=labels)

    @Test fun trustedPlainLongStreamShowsLatestExactBoundedTextAndActualCount() {
        val raw="start:"+ "x".repeat(22000)+":end"
        val result=preview(raw,hint(raw))
        assertEquals(ReasoningViewportMode.LATEST,result.mode)
        assertEquals(MAX_REASONING_PREVIEW_CHARS,result.text.length)
        assertEquals(raw.takeLast(MAX_REASONING_PREVIEW_CHARS),result.text)
        assertEquals(raw.length,result.receivedChars)
        assertTrue(result.sourceChars<=MAX_REASONING_PREVIEW_CHARS)
    }
    @Test fun absentOrMismatchedOwnerLengthHintNeverGuessesRawTail() {
        val raw="first "+ "x".repeat(20000)+" last"
        for(h in listOf(null,hint(raw,other),ReasoningPlainHint(owner,raw.length-1))) {
            val result=preview(raw,h)
            assertEquals(ReasoningViewportMode.LEADING,result.mode)
            assertTrue(result.text.startsWith("first "))
            assertFalse(result.text.endsWith(" last"))
            assertEquals(raw.length,result.receivedChars)
        }
    }
    @Test fun aMarkerWithinClaimedPlainTailForcesConservativeSanitizedPreview() {
        val raw="begin "+ "x".repeat(20000)+" <tool name=\"search\">private-argument"
        val result=preview(raw,hint(raw))
        assertEquals(ReasoningViewportMode.LEADING,result.mode)
        assertFalse(result.text.contains("private-argument"))
    }
    @Test fun boundedStructuredPrefixSuppressesRecognizedOpenToolMarkerAndArguments() {
        val raw="thinking <tool name=\"search\">"+ "hidden-argument".repeat(2000)
        val result=preview(raw)
        assertEquals(ReasoningViewportMode.LEADING,result.mode)
        assertTrue(result.text.contains("thinking"))
        assertTrue(result.text.contains("[fragment]"))
        assertFalse(result.text.contains("hidden-argument"))
        assertTrue(result.sourceChars<=MAX_STRUCTURED_REASONING_INPUT_CHARS)
    }
    @Test fun longStreamingSnapshotsDoNotSanitizeFullOrRetain32GrowingRawCopies() {
        val session=ReasoningPreviewSession()
        var raw="a".repeat(30000)
        var totalWork=0L
        repeat(32) {
            raw += "tail$it"
            val result=session.update(owner,raw,true,hint(raw),label=labels)
            totalWork += session.lastSanitizedInputChars
            assertEquals(raw.takeLast(MAX_REASONING_PREVIEW_CHARS),result.text.takeLast(MAX_REASONING_PREVIEW_CHARS))
        }
        assertEquals(0L,totalWork)
        assertTrue("one bounded raw viewport, not LRU full snapshots: ${session.retainedRawChars}",
            session.retainedRawChars<=MAX_REASONING_PREVIEW_CHARS)
    }
    @Test fun oldLruMustNotRetainEntireGrowingSnapshotKeys() {
        val session=ReasoningPreviewSession()
        var raw="a".repeat(30000)
        repeat(32) {
            raw += "x"
            session.update(owner,raw,true,hint(raw),label=labels)
        }
        assertTrue("raw key retention must be bounded: ${session.retainedRawChars}",
            session.retainedRawChars<=MAX_REASONING_PREVIEW_CHARS)
    }
    @Test fun clippedUnchangedStructuredPrefixOnlyChangesActualCounterNotTextOrParseWork() {
        val session=ReasoningPreviewSession()
        val raw="prefix <tool name=\"fetch\">"+ "target".repeat(3000)
        val first=session.update(owner,raw,true,label=labels)
        val next=session.update(owner,raw+"continued",true,label=labels)
        assertEquals(ReasoningViewportMode.LEADING,next.mode)
        assertEquals(first.text,next.text)
        assertEquals(raw.length+"continued".length,next.receivedChars)
        assertEquals(0,session.lastSanitizedInputChars)
        assertEquals(ReasoningTextChange.None,next.change)
    }
    @Test fun unchangedOrAppendOnlyShortPlainTextAvoidsReplacingSelectableBufferEveryTick() {
        val session=ReasoningPreviewSession()
        val first=session.update(owner,"first",true,label=labels)
        assertEquals(ReasoningTextChange.Replace("first"),first.change)
        val more=session.update(owner,"first second",true,label=labels)
        assertEquals(ReasoningTextChange.Append(" second"),more.change)
        val same=session.update(owner,"first second",true,label=labels)
        assertEquals(ReasoningTextChange.None,same.change)
        assertEquals(0,session.lastSanitizedInputChars)
    }
    @Test fun ordinaryStructuredTextUsesActualExistingSanitizerBehavior() {
        val raw="before <search>cats</search> after"
        val expected=ReasoningSanitizer.render(ReasoningSanitizer.parse(raw,true)) { labels(it,false) }
        val result=preview(raw)
        assertEquals(ReasoningViewportMode.FULL,result.mode)
        assertEquals(expected,result.text)
    }
    @Test fun expandedSanitizerLabelsAlsoCannotGrowDisplayedViewportPastLimit() {
        val raw="<search/>".repeat(800)
        val result=ReasoningPreviewSession().update(owner,raw,true) { _,_->"label".repeat(40) }
        assertTrue(result.text.length<=MAX_REASONING_PREVIEW_CHARS)
        assertEquals(ReasoningViewportMode.LEADING,result.mode)
    }
    @Test fun sameTextAcrossTypedOwnerNeverAppendsRetainedOldView() {
        val session=ReasoningPreviewSession()
        session.update(owner,"same",true,label=labels)
        val next=session.update(other,"same",true,label=labels)
        assertEquals(ReasoningTextChange.Replace("same"),next.change)
    }
    @Test fun recycleClearsCachedContentAndForcesFreshReplacement() {
        val session=ReasoningPreviewSession()
        session.update(owner,"previous",true,label=labels)
        session.clear()
        assertEquals(0L,session.retainedRawChars)
        assertEquals(ReasoningTextChange.Replace("previous"),session.update(owner,"previous",true,label=labels).change)
    }
    @Test fun activeSelectionHoldsExactVisibleExcerptButCounterAndTerminalStillAdvance() {
        val session=ReasoningPreviewSession()
        val first=session.update(owner,"select this",true,label=labels)
        val held=session.update(owner,"select this now",true,holdSelection=true,label=labels)
        assertEquals(ReasoningViewportMode.HELD,held.mode)
        assertEquals(first.text,held.text)
        assertEquals("select this now".length,held.receivedChars)
        assertEquals(ReasoningTextChange.None,held.change)
        val terminal=session.update(owner,"select this now!",false,holdSelection=true,label=labels)
        assertEquals("select this now!",terminal.text)
        assertEquals(ReasoningViewportMode.FULL,terminal.mode)
    }
    @Test fun selectionCannotRetainOldTextAfterShrinkOrDifferentTypedOwner() {
        val session=ReasoningPreviewSession()
        session.update(owner,"long previous selection",true,label=labels)
        val shrink=session.update(owner,"new",true,holdSelection=true,label=labels)
        assertEquals("new",shrink.text)
        val different=session.update(other,"private",true,holdSelection=true,label=labels)
        assertEquals("private",different.text)
    }
    @Test fun interruptedIncompleteToolNeverRevealsUnclosedRawArguments() {
        val raw="real thought <tool name=\"search\">incomplete-hidden-arguments"
        val result=ReasoningPreviewSession().update(owner,raw,false,terminalIncomplete=true,label=labels)
        assertTrue(result.text.contains("real thought"))
        assertFalse(result.text.contains("incomplete-hidden-arguments"))
        assertTrue(result.text.contains("[fragment]"))
    }
    @Test fun clippedUtf16ViewportCannotCutSurrogatePair() {
        val raw="z"+"😀".repeat(10000)+"x"
        val result=preview(raw,hint(raw))
        assertEquals(ReasoningViewportMode.LATEST,result.mode)
        assertTrue(result.text.length<=MAX_REASONING_PREVIEW_CHARS)
        assertFalse(Character.isLowSurrogate(result.text.first()))
        assertFalse(Character.isHighSurrogate(result.text.last()))
    }
    @Test fun whitespaceAnswerDoesNotCollapseRealThoughtAndExplicitChoiceAlwaysWins() {
        assertTrue(ReasoningDisclosureRules.hasReasoning("actual disclosed summary"))
        assertFalse(ReasoningDisclosureRules.expanded(null,true," \n\t"))
        assertFalse(ReasoningDisclosureRules.expanded(null,true,""))
        assertFalse(ReasoningDisclosureRules.expanded(false,true,""))
        assertTrue(ReasoningDisclosureRules.expanded(true,false,"answer"))
    }
    @Test fun simultaneousAnswerStillShowsExpandableRealHeaderWithoutArtificialAnswerDelay() {
        assertTrue(ReasoningDisclosureRules.hasReasoning("real reasoning"))
        assertFalse(ReasoningDisclosureRules.expanded(null,true,"answer"))
        assertFalse(ReasoningDisclosureRules.hasReasoning(null))
        assertFalse(ReasoningDisclosureRules.hasReasoning(" \n"))
    }
    @Test fun fullSanitizedTextPagerReconstructsExactReceivedDisplayWithoutHugeWidgetOrSplitSurrogate() {
        val display="a"+"😀".repeat(20000)+"tail"
        val pages=ReasoningTextPages(display)
        assertTrue(pages.count>1)
        val actual=(0 until pages.count).map { pages.page(it)!! }
        assertEquals(display,actual.joinToString(""))
        assertTrue(actual.all { it.length<=REASONING_PAGE_CHARS })
        assertTrue(actual.none { it.isNotEmpty() && (Character.isLowSurrogate(it.first()) || Character.isHighSurrogate(it.last())) })
    }
    @Test fun wholeCopyIsExplicitAndBoundedWhileAllPagesRemainAvailableForHugeText() {
        val large="q".repeat(REASONING_WHOLE_COPY_CHARS+1)
        val pages=ReasoningTextPages(large)
        assertNull(pages.wholeCopy())
        assertEquals(large,(0 until pages.count).joinToString(""){pages.page(it)!!})
        assertEquals("small",ReasoningTextPages("small").wholeCopy())
    }
    @Test fun trueInterruptedCancelledFailedPartialCanBeLabelledButNotEmptyOrCompleted() {
        for(status in listOf(MessageStatus.INTERRUPTED,MessageStatus.FAILED,MessageStatus.CANCELLED)) {
            assertTrue(ReasoningDisclosureRules.terminalPartial(status,"partial",null))
            assertTrue(ReasoningDisclosureRules.terminalPartial(status,"","actual reasoning"))
            assertFalse(ReasoningDisclosureRules.terminalPartial(status,"  ","\n"))
        }
        assertFalse(ReasoningDisclosureRules.terminalPartial(MessageStatus.COMPLETED,"done",null))
        assertFalse(ReasoningDisclosureRules.terminalPartial(MessageStatus.STREAMING,"live",null))
    }
}
