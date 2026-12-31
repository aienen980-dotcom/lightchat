package com.lightchat.app.ui.chat

import com.lightchat.app.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class FirstDraftRunScreenProjectionTest {
    private val a = ChatTarget.Persisted("a")
    private val runA = RunIdentity(a, "a-run")
    private val runningA = ConversationRunState(runA, ConversationRunPhase.RUNNING)

    private fun state(
        token: String? = "draft-A",
        id: String? = null,
        phase: ConversationRunPhase? = null,
        busy: Boolean = phase != null,
        target: ChatTarget? = null,
        activeIdentity: RunIdentity? = null,
        runs: List<ConversationRunState> = emptyList(),
        active: Int = if (phase == ConversationRunPhase.RUNNING) 1 else runs.size,
        queued: Int = if (phase == ConversationRunPhase.QUEUED) 1 else 0,
        loaded: Boolean = true,
    ) = ChatUiState(
        loaded = loaded, draftToken = token, activeTarget = target, streaming = busy,
        conversation = target?.id?.let { Conversation(it, "", 0L, 0L) },
        activeRunIdentity = activeIdentity, ordinaryRunStates = runs,
        ordinaryActiveCount = active, ordinaryQueuedCount = queued,
        firstDraftAttemptId = id, firstDraftPhase = phase,
    )

    @Test fun idleNewDraftCanSendWhileIndependentConversationRuns() {
        val snapshot = state(runs = listOf(runningA), active = 1)
        val ui = OrdinaryRunScreenRules.present(snapshot)
        assertFalse(ui.composerBusy)
        assertFalse(ui.firstDraftWaiting)
        assertTrue(ui.showOrdinarySummary)
        assertNull(ui.currentRun)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun ownSavingAttemptIsBusyWithExactStopAndNoFakePersistedIdentity() {
        val snapshot = state(id = "birth-A", phase = ConversationRunPhase.RUNNING)
        val ui = OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.composerBusy)
        assertFalse(ui.firstDraftWaiting)
        assertEquals("birth-A", ui.firstDraftAttemptId)
        assertEquals(ConversationRunPhase.RUNNING, ui.firstDraftPhase)
        assertTrue(ui.stopControl.actionable)
        assertNull(ui.currentRun)
        assertTrue(ui.historyRuns.isEmpty())
        assertEquals(StopScope(null, null, "birth-A"), OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun queuedBirthCanCancelOnlyItsOwnAttemptNotOtherRunningChat() {
        val snapshot = state(id = "birth-A", phase = ConversationRunPhase.QUEUED,
            runs = listOf(runningA), active = 1, queued = 1)
        val ui = OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.stopControl.actionable)
        assertEquals(ConversationRunPhase.QUEUED, ui.firstDraftPhase)
        assertEquals(mapOf("a" to runningA), ui.historyRuns)
        assertEquals(StopScope(null, null, "birth-A"), OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun birthPhasePromotionRetainsSameExactCancelScope() {
        val old = state(id = "birth-A", phase = ConversationRunPhase.QUEUED)
        val latest = state(id = "birth-A", phase = ConversationRunPhase.RUNNING)
        assertEquals(StopScope(null, null, "birth-A"), OrdinaryRunScreenRules.stopScope(old, latest))
    }

    @Test fun cancelledQueuedBirthCleanupRemainsVisibleButNotActionableEvenWithZeroCounts() {
        val snapshot = state(id = "birth-A", phase = ConversationRunPhase.CANCELLING, active = 0, queued = 0)
        val ui = OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.composerBusy)
        assertEquals(ConversationRunPhase.CANCELLING, ui.firstDraftPhase)
        assertNotEquals(RunStopControl.NONE, ui.stopControl)
        assertFalse(ui.stopControl.actionable)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun lateStopAfterCancellationIsIgnored() {
        val old = state(id = "birth-A", phase = ConversationRunPhase.RUNNING)
        val latest = state(id = "birth-A", phase = ConversationRunPhase.CANCELLING)
        assertNull(OrdinaryRunScreenRules.stopScope(old, latest))
    }

    @Test fun staleBirthStopCannotCancelANewerAttemptInSameDraft() {
        val old = state(id = "birth-A", phase = ConversationRunPhase.RUNNING, active = 0)
        val latest = state(id = "birth-B", phase = ConversationRunPhase.RUNNING, active = 0)
        assertNull(OrdinaryRunScreenRules.stopScope(old, latest))
    }

    @Test fun oldAttemptButtonCannotCancelAfterDraftTokenChanges() {
        val old = state(token = "draft-A", id = "birth-A", phase = ConversationRunPhase.RUNNING, active = 0)
        val latest = state(token = "draft-B", id = "birth-A", phase = ConversationRunPhase.RUNNING, active = 0)
        assertNull(OrdinaryRunScreenRules.stopScope(old, latest))
    }

    @Test fun bindingToPersistedTargetInvalidatesOldBirthButtonButKeepsRealRunStop() {
        val old = state(id = "birth-A", phase = ConversationRunPhase.RUNNING)
        val latest = state(token = "persisted-A", busy = true, target = a,
            activeIdentity = runA, runs = listOf(runningA))
        assertNull(OrdinaryRunScreenRules.stopScope(old, latest))
        assertNull(OrdinaryRunScreenRules.present(latest).firstDraftAttemptId)
        assertEquals(StopScope(a, runA), OrdinaryRunScreenRules.stopScope(latest, latest))
    }

    @Test fun incompleteBirthSnapshotCannotUseGenericLegacyStop() {
        val snapshot = state(id = "birth-A", phase = null, busy = true)
        assertFalse(OrdinaryRunScreenRules.present(snapshot).stopControl.actionable)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun missingDraftTokenCannotAuthorizeBirthCancellation() {
        val snapshot = state(token = null, id = "birth-A", phase = ConversationRunPhase.RUNNING, active = 0)
        assertFalse(OrdinaryRunScreenRules.present(snapshot).stopControl.actionable)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun loadingScreenCannotAuthorizeBirthCancellation() {
        val snapshot = state(id = "birth-A", phase = ConversationRunPhase.RUNNING, active = 0, loaded = false)
        assertFalse(OrdinaryRunScreenRules.present(snapshot).stopControl.actionable)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }

    @Test fun legacyBusyWaitWithoutOwnIdentityNeverOffersOtherChatStop() {
        val snapshot = state(busy = true, runs = listOf(runningA))
        val ui = OrdinaryRunScreenRules.present(snapshot)
        assertTrue(ui.firstDraftWaiting)
        assertTrue(ui.composerBusy)
        assertEquals(RunStopControl.NONE, ui.stopControl)
        assertNull(OrdinaryRunScreenRules.stopScope(snapshot, snapshot))
    }
}
