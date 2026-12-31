package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThinkingLevel
import org.junit.Assert.*
import org.junit.Test

class FirstDraftAdmissionTest {
    private class Fixture(text:String="first question") {
        val composer=ComposerDraftSession(text)
        val pending=mutableListOf(PendingAttachment("pending-a","a.jpg","image/jpeg",12L,"private-a"))
        val pendingIds=mutableListOf("pending-a")
        val initialDraft=composer.current
        val attempt=FirstDraftAttempt("attempt",initialDraft.token,initialDraft.revision,
            "candidate","run","user","assistant")
        val model=ModelInfo("p","m",contextWindow=8000)
        val generation=GenerationParams(temperature=0.4,maxOutputTokens=300,contextLimit=4000)
        var visible:ChatTarget?=null
        var state=ChatUiState(
            profiles=listOf(ApiProfile(id="p",apiKey=null)),
            modelsByProfile=mapOf("p" to listOf(model)),
            selectedProfileId="p",selectedModelId="m",
            generationParams=generation,searchMode=SearchMode.ON,thinkingLevel=ThinkingLevel.HIGH,
            pendingAttachments=pending,
        )
        var targetReads=0
        var stateReads=0
        var draftReads=0
        fun command()=OrdinaryCommand.Send(composer.current,pendingIds)
        fun capture(a:FirstDraftAttempt=attempt,c:OrdinaryCommand.Send=command()) =
            FirstDraftAdmission.capture(a,c,{targetReads++;visible},{stateReads++;state},{draftReads++;composer.current})
        fun admitted(a:FirstDraftAttempt=attempt,c:OrdinaryCommand.Send=command()):FirstDraftAdmission {
            val result=capture(a,c)
            assertNotNull("valid first-draft capture",result)
            return checkNotNull(result)
        }
        fun snapshot(admission:FirstDraftAdmission):CapturedFirstDraft {
            val result=admission.snapshot()
            assertNotNull("captured request must not consult a changed owner",result)
            return checkNotNull(result)
        }
        fun receipt()=FirstDraftCommitReceipt(attempt.attemptId,
            RunIdentity(ChatTarget.Persisted(attempt.candidateConversationId),attempt.runId),
            attempt.userMessageId,attempt.assistantMessageId)
        fun changeModelAndOptions() {
            state=state.copy(profiles=listOf(ApiProfile(id="other")),modelsByProfile=mapOf("other" to listOf(ModelInfo("other","x"))),
                selectedProfileId="other",selectedModelId="x",
                generationParams=GenerationParams(maxOutputTokens=1),searchMode=SearchMode.OFF,thinkingLevel=ThinkingLevel.AUTO)
        }
    }

    @Test fun firstDraftRetainsSelectedModelAndParametersWhenVisibleSelectionChanges() {
        val f=Fixture()
        val a=f.admitted()
        f.changeModelAndOptions()
        val snapshot=f.snapshot(a)
        assertEquals(f.attempt,snapshot.attempt)
        assertEquals("p",snapshot.profileId)
        assertEquals(f.model,snapshot.model)
        assertEquals(f.generation,snapshot.generation)
        assertEquals(SearchMode.ON,snapshot.searchMode)
        assertEquals(ThinkingLevel.HIGH,snapshot.thinkingLevel)
        assertEquals("first question",snapshot.command.draft.text)
    }

    @Test fun firstDraftSnapshotDoesNotReadDifferentConversationAfterNavigation() {
        val f=Fixture()
        val a=f.admitted()
        f.visible=ChatTarget.Persisted("different")
        f.composer.rotateScope()
        f.composer.updateText("other private draft")
        f.state=f.state.copy(conversation=Conversation("different","Different",1L,2L),
            allMessages=listOf(MessageNode("foreign","different",null,Role.USER,"other history")),
            pendingAttachments=emptyList())
        f.changeModelAndOptions()
        val s=f.snapshot(a)
        assertEquals(f.initialDraft,s.command.draft)
        assertEquals(listOf("pending-a"),s.pendingAttachments.map { it.id })
        assertEquals("p",s.profileId)
    }

    @Test fun pendingMetadataAndCommandIdsAreDefensiveCopiesNotLiveLists() {
        val f=Fixture()
        val a=f.admitted()
        f.pending.clear()
        f.pendingIds.clear()
        val s=f.snapshot(a)
        assertEquals(listOf("pending-a"),s.pendingAttachments.map{it.id})
        assertEquals("private-a",s.pendingAttachments.single().localPath)
        assertEquals(listOf("pending-a"),s.command.pendingIds)
    }

    @Test fun sourceSnapshotCallbacksAreReadOnceAndNeverRetainedForLaterPreparation() {
        val f=Fixture()
        val a=f.admitted()
        repeat(4){f.snapshot(a)}
        assertEquals(1,f.targetReads)
        assertEquals(1,f.stateReads)
        assertEquals(1,f.draftReads)
    }

    @Test fun staleAttemptRevisionOrOwnerCannotReserveUsingCurrentCommand() {
        val f=Fixture()
        f.composer.updateText("new revision")
        assertNull(f.capture(f.attempt,f.command()))
        val wrongOwner=f.attempt.copy(draftToken="wrong",draftRevision=f.composer.current.revision)
        assertNull(f.capture(wrongOwner,f.command()))
        assertEquals("new revision",f.composer.current.text)
    }

    @Test fun persistedOrTemporaryVisibleOwnerAndStaleCommandAreNotFirstDrafts() {
        val f=Fixture()
        f.visible=ChatTarget.Temporary("temp",1L)
        assertNull(f.capture())
        f.visible=ChatTarget.Persisted("persisted")
        assertNull(f.capture())
        f.visible=null
        assertNull(f.capture(c=OrdinaryCommand.Send(f.initialDraft.copy(token="old"),f.pendingIds)))
        assertEquals(f.initialDraft,f.composer.current)
    }

    @Test fun inconsistentGhostHistoryOrForeignModelCannotBeCapturedAsNewDraft() {
        val f=Fixture()
        val base=f.state
        f.state=base.copy(allMessages=listOf(MessageNode("ghost","foreign",null,Role.USER,"ghost")))
        assertNull(f.capture())
        f.state=base.copy(activeTarget=ChatTarget.Temporary("hidden",1L))
        assertNull(f.capture())
        f.state=base.copy(modelsByProfile=mapOf("p" to listOf(ModelInfo("foreign","m"))))
        assertNull(f.capture())
    }

    @Test fun wrongDurableRunOrUserOrAssistantReceiptCannotEraseOriginalComposer() {
        val f=Fixture()
        val a=f.admitted()
        val good=f.receipt()
        val wrong=listOf(
            good.copy(attemptId="other"),
            good.copy(identity=RunIdentity(ChatTarget.Persisted("other"),good.identity.runId)),
            good.copy(identity=RunIdentity(good.identity.target,"other")),
            good.copy(identity=RunIdentity(ChatTarget.Temporary("candidate",1L),good.identity.runId)),
            good.copy(userMessageId="other"),good.copy(assistantMessageId="other"),
        )
        for (receipt in wrong) {
            assertFalse(a.matchesCommittedReceipt(receipt,listOf("pending-a")))
            assertFalse(a.acceptCommittedDraft(receipt,listOf("pending-a"),null,f.composer))
            assertEquals(f.initialDraft,f.composer.current)
        }
    }

    @Test fun missingDuplicateOrForeignCommittedAttachmentIdsCannotConsumeDraft() {
        val f=Fixture()
        val a=f.admitted()
        for (ids in listOf(emptyList(),listOf("pending-a","pending-a"),listOf("foreign"))) {
            assertFalse(a.matchesCommittedReceipt(f.receipt(),ids))
            assertFalse(a.acceptCommittedDraft(f.receipt(),ids,null,f.composer))
            assertEquals(f.initialDraft,f.composer.current)
        }
        assertTrue(a.matchesCommittedReceipt(f.receipt(),listOf("pending-a")))
    }

    @Test fun actualReceiptDoesNotConsumeSameTokenOnAnotherVisibleTarget() {
        val f=Fixture()
        val a=f.admitted()
        assertFalse(a.acceptCommittedDraft(f.receipt(),listOf("pending-a"),ChatTarget.Persisted("other"),f.composer))
        assertEquals(f.initialDraft,f.composer.current)
        assertFalse(a.acceptCommittedDraft(f.receipt(),listOf("pending-a"),ChatTarget.Temporary("temp",1L),f.composer))
        assertEquals(f.initialDraft,f.composer.current)
    }

    @Test fun missingDurableReceiptNeverClearsDraftEvenIfAttachmentListLooksComplete() {
        val f=Fixture()
        val a=f.admitted()
        assertFalse(a.matchesCommittedReceipt(null,listOf("pending-a")))
        assertFalse(a.acceptCommittedDraft(null,listOf("pending-a"),null,f.composer))
        assertEquals(f.initialDraft,f.composer.current)
    }

    @Test fun exactCommittedReceiptPreservesLaterTextRevisionAndConsumesOnlyOnce() {
        val f=Fixture()
        val a=f.admitted()
        f.composer.updateText("later unsent text")
        assertTrue(a.acceptCommittedDraft(f.receipt(),listOf("pending-a"),null,f.composer))
        assertEquals("later unsent text",f.composer.current.text)
        assertNotEquals(f.initialDraft.token,f.composer.current.token)
        assertFalse(a.acceptCommittedDraft(f.receipt(),listOf("pending-a"),null,f.composer))
        assertEquals("later unsent text",f.composer.current.text)
    }

    @Test fun attachmentOnlyDraftIsValidButEmptySubmissionIsNot() {
        val f=Fixture("")
        val a=f.admitted()
        assertEquals("",f.snapshot(a).command.draft.text)
        assertEquals(listOf("pending-a"),f.snapshot(a).command.pendingIds)
        f.pending.clear();f.pendingIds.clear()
        assertNull(f.capture())
        assertEquals("",f.composer.current.text)
    }
}
