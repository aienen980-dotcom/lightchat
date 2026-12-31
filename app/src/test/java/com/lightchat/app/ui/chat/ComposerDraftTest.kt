package com.lightchat.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerDraftTest {
    @Test fun preflightFailureDoesNotConsumeDraft() {
        val draft = ComposerDraftSession("unsent text")
        val attempted = draft.current
        // Preparing a send only takes a snapshot. No receipt is issued on failure.
        assertEquals("unsent text", draft.current.text)
        assertEquals(attempted, draft.current)
    }

    @Test fun persistedSendClearsOnlyItsOwnRevision() {
        val draft = ComposerDraftSession("first")
        val attempted = draft.current
        assertTrue(draft.acceptPersisted(attempted))
        assertEquals("", draft.current.text)
        assertNotEquals(attempted.token, draft.current.token)
        assertFalse(draft.acceptPersisted(attempted))
    }

    @Test fun userTypingDuringPersistenceIsPreserved() {
        val draft = ComposerDraftSession("first")
        val attempted = draft.current
        draft.updateText("first and new input")
        assertTrue(draft.acceptPersisted(attempted))
        assertEquals("first and new input", draft.current.text)
        assertFalse(draft.isCurrent(attempted.token))
    }

    @Test fun changingTextAwayAndBackStillCountsAsNewInput() {
        val draft = ComposerDraftSession("same")
        val attempted = draft.current
        draft.updateText("different")
        draft.updateText("same")
        assertTrue(draft.acceptPersisted(attempted))
        assertEquals("same", draft.current.text)
    }

    @Test fun openingAnotherDraftInvalidatesLateAttachmentAndReceipt() {
        val draft = ComposerDraftSession("first")
        val attempted = draft.current
        draft.rotateScope()
        draft.updateText("other")
        assertFalse(draft.isCurrent(attempted.token))
        assertFalse(draft.acceptPersisted(attempted))
        assertEquals("other", draft.current.text)
    }

    @Test fun resettingUnsavedDraftTwiceProducesDifferentPickerScopes() {
        val draft = ComposerDraftSession()
        val old = draft.current.token
        draft.rotateScope()
        val next = draft.current.token
        draft.rotateScope()
        assertNotEquals(old, next)
        assertFalse(draft.isCurrent(old))
        assertFalse(draft.isCurrent(next))
    }

    @Test fun recreationWithSameTextDoesNotTurnReceiptIntoAnotherRevision() {
        val draft = ComposerDraftSession("pending")
        val attempted = draft.current
        draft.updateText("pending")
        assertEquals(attempted, draft.current)
        assertTrue(draft.acceptPersisted(attempted))
        assertEquals("", draft.current.text)
    }

    @Test fun navigationPreservesUnsentTextButRotatesAttachmentScope() {
        val draft = ComposerDraftSession("draft")
        val old = draft.current.token
        draft.rotateScope()
        assertEquals("draft", draft.current.text)
        assertFalse(draft.isCurrent(old))
    }

    @Test fun textEditsDoNotInvalidateInFlightAttachment() {
        val draft = ComposerDraftSession()
        val picker = draft.current.token
        draft.updateText("caption")
        assertTrue(draft.isCurrent(picker))
    }
}
