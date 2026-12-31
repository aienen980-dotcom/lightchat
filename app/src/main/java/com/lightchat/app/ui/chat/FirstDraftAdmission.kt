package com.lightchat.app.ui.chat

import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThinkingLevel
import java.util.Collections

internal data class CapturedFirstDraft(
    val attempt: FirstDraftAttempt,
    val command: OrdinaryCommand.Send,
    val pendingAttachments: List<PendingAttachment>,
    val profileId: String,
    val model: ModelInfo,
    val generation: GenerationParams,
    val searchMode: SearchMode,
    val thinkingLevel: ThinkingLevel,
)

/**
 * Immutable preparation input for an unsaved ordinary draft. Candidate IDs
 * identify only the local attempt until the repository commits the full turn.
 * No live UI callback, persisted conversation, provider credential or Job is
 * retained in the admission.
 */
internal class FirstDraftAdmission private constructor(
    private val captured: CapturedFirstDraft,
) {
    fun snapshot(): CapturedFirstDraft? = captured

    /** The committed row IDs must be exactly those belonging to this attempt. */
    fun matchesCommittedReceipt(receipt: FirstDraftCommitReceipt?, committedAttachmentIds: List<String>): Boolean =
        receipt != null && captured.attempt.matches(receipt) &&
            committedAttachmentIds == captured.command.pendingIds

    /**
     * The true transaction receipt authorizes consumption, not a launched
     * coroutine or an allocated slot. Check the original unsaved owner before
     * publishing the new conversation. The composer preserves later revisions
     * and rotates its token, so a late duplicate cannot erase newer input.
     */
    fun acceptCommittedDraft(
        receipt: FirstDraftCommitReceipt?,
        committedAttachmentIds: List<String>,
        visibleTarget: ChatTarget?,
        composer: ComposerDraftSession,
    ): Boolean =
        visibleTarget == null && matchesCommittedReceipt(receipt, committedAttachmentIds) &&
            composer.acceptPersisted(captured.command.draft)

    companion object {
        private fun <T> frozen(values: List<T>): List<T> =
            Collections.unmodifiableList(ArrayList(values))

        fun capture(
            attempt: FirstDraftAttempt,
            command: OrdinaryCommand.Send,
            visibleTarget: () -> ChatTarget?,
            visibleState: () -> ChatUiState,
            visibleDraft: () -> ComposerDraft,
        ): FirstDraftAdmission? {
            val target = visibleTarget()
            val state = visibleState()
            val draft = visibleDraft()
            if (target != null || state.activeTarget != null || state.conversation != null ||
                state.allMessages.isNotEmpty() || state.messages.isNotEmpty() ||
                command.draft != draft || attempt.draftToken != draft.token ||
                attempt.draftRevision != draft.revision
            ) return null
            val pending = state.pendingAttachments
            val ids = pending.map { it.id }
            if (command.pendingIds != ids || ids.any { it.isBlank() } ||
                ids.toSet().size != ids.size ||
                (draft.text.isBlank() && ids.isEmpty())
            ) return null
            val profileId = state.selectedProfileId ?: return null
            val modelId = state.selectedModelId ?: return null
            if (state.profiles.none { it.id == profileId }) return null
            val model = state.modelsByProfile[profileId]?.firstOrNull {
                it.profileId == profileId && it.modelId == modelId
            } ?: return null
            val captured = CapturedFirstDraft(
                attempt = attempt,
                command = command.copy(draft = draft.copy(), pendingIds = frozen(ids)),
                pendingAttachments = frozen(pending.map { it.copy() }),
                profileId = profileId,
                model = model.copy(),
                generation = state.generationParams.copy(),
                searchMode = state.searchMode,
                thinkingLevel = state.thinkingLevel,
            )
            return FirstDraftAdmission(captured)
        }
    }
}
