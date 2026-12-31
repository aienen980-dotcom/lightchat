package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockReuseTest {

    private val p1 = MarkdownBlock.Paragraph("one")
    private val p2 = MarkdownBlock.Paragraph("two")
    private val heading = MarkdownBlock.Heading(1, "Title")
    private val quote = MarkdownBlock.Quote(listOf(p1))
    private val divider = MarkdownBlock.Divider

    @Test
    fun commonPrefixLength_identicalLists() {
        val list = listOf(p1, p2, divider)
        assertEquals(3, MarkdownBlockReuse.commonPrefixLength(list, list))
    }

    @Test
    fun commonPrefixLength_stopsAtFirstDifference() {
        assertEquals(2, MarkdownBlockReuse.commonPrefixLength(listOf(p1, p2, p1), listOf(p1, p2, p2)))
    }

    @Test
    fun commonPrefixLength_handlesEmptyAndDifferentSizes() {
        assertEquals(0, MarkdownBlockReuse.commonPrefixLength(emptyList(), listOf(p1)))
        assertEquals(0, MarkdownBlockReuse.commonPrefixLength(listOf(p1), emptyList()))
        assertEquals(1, MarkdownBlockReuse.commonPrefixLength(listOf(p1), listOf(p1, p2)))
        assertEquals(1, MarkdownBlockReuse.commonPrefixLength(listOf(p1, p2), listOf(p1)))
    }

    @Test
    fun commonPrefixLength_usesStructuralEqualityForNestedBlocks() {
        val sameQuote = MarkdownBlock.Quote(listOf(MarkdownBlock.Paragraph("one")))
        assertEquals(1, MarkdownBlockReuse.commonPrefixLength(listOf(quote), listOf(sameQuote)))
        val changedQuote = MarkdownBlock.Quote(listOf(MarkdownBlock.Paragraph("changed")))
        assertEquals(0, MarkdownBlockReuse.commonPrefixLength(listOf(quote), listOf(changedQuote)))
    }

    @Test
    fun trailingChangeOnly_trueWhenOnlyLastBlockChangedOrAppended() {
        assertTrue(MarkdownBlockReuse.trailingChangeOnly(listOf(p1, p2), listOf(p1, heading)))
        assertTrue(MarkdownBlockReuse.trailingChangeOnly(listOf(p1), listOf(p1, p2)))
        assertTrue(MarkdownBlockReuse.trailingChangeOnly(emptyList(), listOf(p1)))
    }

    @Test
    fun trailingChangeOnly_falseWhenEarlierBlockChangedOrEmpty() {
        assertFalse(MarkdownBlockReuse.trailingChangeOnly(listOf(p1, p2), listOf(heading, p2)))
        assertFalse(MarkdownBlockReuse.trailingChangeOnly(listOf(p1), emptyList()))
        assertFalse(MarkdownBlockReuse.trailingChangeOnly(emptyList(), emptyList()))
    }

    @Test
    fun renderingPolicy_allowsSpanBuildUpToThreshold() {
        assertFalse(MarkdownRenderingPolicy.usePlainTextForCode(0))
        assertFalse(MarkdownRenderingPolicy.usePlainTextForCode(MarkdownRenderingPolicy.MAX_SPANNABLE_CODE_LENGTH))
        assertTrue(MarkdownRenderingPolicy.usePlainTextForCode(MarkdownRenderingPolicy.MAX_SPANNABLE_CODE_LENGTH + 1))
    }
}
