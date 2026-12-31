package com.lightchat.app.markdown

import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.MessageHolderBinding
import com.lightchat.app.ui.chat.MessageHolderKey
import org.junit.Assert.*
import org.junit.Test

class MarkdownStreamingTailReuseTest {
    private val owner = MarkdownOwnerToken()

    private fun append(
        before: String,
        suffix: String,
        expected: List<MarkdownBlock>,
        expectedKeep: Int,
    ) {
        val session = MarkdownRenderSession()
        val initial = session.update(owner, before, true)!!
        val update = session.update(owner, before + suffix, true)!!
        assertTrue("raw append actually verified by parser cache", update.incremental)
        assertFalse("same owner must not reset", update.resetViews)
        assertEquals(expected, update.blocks)
        assertEquals(expected, MarkdownParser.parse(before + suffix))
        assertEquals(expectedKeep, MarkdownBlockReuse.retainedPrefixLength(
            initial.blocks, update.blocks, update.incremental && !update.resetViews,
        ))
    }

    @Test fun appendToParagraphBindsExistingTailInsteadOfReplacingTextView() {
        append("intro\n\nplain", " **bold**",
            listOf(MarkdownBlock.Paragraph("intro"), MarkdownBlock.Paragraph("plain **bold**")), 2)
    }

    @Test fun growingHeadingReusesCompatibleHeadingView() {
        append("## Title", " continuation", listOf(MarkdownBlock.Heading(2, "Title continuation")), 1)
    }

    @Test fun openCodeBlockKeepsItsScrollableHolderWhileTextGrows() {
        append("~~~kt\nval x", " = 42",
            listOf(MarkdownBlock.CodeBlock("kt", "val x = 42")), 1)
    }

    @Test fun changesToCodeLanguageRecreateTheHeaderConservatively() {
        append("~~~k", "t\nval x", listOf(MarkdownBlock.CodeBlock("kt", "val x")), 0)
    }

    @Test fun tableAppendRetainsHeaderAndLetsExistingTableBindItsNewRow() {
        append("a | b\n--- | ---\nrow | one", "\nrow2 | two",
            listOf(MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                listOf(listOf("row", "one"), listOf("row2", "two")))), 1)
    }

    @Test fun growingLastTableCellDoesNotReplaceEntireTable() {
        append("a | b\n--- | ---\nrow | val", "ue",
            listOf(MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                listOf(listOf("row", "value")))), 1)
    }

    @Test fun tableAlignmentChangeMustRecreateEvenUnderRawAppend() {
        append("a | b\n--- | ---", ":",
            listOf(MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.RIGHT), emptyList())), 0)
    }

    @Test fun changedTableLookaheadReplacesIncompatibleStructure() {
        append("a | b\n---", " | ---",
            listOf(MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT), emptyList())), 0)
    }

    @Test fun quoteAndItsNestedParagraphStayBoundWhenCompatibleTailGrows() {
        val session = MarkdownRenderSession()
        val old = session.update(owner, "> intro\n>\n> tail", true)!!
        val new = session.update(owner, "> intro\n>\n> tail text", true)!!
        val expected = listOf(MarkdownBlock.Quote(listOf(
            MarkdownBlock.Paragraph("intro"), MarkdownBlock.Paragraph("tail text"),
        )))
        assertEquals(expected, new.blocks)
        assertEquals(expected, MarkdownParser.parse("> intro\n>\n> tail text"))
        assertTrue(new.incremental)
        assertEquals(1, MarkdownBlockReuse.retainedPrefixLength(old.blocks, new.blocks, true))
        assertEquals(2, MarkdownBlockReuse.retainedPrefixLength(
            (old.blocks.single() as MarkdownBlock.Quote).blocks,
            (new.blocks.single() as MarkdownBlock.Quote).blocks, true,
        ))
    }

    @Test fun listAppendingItemKeepsListHolder() {
        append("- first", "\n- second",
            listOf(MarkdownBlock.BulletList(listOf("first", "second"))), 1)
    }

    @Test fun orderedListCannotReuseBulletListHolder() {
        val old = listOf(MarkdownBlock.BulletList(listOf("same")))
        val new = listOf(MarkdownBlock.OrderedList(listOf("same", "next")))
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(old, new, true))
    }

    @Test fun incompatibleGrowthWithinAnEarlierBlockCannotKeepChangedSubtree() {
        val old = listOf(MarkdownBlock.Paragraph("intro"), MarkdownBlock.Divider)
        val new = listOf(MarkdownBlock.Paragraph("intro\n---changed"))
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(old, new, true))
    }

    @Test fun nonAppendEditAndTerminalGrowthCannotTakeAppendReusePath() {
        val old = listOf(MarkdownBlock.CodeBlock("kt", "x"))
        val new = listOf(MarkdownBlock.CodeBlock("kt", "xy"))
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(old, new, false))
        assertEquals(1, MarkdownBlockReuse.retainedPrefixLength(new, new, false))
    }

    @Test fun sameTypeReplacementAndChangedEarlierTableRowAreNotGrowingTail() {
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(
            listOf(MarkdownBlock.Paragraph("abc")), listOf(MarkdownBlock.Paragraph("abX")), true,
        ))
        val h = listOf("a", "b")
        val a = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT)
        val old = MarkdownBlock.Table(h, a, listOf(listOf("one", "2"), listOf("three", "4")))
        val new = MarkdownBlock.Table(h, a, listOf(listOf("ONE", "2"), listOf("three", "45")))
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(listOf(old), listOf(new), true))
    }

    @Test fun differentTypedOwnerNeverGetsOldTailOrEqualPrefixEvenIfTextAppended() {
        val holder = MessageHolderBinding()
        val session = MarkdownRenderSession()
        val first = holder.bind(MessageHolderKey(ChatTarget.Persisted("chat"), "m")).ticket
        val old = session.update(first.markdownOwner, "prefix\n\n~~~kt\ncode", true)!!
        val second = holder.bind(MessageHolderKey(ChatTarget.Temporary("chat", 2L), "m")).ticket
        val update = session.update(second.markdownOwner, "prefix\n\n~~~kt\ncodeMore", true)!!
        assertTrue(update.resetViews)
        assertFalse(update.incremental)
        assertFalse(holder.isCurrent(first))
        // Actual View clears on reset, so it passes no old holders/blocks.
        val previous = if (update.resetViews) emptyList() else old.blocks
        assertEquals(0, MarkdownBlockReuse.retainedPrefixLength(previous, update.blocks, false))
    }

    @Test fun sixtyFourRealCodeAppendTicksPlanZeroNewTailHoldersAndExactTerminal() {
        val session = MarkdownRenderSession()
        var source = "closed paragraph\n\n~~~kt\n"
        var previous = session.update(owner, source, true)!!.blocks
        var creates = 0
        repeat(64) {
            source += "x"
            val update = session.update(owner, source, true)!!
            assertTrue(update.incremental)
            assertEquals(MarkdownParser.parse(source), update.blocks)
            val keep = MarkdownBlockReuse.retainedPrefixLength(previous, update.blocks, true)
            creates += update.blocks.size - keep
            previous = update.blocks
        }
        assertEquals("unchanged closed block and same-type growing code should not allocate holders", 0, creates)
        val finalSource = source + "\n~~~\n\nDone."
        val terminal = session.update(owner, finalSource, false)!!
        assertEquals(listOf(MarkdownBlock.Paragraph("closed paragraph"), MarkdownBlock.CodeBlock("kt", "x".repeat(64)),
            MarkdownBlock.Paragraph("Done.")), terminal.blocks)
        // Terminal binds exact cursor state, adding only the newly arrived paragraph.
        assertEquals(2, MarkdownBlockReuse.retainedPrefixLength(previous, terminal.blocks, false))
    }

    @Test fun repeatedRealTableRowsPlanNoWholeTableRecreation() {
        val session = MarkdownRenderSession()
        var source = "a | b\n--- | ---"
        var previous = session.update(owner, source, true)!!.blocks
        var creates = 0
        repeat(48) { index ->
            source += "\nrow$index | value$index"
            val update = session.update(owner, source, true)!!
            assertTrue(update.incremental)
            assertEquals(MarkdownParser.parse(source), update.blocks)
            creates += update.blocks.size - MarkdownBlockReuse.retainedPrefixLength(previous, update.blocks, true)
            previous = update.blocks
        }
        assertEquals(48, (previous.single() as MarkdownBlock.Table).rows.size)
        assertEquals("each table row should use existing table holder, not construct a new whole table", 0, creates)
    }
}
