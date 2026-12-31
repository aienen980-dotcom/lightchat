package com.lightchat.app.markdown

import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.MessageHolderBinding
import com.lightchat.app.ui.chat.MessageHolderKey
import org.junit.Assert.*
import org.junit.Test

class MarkdownRenderOwnershipTest {
    private val a = MessageHolderKey(ChatTarget.Persisted("chat-a"),"msg-a")
    private val b = MessageHolderKey(ChatTarget.Persisted("chat-b"),"msg-b")
    private val closedCode = "~~~kt\nval answer = 42\n~~~"

    @Test fun identicalMarkdownInAnotherMessageMustNotKeepOldInteractiveViews() {
        val holder = MessageHolderBinding()
        val renderer = MarkdownRenderSession()
        val old = holder.bind(a).ticket
        val first = renderer.update(old.markdownOwner,closedCode,false)!!
        assertEquals(MarkdownBlock.CodeBlock("kt","val answer = 42"), first.blocks.single())
        val next = holder.bind(b).ticket
        val updated = renderer.update(next.markdownOwner,closedCode,false)
        assertNotNull("another message with identical content cannot be a no-op",updated)
        assertTrue(updated!!.resetViews)
        assertNotSame(first.blocks.single(),updated.blocks.single())
        assertFalse(renderer.isCurrent(old.markdownOwner))
        assertTrue(renderer.isCurrent(next.markdownOwner))
    }

    @Test fun equalCodePrefixInDifferentMessagesMustRebuildEvenWhenSuffixDiffers() {
        val holder = MessageHolderBinding()
        val renderer = MarkdownRenderSession()
        val old = holder.bind(a).ticket
        val first = renderer.update(old.markdownOwner,closedCode+"\n\nOld tail",false)!!
        val next = holder.bind(b).ticket
        val updated = renderer.update(next.markdownOwner,closedCode+"\n\nNew tail",false)!!
        // Existing structural prefix policy would preserve the interactive code view.
        assertEquals(1,MarkdownBlockReuse.commonPrefixLength(first.blocks,updated.blocks))
        assertTrue("owner scope must override equal-prefix view reuse",updated.resetViews)
        assertEquals(MarkdownBlock.Paragraph("New tail"),updated.blocks.last())
    }

    @Test fun newMessageBeginningWithPreviousSourceMustNotReuseItsParseCache() {
        val holder = MessageHolderBinding()
        val renderer = MarkdownRenderSession()
        val old = holder.bind(a).ticket
        val source = closedCode+"\n\nbase"
        val first = renderer.update(old.markdownOwner,source,false)!!
        val next = holder.bind(b).ticket
        val updated = renderer.update(next.markdownOwner,source+" tail",true)!!
        assertFalse("different owner's raw prefix is not a stream append",updated.incremental)
        assertTrue(updated.resetViews)
        assertNotSame(first.blocks.first(),updated.blocks.first())
        assertEquals(MarkdownBlock.Paragraph("base tail"),updated.blocks.last())
    }

    @Test fun unownedPlainRendererToOwnedMessageResetsIdenticalText() {
        val renderer=MarkdownRenderSession()
        renderer.update(null,closedCode,false)
        val ticket=MessageHolderBinding().bind(a).ticket
        val changed=renderer.update(ticket.markdownOwner,closedCode,false)
        assertNotNull(changed)
        assertTrue(changed!!.resetViews)
    }

    @Test fun ownedMessageToStandaloneRendererResetsIdenticalText() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        renderer.update(ticket.markdownOwner,closedCode,false)
        val changed=renderer.update(null,closedCode,false)
        assertNotNull(changed)
        assertTrue(changed!!.resetViews)
    }

    @Test fun emptyTextInDifferentOwnerStillInvalidatesOldRenderLifetime() {
        val renderer=MarkdownRenderSession()
        val holder=MessageHolderBinding()
        val old=holder.bind(a).ticket
        renderer.update(old.markdownOwner,"",true)
        val next=holder.bind(b).ticket
        val changed=renderer.update(next.markdownOwner,"",true)
        assertNotNull(changed)
        assertTrue(changed!!.resetViews)
        assertFalse(renderer.isCurrent(old.markdownOwner))
    }

    @Test fun sameOwnerIdenticalMarkdownAndCursorRemainsNoOp() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        renderer.update(ticket.markdownOwner,closedCode,false)
        assertNull(renderer.update(ticket.markdownOwner,closedCode,false))
    }

    @Test fun sameOwnerVerifiedAppendRetainsStableCodeBlockInstance() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        val source=closedCode+"\n\nintro"
        val first=renderer.update(ticket.markdownOwner,source,true)!!
        val next=renderer.update(ticket.markdownOwner,source+" tail",true)!!
        assertFalse(next.resetViews)
        assertTrue(next.incremental)
        assertSame(first.blocks.first(),next.blocks.first())
        assertEquals(MarkdownBlock.Paragraph("intro tail"),next.blocks.last())
    }

    @Test fun sameOwnerCursorChangePreservesOriginalParseResult() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        val first=renderer.update(ticket.markdownOwner,closedCode,true)!!
        val stop=renderer.update(ticket.markdownOwner,closedCode,false)!!
        assertFalse(stop.resetViews)
        assertFalse(stop.incremental)
        assertSame(first.blocks.single(),stop.blocks.single())
    }

    @Test fun sameOwnerNonAppendEditStillUsesExistingEqualPrefixViewPolicy() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        val first=renderer.update(ticket.markdownOwner,closedCode+"\n\nOne",false)!!
        val next=renderer.update(ticket.markdownOwner,closedCode+"\n\nTwo",false)!!
        assertFalse(next.resetViews)
        assertFalse(next.incremental)
        assertEquals(1,MarkdownBlockReuse.commonPrefixLength(first.blocks,next.blocks))
    }

    @Test fun explicitRecycleClearDropsParserAndRenderSnapshotEvenIfTextIdentical() {
        val renderer=MarkdownRenderSession()
        val ticket=MessageHolderBinding().bind(a).ticket
        val first=renderer.update(ticket.markdownOwner,closedCode,false)!!
        renderer.clear()
        assertFalse(renderer.isCurrent(ticket.markdownOwner))
        val next=renderer.update(ticket.markdownOwner,closedCode,false)!!
        assertFalse(next.incremental)
        assertNotSame(first.blocks.single(),next.blocks.single())
    }

    @Test fun changedMessageRequiresClearingHiddenReasoningRawAndPreviousListeners() {
        val holder=MessageHolderBinding()
        holder.bind(a)
        // Even if the newly bound message has a collapsed reasoning block and
        // structurally identical body, its previous holder fields need reset.
        assertTrue(holder.bind(b).resetFields)
    }

    @Test fun temporaryEpochIsPartOfFullOwnerEvenForSameMessageId() {
        val holder=MessageHolderBinding()
        val old=holder.bind(MessageHolderKey(ChatTarget.Temporary("temp",1),"same"))
        val next=holder.bind(MessageHolderKey(ChatTarget.Temporary("temp",2),"same"))
        assertNotSame(old.ticket,next.ticket)
        assertTrue(next.resetFields)
        assertFalse(holder.isCurrent(old.ticket))
    }

    @Test fun persistedAndTemporarySameStringIdAreDistinctOwners() {
        val holder=MessageHolderBinding()
        val old=holder.bind(MessageHolderKey(ChatTarget.Persisted("id"),"same"))
        val next=holder.bind(MessageHolderKey(ChatTarget.Temporary("id",1),"same"))
        assertNotSame(old.ticket,next.ticket)
        assertTrue(next.resetFields)
    }

    @Test fun recyclingBoundHolderRequiresActualFieldAndListenerClear() {
        val holder=MessageHolderBinding()
        holder.bind(a)
        assertTrue(holder.recycle())
        assertFalse(holder.recycle())
    }

    @Test fun sameOwnerTicksDoNotRecreateInteractiveStateOrClearFields() {
        val holder=MessageHolderBinding()
        val first=holder.bind(a)
        assertFalse(first.resetFields)
        val next=holder.bind(MessageHolderKey(ChatTarget.Persisted("chat-a"),"msg-a"))
        assertSame(first.ticket,next.ticket)
        assertFalse(next.resetFields)
        assertTrue(holder.isCurrent(first.ticket))
    }

    @Test fun delayedTicketCannotActAfterAtoBtoAOrRecyclerRecycle() {
        val holder=MessageHolderBinding()
        val first=holder.bind(a).ticket
        val middle=holder.bind(b).ticket
        val next=holder.bind(a).ticket
        assertNotSame(first,next)
        assertFalse(holder.isCurrent(first))
        assertFalse(holder.isCurrent(middle))
        assertTrue(holder.isCurrent(next))
        holder.recycle()
        assertFalse(holder.isCurrent(next))
        val rebound=holder.bind(a).ticket
        assertNotSame(next,rebound)
        assertFalse(holder.isCurrent(next))
        assertTrue(holder.isCurrent(rebound))
    }
}
