package com.lightchat.app.ui.chat

import com.lightchat.app.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class OrdinaryRunScreenProjectionTest {
    private val a=ChatTarget.Persisted("a")
    private val b=ChatTarget.Persisted("b")
    private val c=ChatTarget.Persisted("c")
    private val tmp=ChatTarget.Temporary("tmp",3)
    private val runA=RunIdentity(a,"run-a")
    private val runB=RunIdentity(b,"run-b")
    private val runA2=RunIdentity(a,"run-a2")
    private val runningA=ConversationRunState(runA,ConversationRunPhase.RUNNING)
    private val waitingB=ConversationRunState(runB,ConversationRunPhase.QUEUED,2)
    private val stoppingA=ConversationRunState(runA,ConversationRunPhase.CANCELLING)

    private fun state(
        target: ChatTarget?,
        busy: Boolean=false,
        runs: List<ConversationRunState> = emptyList(),
        activeIdentity: RunIdentity?=runs.firstOrNull { it.identity.target==target }?.identity,
        activeCount: Int=runs.count { it.phase==ConversationRunPhase.RUNNING },
        queuedCount: Int=runs.count { it.phase==ConversationRunPhase.QUEUED },
        limit: Int=3,
        canEnter: Boolean=false,
        loaded: Boolean=true,
    )=ChatUiState(
        loaded=loaded,
        activeTarget=target,
        conversation=target?.id?.let { Conversation(it,"",0L,0L) },
        streaming=busy,
        activeRunIdentity=activeIdentity,
        ordinaryRunStates=runs,
        ordinaryActiveCount=activeCount,
        ordinaryQueuedCount=queuedCount,
        ordinaryRunLimit=limit,
        canEnterTemporary=canEnter,
        canImportAttachments=target !is ChatTarget.Temporary,
    )

    @Test fun runningVisibleConversationHasExactRunAndPerHistoryProjection() {
        val snapshot=state(a,true,listOf(runningA,waitingB))
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertEquals(runningA,ui.currentRun)
        assertEquals(mapOf("a" to runningA,"b" to waitingB),ui.historyRuns)
        assertTrue(ui.composerBusy)
        assertEquals(RunStopControl.STOP_RUNNING,ui.stopControl)
        assertEquals(StopScope(a,runA),OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun queuedVisibleConversationShowsActualQueuePositionAndCancelsItsOwnTicket() {
        val snapshot=state(b,true,listOf(runningA,waitingB))
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertEquals(2,ui.currentRun?.queuePosition)
        assertEquals(RunStopControl.CANCEL_QUEUED,ui.stopControl)
        assertEquals(StopScope(b,runB),OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun stoppingConversationCannotBeStoppedTwice() {
        val snapshot=state(a,true,listOf(stoppingA),activeCount=1)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertEquals(RunStopControl.CANCELLING,ui.stopControl)
        assertTrue(ui.composerBusy)
        assertFalse(ui.stopControl.actionable)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun idlePersistedConversationCanSendWhileOtherChatRunsWithoutFakeStop() {
        val snapshot=state(c,false,listOf(runningA,waitingB))
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertFalse(ui.composerBusy)
        assertNull(ui.currentRun)
        assertEquals(RunStopControl.NONE,ui.stopControl)
        assertTrue(ui.showOrdinarySummary)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun firstDraftWaitingForOrdinaryRunsHasNoStopButtonOrCancellation() {
        val snapshot=state(null,true,listOf(runningA,waitingB))
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.firstDraftWaiting)
        assertTrue(ui.composerBusy)
        assertEquals(RunStopControl.NONE,ui.stopControl)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun firstDraftStillWaitsForTerminalCleanupEvenWhenCountsAreZero() {
        val snapshot=state(null,true,listOf(stoppingA),activeCount=0,queuedCount=0)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.firstDraftWaiting)
        assertTrue(ui.showOrdinarySummary)
        assertEquals(RunStopControl.NONE,ui.stopControl)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun staleRenderedRunCannotCancelNewRunForSameConversation() {
        val old=state(a,true,listOf(runningA))
        val latest=state(a,true,listOf(ConversationRunState(runA2,ConversationRunPhase.RUNNING)))
        assertNull(OrdinaryRunScreenRules.stopScope(old,latest))
    }

    @Test fun queuedTicketPromotedToRunningStillAllowsCancelThatExactTicket() {
        val old=state(b,true,listOf(runningA,waitingB))
        val latest=state(b,true,listOf(ConversationRunState(runB,ConversationRunPhase.RUNNING)))
        assertEquals(StopScope(b,runB),OrdinaryRunScreenRules.stopScope(old,latest))
    }

    @Test fun staleRenderedStopCannotCancelDifferentVisibleConversation() {
        val old=state(a,true,listOf(runningA,waitingB))
        val latest=state(b,true,listOf(runningA,waitingB))
        assertNull(OrdinaryRunScreenRules.stopScope(old,latest))
    }

    @Test fun runningToCancellingSameIdentityRefusesAnotherStop() {
        val old=state(a,true,listOf(runningA))
        val latest=state(a,true,listOf(stoppingA),activeCount=1)
        assertNull(OrdinaryRunScreenRules.stopScope(old,latest))
    }

    @Test fun registeredRunWithoutMatchingVisibleIdentityNeverExposesFakeStop() {
        val snapshot=state(a,true,listOf(runningA),activeIdentity=runA2)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.composerBusy)
        assertEquals(RunStopControl.NONE,ui.stopControl)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun legacyFirstMessageOtherChatStillHasItsRealExplicitStopScope() {
        val snapshot=state(b,true,activeIdentity=runA)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertEquals(RunStopControl.LEGACY_OTHER,ui.stopControl)
        assertFalse(ui.showOrdinarySummary)
        assertEquals(StopScope(b,runA),OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun legacyTemporaryPreparationCanStillStopWithExactTarget() {
        val snapshot=state(tmp,true)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertEquals(RunStopControl.LEGACY_CURRENT,ui.stopControl)
        assertFalse(ui.showLimitControl)
        assertEquals(StopScope(tmp,null),OrdinaryRunScreenRules.stopScope(snapshot,snapshot))
    }

    @Test fun authoritativeTempAdmissionGateWinsEvenIfVisiblePersistedChatIdle() {
        val snapshot=state(b,false,listOf(runningA),canEnter=false)
        assertFalse(OrdinaryRunScreenRules.present(snapshot).enableTemporaryEntry)
        assertTrue(OrdinaryRunScreenRules.present(state(b,canEnter=true)).enableTemporaryEntry)
        assertFalse(OrdinaryRunScreenRules.present(state(b,loaded=false,canEnter=true)).enableTemporaryEntry)
    }

    @Test fun historyUsesOnlyPersistedTargetsAndActualPhases() {
        val illegalTemp=ConversationRunState(RunIdentity(ChatTarget.Temporary("a",7),"temp"),ConversationRunPhase.RUNNING)
        val snapshot=state(b,true,listOf(illegalTemp,runningA,waitingB,stoppingA.copy(identity=RunIdentity(c,"r-c"))))
        assertEquals(
            mapOf("a" to runningA,"b" to waitingB,"c" to stoppingA.copy(identity=RunIdentity(c,"r-c"))),
            OrdinaryRunScreenRules.present(snapshot).historyRuns,
        )
    }

    @Test fun trueCountsAreNotClampedToLiveLimitWhenLimitShrinks() {
        // A cancelled queued finalizer can appear in states without owning
        // a running slot, so derive display counts from core counters, not phase totals.
        val snapshot=state(a,true,listOf(runningA,waitingB,stoppingA.copy(identity=RunIdentity(c,"r-c"))),
            activeCount=5,queuedCount=1,limit=2)
        val ui=OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.showOrdinarySummary)
        assertEquals(5,ui.activeCount)
        assertEquals(1,ui.queuedCount)
        assertEquals(2,ui.limit)
    }

    @Test fun runtimeOnlyLimitControlRequiresReadyOrdinaryScreenAndValidRange() {
        val ready=state(a,true,listOf(runningA),limit=3)
        assertTrue(OrdinaryRunScreenRules.present(ready).showLimitControl)
        assertTrue(OrdinaryRunScreenRules.canSetRuntimeLimit(ready,1))
        assertTrue(OrdinaryRunScreenRules.canSetRuntimeLimit(ready,8))
        assertFalse(OrdinaryRunScreenRules.canSetRuntimeLimit(ready,0))
        assertFalse(OrdinaryRunScreenRules.canSetRuntimeLimit(ready,9))
        assertFalse(OrdinaryRunScreenRules.canSetRuntimeLimit(state(tmp,true),3))
        assertFalse(OrdinaryRunScreenRules.canSetRuntimeLimit(state(a,loaded=false),3))
    }
}
