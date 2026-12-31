package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.network.DispatchPermit
import java.util.Collections

internal sealed interface OrdinaryCommand {
    data class Send(val draft: ComposerDraft, val pendingIds: List<String>) : OrdinaryCommand
    data class Regenerate(val sourceId: String) : OrdinaryCommand
    data class Edit(val sourceId: String, val newText: String) : OrdinaryCommand
}

internal data class CapturedOrdinaryRun(
    val identity: RunIdentity,
    val conversation: Conversation,
    val command: OrdinaryCommand,
    val nodes: List<MessageNode>,
    /** Parent of the new user node, or existing parent user for regeneration. */
    val parentId: String?,
    val parentPath: List<MessageNode>,
    val source: MessageNode?,
    val pendingAttachments: List<PendingAttachment>,
    val profileId: String,
    val model: ModelInfo,
    val generation: GenerationParams,
    val searchMode: SearchMode,
    val thinkingLevel: ThinkingLevel,
)

/**
 * Capture the ordinary user's selected branch, options, and draft once at
 * admission, without retaining any live UI callback or profile credential.
 * The caller releases this snapshot after preparing its fixed request.
 */
internal class OrdinaryRunAdmission private constructor(
    private val captured: CapturedOrdinaryRun,
) {
    val identity: RunIdentity get() = captured.identity
    fun snapshot(): CapturedOrdinaryRun = captured

    /** Receipt must refer to this exact committed run and the original composer owner. */
    fun acceptCommittedDraft(
        delivery: RunIdentity,
        visibleTarget: ChatTarget?,
        committed: Boolean,
        composer: ComposerDraftSession,
    ): Boolean {
        val send = captured.command as? OrdinaryCommand.Send ?: return false
        if (!committed || delivery != identity || visibleTarget != identity.target) return false
        return composer.acceptPersisted(send.draft)
    }

    companion object {
        fun capture(
            identity: RunIdentity,
            command: OrdinaryCommand,
            visibleTarget: () -> ChatTarget?,
            visibleState: () -> ChatUiState,
            visibleDraft: () -> ComposerDraft,
        ): OrdinaryRunAdmission? {
            val data = readVisible(identity, command, visibleTarget(), visibleState(), visibleDraft())
                ?: return null
            return OrdinaryRunAdmission(freeze(data))
        }

        private fun <T> frozen(values: List<T>): List<T> =
            Collections.unmodifiableList(ArrayList(values))

        private fun snapshotNode(node: MessageNode): MessageNode =
            node.copy(attachmentIds = frozen(node.attachmentIds))

        private fun freeze(data: CapturedOrdinaryRun): CapturedOrdinaryRun {
            val command = when (val original = data.command) {
                is OrdinaryCommand.Send -> original.copy(
                    draft = original.draft.copy(), pendingIds = frozen(original.pendingIds),
                )
                is OrdinaryCommand.Regenerate -> original.copy()
                is OrdinaryCommand.Edit -> original.copy()
            }
            // Copy nested attachment-id lists too, not only the outer raw tree.
            // Paths are copied separately to preserve their exact order.
            return data.copy(
                conversation = data.conversation.copy(),
                command = command,
                nodes = frozen(data.nodes.map(::snapshotNode)),
                parentPath = frozen(data.parentPath.map(::snapshotNode)),
                source = data.source?.let(::snapshotNode),
                pendingAttachments = frozen(data.pendingAttachments.map { it.copy() }),
                model = data.model.copy(),
                generation = data.generation.copy(),
            )
        }

        private fun readVisible(
            identity: RunIdentity,
            command: OrdinaryCommand,
            target: ChatTarget?,
            state: ChatUiState,
            draft: ComposerDraft,
        ): CapturedOrdinaryRun? {
            val persisted = identity.target as? ChatTarget.Persisted ?: return null
            if (target != persisted || state.activeTarget is ChatTarget.Temporary) return null
            val conversation = state.conversation?.takeIf { it.id == persisted.id } ?: return null
            val nodes = state.allMessages
            if (nodes.any { it.conversationId != persisted.id }) return null
            val profileId = state.selectedProfileId ?: return null
            val modelId = state.selectedModelId ?: return null
            if (state.profiles.none { it.id == profileId }) return null
            val model = state.modelsByProfile[profileId]?.firstOrNull {
                it.profileId == profileId && it.modelId == modelId
            } ?: return null
            val parent: String?
            val path: List<MessageNode>
            val source: MessageNode?
            val attachments: List<PendingAttachment>
            when (command) {
                is OrdinaryCommand.Send -> {
                    if (command.draft != draft ||
                        command.pendingIds != state.pendingAttachments.map { it.id } ||
                        (command.draft.text.isBlank() && command.pendingIds.isEmpty())) return null
                    path = ConversationTree.activePath(nodes, conversation.activeLeafId)
                    if (conversation.activeLeafId != null && path.lastOrNull()?.id != conversation.activeLeafId) return null
                    parent = path.lastOrNull()?.id
                    source = null
                    attachments = state.pendingAttachments
                }
                is OrdinaryCommand.Regenerate -> {
                    source = nodes.firstOrNull { it.id == command.sourceId && it.role == Role.ASSISTANT }
                        ?: return null
                    parent = source.parentId ?: return null
                    path = ConversationTree.activePath(nodes, parent)
                    if (path.lastOrNull()?.let { it.id == parent && it.role == Role.USER } != true) return null
                    attachments = emptyList()
                }
                is OrdinaryCommand.Edit -> {
                    if (command.newText.isBlank()) return null
                    source = nodes.firstOrNull { it.id == command.sourceId && it.role == Role.USER }
                        ?: return null
                    parent = source.parentId
                    path = parent?.let { ConversationTree.activePath(nodes, it) }.orEmpty()
                    if (parent != null && path.lastOrNull()?.id != parent) return null
                    attachments = emptyList()
                }
            }
            return CapturedOrdinaryRun(identity, conversation, command, nodes, parent, path, source, attachments,
                profileId, model, state.generationParams, state.searchMode, state.thinkingLevel)
        }
    }
}

internal data class PreparedRunStart<out W>(val identity: RunIdentity, val work: W)
internal enum class PreparedRunCancellation { NOT_STARTED, RUNNING, ALREADY_CANCELLED, WRONG_IDENTITY }

/**
 * Main-dispatcher-only readiness/admission interlock. Durable preparation and
 * registry promotion may arrive in either order. Only their matching identity
 * can dispatch once. Revocation is also carried by the actual HTTP permit.
 */
internal class PreparedRunGate<W : Any>(val identity: RunIdentity) {
    val permit = DispatchPermit()
    var started: Boolean = false
        private set
    private var cancelled = false
    private var isAdmitted = false
    private var waiting: W? = null

    fun admitted(delivery: RunIdentity): PreparedRunStart<W>? {
        if (delivery != identity || cancelled || started || permit.revoked) return null
        isAdmitted = true
        return maybeStart()
    }

    fun prepared(delivery: RunIdentity, work: W): PreparedRunStart<W>? {
        if (delivery != identity || cancelled || started || permit.revoked || waiting != null) return null
        waiting = work
        return maybeStart()
    }

    private fun maybeStart(): PreparedRunStart<W>? {
        if (!isAdmitted || cancelled || started || permit.revoked) return null
        val work = waiting ?: return null
        waiting = null
        started = true
        return PreparedRunStart(identity, work)
    }

    fun cancel(delivery: RunIdentity): PreparedRunCancellation {
        if (delivery != identity) return PreparedRunCancellation.WRONG_IDENTITY
        if (cancelled) return PreparedRunCancellation.ALREADY_CANCELLED
        cancelled = true
        permit.revoke()
        waiting = null
        return if (started) PreparedRunCancellation.RUNNING else PreparedRunCancellation.NOT_STARTED
    }
}
