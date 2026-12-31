package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import com.lightchat.app.network.WireImage
import org.junit.Assert.*
import org.junit.Test

class OrdinaryInputGateTest {
    private val empty=MessageNode("new","c",null,Role.USER,"")

    @Test fun estimatedImageWithoutActualBytesCannotCommitAttachmentOnlyDraft() {
        val c=ContextBudget.buildContext(listOf(empty),imageCountByMessageId=mapOf("new" to 1))
        assertTrue(c.messages.isNotEmpty())
        assertFalse(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
    @Test fun estimatedDocumentWithoutActualTextCannotCommitAttachmentOnlyDraft() {
        val c=ContextBudget.buildContext(listOf(empty),documentCountByMessageId=mapOf("new" to 1),
            documentTokenEstimatesByMessageId=mapOf("new" to listOf(100)))
        assertTrue(c.messages.isNotEmpty())
        assertFalse(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
    @Test fun emptyEncodedImageIsNotActualPayload() {
        val c=ContextBudget.buildContext(listOf(empty),imagesByMessageId=mapOf("new" to listOf(WireImage("image/jpeg",""))))
        assertTrue(c.messages.isNotEmpty())
        assertFalse(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
    @Test fun retainedOlderHistoryCannotStandInForMissingNewUser() {
        val c=ContextBudget.buildContext(listOf(MessageNode("old","c",null,Role.USER,"older"),empty))
        assertTrue(c.messages.isNotEmpty())
        assertFalse(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
    @Test fun actualTextRemainsValidDespiteDamagedHistoricalAttachment() {
        val old=empty.copy(id="old")
        val current=empty.copy(parentId="old",content="new question")
        val c=ContextBudget.buildContext(listOf(old,current),imageCountByMessageId=mapOf("old" to 1))
        assertTrue(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
    @Test fun imageOnlyWithNonemptyMaterializedBytesRemainsEligible() {
        val c=ContextBudget.buildContext(listOf(empty),imagesByMessageId=mapOf("new" to listOf(WireImage("image/jpeg","Zg=="))))
        assertTrue(OrdinaryInputGate.hasActualNewestUser(c,"new"))
    }
}
