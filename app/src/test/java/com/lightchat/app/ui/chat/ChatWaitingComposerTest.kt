package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.*
import org.junit.Test

class ChatWaitingComposerTest {
    private val target = ChatTarget.Persisted("a")
    private val run = RunIdentity(target,"reply")
    private val draft = ComposerDraft("draft",7,"retained text")

    private fun ordinary(phase: ConversationRunPhase = ConversationRunPhase.RUNNING,
                         collecting: Boolean = false, message: MessageNode? = null): ChatUiState =
        ChatUiState(loaded=true,draftToken=draft.token,activeTarget=target,streaming=true,
            activeRunIdentity=run,
            ordinaryRunStates=listOf(ConversationRunState(run,phase,if(phase==ConversationRunPhase.QUEUED) 2 else null)),
            ordinaryActiveCount=if(phase==ConversationRunPhase.RUNNING) 1 else 0,
            ordinaryQueuedCount=if(phase==ConversationRunPhase.QUEUED) 1 else 0,
            streamingMessageId=if(collecting) run.runId else null,
            messages=listOfNotNull(message))

    private fun reply(content: String="",reasoning: String?=null,status:MessageStatus=MessageStatus.STREAMING) =
        MessageNode(run.runId,target.id,null,Role.ASSISTANT,content=content,reasoningContent=reasoning,status=status)

    @Test fun acceptedFirstDraftShowsSavingBeforeAnyPersistedMessageExists() {
        val state=ChatUiState(loaded=true,draftToken=draft.token,streaming=true,
            firstDraftAttemptId="birth",firstDraftPhase=ConversationRunPhase.RUNNING,ordinaryActiveCount=1)
        val presentation=ChatWaitingRules.present(state)
        assertEquals(ChatWaitPhase.SAVING,presentation?.phase)
        assertEquals("birth",presentation?.owner?.attemptId)
        assertNull(presentation?.owner?.target)
        assertTrue(state.messages.isEmpty())
    }
    @Test fun realQueuedOrdinaryAndBirthHaveWaitingNotFakeStreaming() {
        val queued=ChatWaitingRules.present(ordinary(ConversationRunPhase.QUEUED))
        assertEquals(ChatWaitPhase.QUEUED,queued?.phase)
        assertEquals(2,queued?.queuePosition)
        val birth=ChatUiState(loaded=true,draftToken=draft.token,streaming=true,
            firstDraftAttemptId="birth",firstDraftPhase=ConversationRunPhase.QUEUED,ordinaryQueuedCount=1)
        assertEquals(ChatWaitPhase.QUEUED,ChatWaitingRules.present(birth)?.phase)
    }
    @Test fun ordinaryPreparationImmediatelyShowsProgressBeforeNetworkStart() {
        val p=ChatWaitingRules.present(ordinary())
        assertEquals(ChatWaitPhase.PREPARING,p?.phase)
        assertEquals(run,p?.owner?.run)
    }
    @Test fun realLiveEmptyResponseAndSearchHaveDistinctWaitingLabels() {
        val empty=ordinary(collecting=true,message=reply())
        assertEquals(ChatWaitPhase.FIRST_RESPONSE,ChatWaitingRules.present(empty)?.phase)
        assertEquals(ChatWaitPhase.SEARCHING,ChatWaitingRules.present(empty.copy(searching=true))?.phase)
    }
    @Test fun realFirstAnswerOrReasoningStopsWaitingImmediatelyWithoutTypingDelay() {
        assertNull(ChatWaitingRules.present(ordinary(collecting=true,message=reply(content="first"))))
        assertNull(ChatWaitingRules.present(ordinary(collecting=true,message=reply(reasoning="thinking"))))
    }
    @Test fun terminalCancellingIdleAndOtherChatNeverAnimate() {
        assertNull(ChatWaitingRules.present(ordinary(ConversationRunPhase.CANCELLING)))
        assertNull(ChatWaitingRules.present(ordinary(collecting=true,message=reply(status=MessageStatus.FAILED))))
        assertNull(ChatWaitingRules.present(ordinary().copy(streaming=false)))
        assertNull(ChatWaitingRules.present(ordinary().copy(activeTarget=ChatTarget.Persisted("b"))))
        assertNull(ChatWaitingRules.present(ordinary().copy(loaded=false)))
        assertNull(ChatWaitingRules.present(ordinary().copy(activeRunIdentity=null)))
    }
    @Test fun actualTemporaryPreparationAndEpochHaveOwnWaiting() {
        val temp=ChatTarget.Temporary("tmp",3)
        val state=ChatUiState(loaded=true,draftToken="temp-draft",activeTarget=temp,streaming=true)
        val p=ChatWaitingRules.present(state)
        assertEquals(ChatWaitPhase.PREPARING,p?.phase)
        assertEquals(temp,p?.owner?.target)
        assertNull(ChatWaitingRules.present(state.copy(activeRunIdentity=RunIdentity(ChatTarget.Temporary("tmp",2),"old"))))
    }
    @Test fun targetedStopSuppressesOnlyThatVisibleWaitingOwner() {
        val motion=ChatWaitingMotion()
        val state=ordinary()
        val before=motion.present(state)
        assertEquals(ChatWaitPhase.PREPARING,before?.phase)
        motion.stopped(before)
        assertNull(motion.present(state))
        val other=RunIdentity(target,"new-reply")
        val next=state.copy(activeRunIdentity=other,ordinaryRunStates=listOf(ConversationRunState(other,ConversationRunPhase.RUNNING)))
        assertEquals(other,motion.present(next)?.owner?.run)
    }
    @Test fun backgroundAndReducedMotionNeverRunAnimatedDrawable() {
        val waiting=ChatWaitPresentation(ChatWaitOwner(target,draft.token,run,null),ChatWaitPhase.PREPARING)
        assertTrue(ChatWaitingRules.animate(waiting,true,true))
        assertFalse(ChatWaitingRules.animate(waiting,false,true))
        assertFalse(ChatWaitingRules.animate(waiting,true,false))
        assertFalse(ChatWaitingRules.animate(null,true,true))
    }

    private val scope=ComposerCollapseScope(target,draft.token,draft.revision)
    @Test fun acceptedSynchronousSendHidesImeAndCompactsSameInFlightDraftWithoutClearingText() {
        val collapse=ComposerSendCollapse()
        assertTrue(collapse.acknowledged(true,scope,true))
        assertTrue(collapse.compact(ordinary(),draft))
        assertEquals("retained text",draft.text)
    }
    @Test fun rejectedAndStaleDisplayedSendNeverHideIme() {
        val collapse=ComposerSendCollapse()
        assertFalse(collapse.acknowledged(false,scope,true))
        assertFalse(collapse.acknowledged(true,scope,false))
        assertFalse(collapse.compact(ordinary(),draft))
    }
    @Test fun failureAndNoLongerBusyRestoreFullStillRetainedDraft() {
        val collapse=ComposerSendCollapse()
        assertTrue(collapse.acknowledged(true,scope,true))
        assertFalse(collapse.compact(ordinary().copy(streaming=false),draft))
        assertEquals("retained text",draft.text)
        assertFalse(collapse.compact(ordinary(),draft))
    }
    @Test fun newRevisionOrOwnerInvalidatesOldCollapse() {
        val collapse=ComposerSendCollapse()
        assertTrue(collapse.acknowledged(true,scope,true))
        assertFalse(collapse.compact(ordinary(),draft.copy(revision=8,text="newer")))
        assertTrue(collapse.acknowledged(true,scope,true))
        assertFalse(collapse.compact(ordinary().copy(activeTarget=ChatTarget.Persisted("b")),draft))
        assertTrue(collapse.acknowledged(true,scope,true))
        assertFalse(collapse.compact(ordinary(),draft.copy(token="new-draft",revision=0)))
    }
    @Test fun focusingInputManuallyExpandsItEvenWhileAnAcceptedTurnWaits() {
        val collapse=ComposerSendCollapse()
        assertTrue(collapse.acknowledged(true,scope,true))
        assertTrue(collapse.compact(ordinary(),draft))
        collapse.userFocused()
        assertFalse(collapse.compact(ordinary(),draft))
    }
}
