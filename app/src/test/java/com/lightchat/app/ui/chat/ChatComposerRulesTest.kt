package com.lightchat.app.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatComposerRulesTest {

    @Test
    fun `send allows text only or images only but not neither`() {
        assertTrue(ChatComposerRules.canSend("hello", 0))
        assertTrue(ChatComposerRules.canSend("", 1))
        assertTrue(ChatComposerRules.canSend("   ", 2))
        assertFalse(ChatComposerRules.canSend("", 0))
        assertFalse(ChatComposerRules.canSend("  \n ", 0))
    }

    @Test
    fun `pending attachments are capped at four`() {
        assertTrue(ChatComposerRules.canAddAttachment(0))
        assertTrue(ChatComposerRules.canAddAttachment(3))
        assertFalse(ChatComposerRules.canAddAttachment(4))
        assertFalse(ChatComposerRules.canAddAttachment(5))
    }
}
