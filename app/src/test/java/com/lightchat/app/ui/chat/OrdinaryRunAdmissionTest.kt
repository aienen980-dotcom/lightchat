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

class OrdinaryRunAdmissionTest {
    private class Fixture {
        val target = ChatTarget.Persisted("a")
        val identity = RunIdentity(target,"request-a")
        val composer = ComposerDraftSession("first draft")
        val userAttachments = mutableListOf("original-row")
        val oldUser = MessageNode("u","a",null,Role.USER,"old question",attachmentIds=userAttachments)
        val oldReply = MessageNode("r","a","u",Role.ASSISTANT,"old answer")
        val nodes = mutableListOf(oldUser,oldReply)
        val pending = mutableListOf(PendingAttachment("p1","img.png","image/png",5L,"private/path"))
        val pendingIds = mutableListOf("p1")
        val model = ModelInfo("p","m",contextWindow=8000)
        val generation = GenerationParams(temperature=0.4,maxOutputTokens=321,contextLimit=4000)
        var visible: ChatTarget? = target
        var state = ChatUiState(
            conversation=Conversation("a","A",1L,2L,activeLeafId="r"),
            allMessages=nodes,
            profiles=listOf(ApiProfile(id="p",apiKey=null)),
            modelsByProfile=mapOf("p" to listOf(model)),
            selectedProfileId="p",selectedModelId="m",
            generationParams=generation,searchMode=SearchMode.ON,thinkingLevel=ThinkingLevel.HIGH,
            pendingAttachments=pending,
        )
        fun send() = OrdinaryCommand.Send(composer.current,pendingIds)
        fun capture(command: OrdinaryCommand=send(), run: RunIdentity=identity) =
            OrdinaryRunAdmission.capture(run,command,{visible},{state},{composer.current})
        fun admitted(command: OrdinaryCommand=send()): OrdinaryRunAdmission {
            val result=capture(command)
            assertNotNull("valid admission",result)
            return checkNotNull(result)
        }
        fun snapshot(admission: OrdinaryRunAdmission):CapturedOrdinaryRun {
            val result=admission.snapshot()
            assertNotNull("admitted request must retain its own state",result)
            return checkNotNull(result)
        }
        fun switchToOther() {
            visible=ChatTarget.Persisted("b")
            composer.rotateScope()
            composer.updateText("other draft")
            state=state.copy(conversation=Conversation("b","B",3L,4L,activeLeafId="b-user"),
                allMessages=listOf(MessageNode("b-user","b",null,Role.USER,"other private sentinel")),
                profiles=listOf(ApiProfile(id="other")),modelsByProfile=mapOf("other" to listOf(ModelInfo("other","x"))),
                selectedProfileId="other",selectedModelId="x",generationParams=GenerationParams(maxOutputTokens=3),
                searchMode=SearchMode.OFF,thinkingLevel=ThinkingLevel.AUTO,pendingAttachments=emptyList())
        }
    }

    @Test fun queuedSendUsesCapturedOrdinaryConversationDraftParentProfileAndParametersAfterSwitch() {
        val f=Fixture()
        val admission=f.admitted()
        f.switchToOther()
        val snap=f.snapshot(admission)
        assertEquals(f.identity,snap.identity);assertEquals("a",snap.conversation.id)
        assertEquals("r",snap.parentId)
        assertEquals(listOf("u","r"),snap.parentPath.map { it.id })
        assertEquals(listOf("old question","old answer"),snap.nodes.map { it.content })
        assertEquals("first draft",(snap.command as OrdinaryCommand.Send).draft.text)
        assertEquals(f.model,snap.model);assertEquals("p",snap.profileId)
        assertEquals(f.generation,snap.generation)
        assertEquals(SearchMode.ON,snap.searchMode)
        assertEquals(ThinkingLevel.HIGH,snap.thinkingLevel)
        assertEquals(listOf("p1"),snap.pendingAttachments.map{it.id})
    }

    @Test fun snapshotDefensivelyCopiesNodesAttachmentIdsAndPendingLists() {
        val f=Fixture()
        val admission=f.admitted()
        val first=f.snapshot(admission)
        f.userAttachments.add("later-row")
        f.nodes.add(MessageNode("later","a","r",Role.USER,"later content"))
        f.pending.clear()
        f.pendingIds.clear()
        assertEquals(listOf("u","r"),first.nodes.map { it.id })
        assertEquals(listOf("original-row"),first.nodes.first().attachmentIds)
        assertEquals(listOf("original-row"),first.parentPath.first().attachmentIds)
        assertEquals(listOf("p1"),first.pendingAttachments.map{it.id})
        assertEquals(listOf("p1"),(first.command as OrdinaryCommand.Send).pendingIds)
        assertEquals(first,f.snapshot(admission))
    }

    @Test fun capturedRegenerateAndEditKeepOriginalRoleSourceAndParentAfterVisibleSwitch() {
        val regen=Fixture()
        val r=regen.admitted(OrdinaryCommand.Regenerate("r"))
        regen.switchToOther()
        val re=regen.snapshot(r)
        assertEquals("u",re.parentId);assertEquals("r",re.source?.id)
        assertEquals(listOf("u"),re.parentPath.map{it.id})
        assertTrue(re.pendingAttachments.isEmpty())
        val edit=Fixture()
        val e=edit.admitted(OrdinaryCommand.Edit("u","modified"))
        edit.switchToOther()
        val ed=edit.snapshot(e)
        assertNull(ed.parentId)
        assertEquals("u",ed.source?.id)
        assertEquals("modified",(ed.command as OrdinaryCommand.Edit).newText)
        assertTrue(ed.parentPath.isEmpty())
    }

    @Test fun invalidCrossConversationOrTemporaryOrRoleOrDraftRefuseWithoutMutatingComposer() {
        val f=Fixture()
        val draft=f.composer.current
        assertNull(f.capture(run=RunIdentity(ChatTarget.Temporary("a",1L),"temp")))
        assertNull(f.capture(run=RunIdentity(ChatTarget.Persisted("b"),"wrong")))
        assertNull(f.capture(OrdinaryCommand.Regenerate("u")))
        assertNull(f.capture(OrdinaryCommand.Edit("r","bad")))
        assertNull(f.capture(OrdinaryCommand.Send(draft.copy(token="stale"),listOf("p1"))))
        assertNull(f.capture(OrdinaryCommand.Send(draft,listOf("wrong-attachment"))))
        assertEquals(draft,f.composer.current)
        f.nodes.add(MessageNode("foreign","b",null,Role.USER,"foreign"))
        assertNull(f.capture())
    }

    @Test fun staleRunReceiptCannotClearSameScopeNewerOrOriginalComposer() {
        val f=Fixture()
        val admission=f.admitted()
        val old=f.composer.current
        val stale=RunIdentity(f.target,"unrelated")
        assertFalse(admission.acceptCommittedDraft(stale,f.target,true,f.composer))
        assertEquals(old,f.composer.current)
    }

    @Test fun sameTokenOnDifferentVisibleOwnerCannotAcceptReceiptEvenAfterActualCommit() {
        val f=Fixture()
        val admission=f.admitted()
        val old=f.composer.current
        assertFalse(admission.acceptCommittedDraft(f.identity,ChatTarget.Persisted("b"),true,f.composer))
        assertEquals(old,f.composer.current)
    }

    @Test fun realReceiptOnlyAfterDurableCommitAndDoesNotEraseNewRevision() {
        val f=Fixture()
        val admission=f.admitted()
        val initial=f.composer.current
        assertFalse(admission.acceptCommittedDraft(f.identity,f.target,false,f.composer))
        assertEquals(initial,f.composer.current)
        f.composer.updateText("new unsent")
        assertTrue(admission.acceptCommittedDraft(f.identity,f.target,true,f.composer))
        assertEquals("new unsent",f.composer.current.text)
        assertNotEquals(initial.token,f.composer.current.token)
        assertFalse(admission.acceptCommittedDraft(f.identity,f.target,true,f.composer))
    }

    @Test fun queuePreparedWorkCannotStartUntilExactPromotionAndRetainsOriginalSnapshot() {
        val f=Fixture()
        val registry=ConversationRunRegistry<OrdinaryRunAdmission>(initialLimit=1)
        val first=RunIdentity(ChatTarget.Persisted("b"),"request-b")
        val a=f.admitted()
        assertTrue(registry.submit(first,a) is RunAdmission.Started)
        assertEquals(RunAdmission.Queued(f.identity,1),registry.submit(f.identity,a))
        val captured=f.snapshot(a)
        val gate=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        assertNull(gate.prepared(f.identity,captured))
        assertFalse(gate.started)
        f.switchToOther()
        val promotion=registry.complete(first).started.single()
        assertEquals(f.identity,promotion.identity)
        assertSame(a,promotion.payload)
        assertEquals(PreparedRunStart(f.identity,captured),gate.admitted(promotion.identity))
        assertTrue(gate.started)
        assertEquals(captured,f.snapshot(a))
    }

    @Test fun readyAndAdmitCanArriveEitherOrderButOnlyOwnIdentityGetsOneStart() {
        val f=Fixture()
        val captured=f.snapshot(f.admitted())
        val stale=RunIdentity(f.target,"stale")
        val first=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        assertNull(first.admitted(stale))
        assertNull(first.prepared(f.identity,captured))
        assertNull(first.admitted(stale))
        assertEquals(PreparedRunStart(f.identity,captured),first.admitted(f.identity))
        assertNull(first.admitted(f.identity))
        assertNull(first.prepared(f.identity,captured))
        val second=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        assertNull(second.admitted(f.identity))
        assertNull(second.prepared(stale,captured))
        assertEquals(PreparedRunStart(f.identity,captured),second.prepared(f.identity,captured))
    }

    @Test fun cancelQueuedPreparedRunRevokesPermitWithoutStartingAndCannotBePromotedLater() {
        val f=Fixture()
        val captured=f.snapshot(f.admitted())
        val gate=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        assertNull(gate.prepared(f.identity,captured))
        assertEquals(PreparedRunCancellation.NOT_STARTED,gate.cancel(f.identity))
        assertTrue(gate.permit.revoked)
        assertNull(gate.admitted(f.identity))
        assertNull(gate.prepared(f.identity,captured))
        assertFalse(gate.started)
    }

    @Test fun cancellingStartedRunDoesNotRevokeAnotherOwnerAndStaleCancelIgnored() {
        val f=Fixture()
        val captured=f.snapshot(f.admitted())
        val a=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        val other=RunIdentity(ChatTarget.Persisted("b"),f.identity.runId)
        val b=PreparedRunGate<CapturedOrdinaryRun>(other)
        a.admitted(f.identity)
        assertEquals(PreparedRunStart(f.identity,captured),a.prepared(f.identity,captured))
        assertEquals(PreparedRunCancellation.WRONG_IDENTITY,b.cancel(f.identity))
        assertEquals(PreparedRunCancellation.RUNNING,a.cancel(f.identity))
        assertTrue(a.permit.revoked)
        assertFalse(b.permit.revoked)
        assertEquals(PreparedRunCancellation.ALREADY_CANCELLED,a.cancel(f.identity))
    }

    @Test fun cancelBeforePreparationDoesNotAdmitOrStartLater() {
        val f=Fixture()
        val gate=PreparedRunGate<CapturedOrdinaryRun>(f.identity)
        assertEquals(PreparedRunCancellation.NOT_STARTED,gate.cancel(f.identity))
        val capture=f.snapshot(f.admitted())
        assertNull(gate.admitted(f.identity))
        assertNull(gate.prepared(f.identity,capture))
        assertFalse(gate.started)
        assertTrue(gate.permit.revoked)
    }
}
