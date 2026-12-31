package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageStatus

internal enum class ChatWaitPhase { SAVING, QUEUED, PREPARING, SEARCHING, FIRST_RESPONSE }

internal data class ChatWaitOwner(
    val target: ChatTarget?, val draftToken: String?, val run: RunIdentity?, val attemptId: String?,
)
internal data class ChatWaitPresentation(
    val owner: ChatWaitOwner, val phase: ChatWaitPhase, val queuePosition: Int? = null,
)

/** A single local waiting indicator. Only authoritative visible work can start it. */
internal object ChatWaitingRules {
    fun present(
        state: ChatUiState,
        projection: OrdinaryRunScreenProjection = OrdinaryRunScreenRules.present(state),
    ): ChatWaitPresentation? {
        if (!state.loaded || !state.streaming) return null
        val birth = projection.firstDraftAttemptId
        if (birth != null) {
            val phase = when (projection.firstDraftPhase) {
                ConversationRunPhase.RUNNING -> ChatWaitPhase.SAVING
                ConversationRunPhase.QUEUED -> ChatWaitPhase.QUEUED
                else -> return null
            }
            return ChatWaitPresentation(ChatWaitOwner(null, state.draftToken, null, birth), phase)
        }
        val target = state.activeTarget ?: return null
        val activeRun = state.activeRunIdentity
        if (activeRun != null && activeRun.target != target) return null
        val owner = ChatWaitOwner(target, state.draftToken.takeIf { activeRun == null }, activeRun, null)
        when (target) {
            is ChatTarget.Persisted -> {
                val current = projection.currentRun ?: return null
                if (current.identity != activeRun) return null
                when (current.phase) {
                    ConversationRunPhase.QUEUED -> if (projection.stopControl == RunStopControl.CANCEL_QUEUED) {
                        return ChatWaitPresentation(owner, ChatWaitPhase.QUEUED, current.queuePosition)
                    } else return null
                    ConversationRunPhase.CANCELLING -> return null
                    ConversationRunPhase.RUNNING -> if (projection.stopControl != RunStopControl.STOP_RUNNING) return null
                }
            }
            is ChatTarget.Temporary -> if (projection.stopControl != RunStopControl.LEGACY_CURRENT) return null
        }
        val liveId = state.streamingMessageId
        if (liveId != null && activeRun != null && activeRun.runId != liveId) return null
        val wanted = liveId ?: activeRun?.runId
        val message = wanted?.let { id ->
            state.messages.lastOrNull()?.takeIf { it.id == id } ?: state.messages.firstOrNull { it.id == id }
        }
        // The stream may still own a slot while its terminal message is being
        // persisted; never show waiting again after a result or cancellation.
        if (message != null && (message.status != MessageStatus.PENDING && message.status != MessageStatus.STREAMING ||
                message.content.isNotBlank() || !message.reasoningContent.isNullOrBlank())) return null
        val phase = when {
            liveId == null -> ChatWaitPhase.PREPARING
            message == null -> return null
            state.searching -> ChatWaitPhase.SEARCHING
            else -> ChatWaitPhase.FIRST_RESPONSE
        }
        return ChatWaitPresentation(owner, phase)
    }

    fun animate(waiting: ChatWaitPresentation?, foreground: Boolean, animationsEnabled: Boolean): Boolean =
        waiting != null && foreground && animationsEnabled
}

/** Stops immediately on a user-targeted cancel, without suppressing a different run. */
internal class ChatWaitingMotion {
    private var stoppedOwner: ChatWaitOwner? = null
    fun stopped(waiting: ChatWaitPresentation?) {
        if (waiting != null) stoppedOwner = waiting.owner
    }
    fun present(
        state: ChatUiState,
        projection: OrdinaryRunScreenProjection = OrdinaryRunScreenRules.present(state),
    ): ChatWaitPresentation? {
        val waiting = ChatWaitingRules.present(state, projection)
        if (waiting == null || waiting.owner != stoppedOwner) stoppedOwner = null
        return waiting?.takeUnless { it.owner == stoppedOwner }
    }
}

internal data class ComposerCollapseScope(val target: ChatTarget?, val token: String, val revision: Long)

/**
 * Compact the displayed input only on a real synchronous acceptance. The
 * ViewModel remains the sole owner of text, attachment and commit clearing.
 */
internal class ComposerSendCollapse {
    private var scope: ComposerCollapseScope? = null
    fun acknowledged(accepted: Boolean, attempted: ComposerCollapseScope, stillDisplayed: Boolean): Boolean {
        if (!accepted || !stillDisplayed) return false
        scope = attempted
        return true
    }
    fun userFocused() { scope = null }
    fun compact(state: ChatUiState, draft: ComposerDraft): Boolean {
        val expected = scope ?: return false
        val current = state.loaded && state.streaming && state.activeTarget == expected.target &&
            state.draftToken == expected.token && draft.token == expected.token &&
            draft.revision == expected.revision && state.notice?.kind != NoticeKind.ERROR
        if (!current) scope = null
        return current
    }
}
