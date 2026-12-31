package com.lightchat.app.ui.chat

internal enum class RunStopControl(val actionable: Boolean) {
    NONE(false), LEGACY_CURRENT(true), LEGACY_OTHER(true),
    STOP_RUNNING(true), CANCEL_QUEUED(true), CANCEL_FIRST_DRAFT(true), CANCELLING(false),
}

internal data class OrdinaryRunScreenProjection(
    val currentRun: ConversationRunState?,
    val historyRuns: Map<String, ConversationRunState>,
    val showOrdinarySummary: Boolean,
    val activeCount: Int,
    val queuedCount: Int,
    val limit: Int,
    val firstDraftWaiting: Boolean,
    val composerBusy: Boolean,
    val stopControl: RunStopControl,
    val enableTemporaryEntry: Boolean,
    val showLimitControl: Boolean,
    val firstDraftAttemptId: String? = null,
    val firstDraftPhase: ConversationRunPhase? = null,
)

/** Pure screen projection only; actual run ownership lives in the VM registry. */
internal object OrdinaryRunScreenRules {
    fun present(state: ChatUiState): OrdinaryRunScreenProjection {
        val historyRuns = state.ordinaryRunStates.mapNotNull { run ->
            (run.identity.target as? ChatTarget.Persisted)?.let { it.id to run }
        }.toMap()
        val current = (state.activeTarget as? ChatTarget.Persisted)?.let { historyRuns[it.id] }
        // A cancelled queued request can still be terminalizing its own
        // placeholder while both registry counters are zero.
        val ordinaryWork = historyRuns.isNotEmpty() ||
            state.ordinaryActiveCount > 0 || state.ordinaryQueuedCount > 0
        // Birth is process-only ownership, not a fabricated persisted conversation.
        // Its stop button is valid only when the complete visible scope is present.
        val birthId = state.firstDraftAttemptId?.takeIf {
            it.isNotBlank() && state.loaded && state.activeTarget == null && state.streaming &&
                state.activeRunIdentity == null && !state.draftToken.isNullOrBlank() && state.firstDraftPhase != null
        }
        val birthPhase = state.firstDraftPhase.takeIf { birthId != null }
        // Other ordinary work alone no longer blocks a fresh unsaved draft. A
        // busy state with no visible birth is only a genuine preparation/cleanup wait.
        val firstDraftWaiting = state.activeTarget == null && state.streaming && ordinaryWork && birthId == null
        val legacy = ChatScreenRules.present(
            state.loaded, state.streaming, state.activeTarget, state.activeRunIdentity,
            state.canImportAttachments,
        )
        val stop = when {
            birthPhase == ConversationRunPhase.CANCELLING -> RunStopControl.CANCELLING
            birthId != null -> RunStopControl.CANCEL_FIRST_DRAFT
            // Incomplete or stale birth data must not fall through to generic stop(null,null).
            state.activeTarget == null && (state.firstDraftAttemptId != null || state.firstDraftPhase != null) ->
                RunStopControl.NONE
            current?.phase == ConversationRunPhase.CANCELLING -> RunStopControl.CANCELLING
            current != null && (!state.streaming || state.activeRunIdentity != current.identity) ->
                RunStopControl.NONE
            current?.phase == ConversationRunPhase.QUEUED -> RunStopControl.CANCEL_QUEUED
            current?.phase == ConversationRunPhase.RUNNING -> RunStopControl.STOP_RUNNING
            ordinaryWork || !state.streaming -> RunStopControl.NONE
            // A legacy preparation/cleanup elsewhere may make a persisted
            // screen busy before there is a provable identity to stop. Do
            // not show a stop button for that ambiguous non-local work.
            state.activeTarget is ChatTarget.Persisted && state.activeRunIdentity == null ->
                RunStopControl.NONE
            legacy.otherChatGenerating -> RunStopControl.LEGACY_OTHER
            else -> RunStopControl.LEGACY_CURRENT
        }
        return OrdinaryRunScreenProjection(
            currentRun = current,
            historyRuns = historyRuns,
            showOrdinarySummary = state.loaded && ordinaryWork,
            activeCount = state.ordinaryActiveCount,
            queuedCount = state.ordinaryQueuedCount,
            limit = state.ordinaryRunLimit,
            firstDraftWaiting = firstDraftWaiting,
            composerBusy = state.streaming || current != null || firstDraftWaiting,
            stopControl = stop,
            enableTemporaryEntry = state.loaded && state.activeTarget !is ChatTarget.Temporary &&
                state.canEnterTemporary,
            showLimitControl = state.loaded && state.activeTarget !is ChatTarget.Temporary,
            firstDraftAttemptId = birthId,
            firstDraftPhase = birthPhase,
        )
    }

    fun stopScope(rendered: ChatUiState, latest: ChatUiState): StopScope? {
        val shown = present(rendered)
        val now = present(latest)
        if (!shown.stopControl.actionable || !now.stopControl.actionable ||
            rendered.activeTarget != latest.activeTarget
        ) return null
        if (shown.firstDraftAttemptId != null || now.firstDraftAttemptId != null) {
            val birthId = shown.firstDraftAttemptId ?: return null
            if (birthId != now.firstDraftAttemptId || rendered.activeTarget != null ||
                latest.activeTarget != null || rendered.draftToken.isNullOrBlank() ||
                rendered.draftToken != latest.draftToken) return null
            // Queued -> running preserves this reservation identity; cancellation or
            // binding to a real persisted conversation invalidates the former button.
            return StopScope(null, null, firstDraftAttemptId = birthId)
        }
        val oldRun = shown.currentRun
        val newRun = now.currentRun
        if (oldRun != null || newRun != null) {
            if (oldRun == null || newRun == null || oldRun.identity != newRun.identity ||
                rendered.activeRunIdentity != oldRun.identity || latest.activeRunIdentity != newRun.identity
            ) return null
            // Promotion from queued to running preserves this exact identity.
            return StopScope(oldRun.identity.target, oldRun.identity)
        }
        return ChatScreenRules.stopScope(
            rendered.activeTarget, rendered.activeRunIdentity, rendered.streaming,
            latest.activeTarget, latest.activeRunIdentity, latest.streaming,
        )
    }

    fun canSetRuntimeLimit(state: ChatUiState, value: Int): Boolean =
        present(state).showLimitControl &&
            value in ConversationRunRegistry.MIN_LIMIT..ConversationRunRegistry.MAX_LIMIT
}
