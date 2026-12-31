package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ChatContext
import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.network.DispatchPermit
import java.util.UUID

internal sealed interface TemporaryCommand {
    data class Send(val draft: ComposerDraft, val pendingIds: List<String>) : TemporaryCommand
    data class Regenerate(val messageId: String) : TemporaryCommand
    data class Edit(val messageId: String, val newText: String) : TemporaryCommand
}

internal enum class TemporaryRefusal {
    CLOSED_OR_BUSY,
    STALE_DRAFT,
    ATTACHMENTS_UNSUPPORTED,
    EMPTY_MESSAGE,
    SOURCE_NOT_AVAILABLE,
    INVALID_BUDGET,
    EMPTY_CONTEXT,
    SAVE_FAILED,
}

internal sealed interface TemporaryPreparation {
    data class Ready(
        val identity: RunIdentity,
        val placeholder: MessageNode,
        val context: ChatContext,
        val permit: DispatchPermit,
    ) : TemporaryPreparation

    data class Refused(val reason: TemporaryRefusal) : TemporaryPreparation
}

/**
 * Prepares the three user-triggered temporary text operations against the
 * owner's own RAM tree. A temporary target is never converted to a persisted
 * conversation id. A committed user draft survives later preparation
 * failure; only a valid assistant placeholder acquires the run permit.
 */
internal class TemporaryChatWorkflow(
    private val storage: ChatSessionStorage,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val session get() = storage.temporary
    private fun refused(reason: TemporaryRefusal) = TemporaryPreparation.Refused(reason)

    suspend fun prepare(
        target: ChatTarget.Temporary,
        command: TemporaryCommand,
        profileId: String,
        modelId: String,
        maxInputTokens: Int,
        maxMessages: Int?,
        now: Long,
    ): TemporaryPreparation {
        if (!session.canPrepare(target)) return refused(TemporaryRefusal.CLOSED_OR_BUSY)
        if (maxInputTokens <= 0 || (maxMessages != null && maxMessages <= 0)) {
            return refused(TemporaryRefusal.INVALID_BUDGET)
        }
        if (command is TemporaryCommand.Send) {
            if (command.pendingIds.isNotEmpty()) return refused(TemporaryRefusal.ATTACHMENTS_UNSUPPORTED)
            if (session.draft(target)?.token != command.draft.token) return refused(TemporaryRefusal.STALE_DRAFT)
            if (command.draft.text.isBlank()) return refused(TemporaryRefusal.EMPTY_MESSAGE)
        }
        if (command is TemporaryCommand.Edit && command.newText.isBlank()) {
            return refused(TemporaryRefusal.EMPTY_MESSAGE)
        }

        val snapshot = storage.read(target)
            ?: return refused(TemporaryRefusal.CLOSED_OR_BUSY)
        if (!session.canPrepare(target)) return refused(TemporaryRefusal.CLOSED_OR_BUSY)
        val nodes = snapshot.messages
        val user: MessageNode?
        val parent: String
        val path: List<MessageNode>
        when (command) {
            is TemporaryCommand.Send -> {
                user = userNode(target, snapshot.path.lastOrNull()?.id, command.draft.text.trim(),
                    nextTime(nodes, now))
                if (!storage.commitUser(target, command.draft, user)) return refused(TemporaryRefusal.SAVE_FAILED)
                parent = user.id
                path = snapshot.path + user
            }
            is TemporaryCommand.Edit -> {
                val source = nodes.firstOrNull { it.id == command.messageId && it.role == Role.USER }
                    ?: return refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE)
                if (source.attachmentIds.isNotEmpty()) return refused(TemporaryRefusal.ATTACHMENTS_UNSUPPORTED)
                val parentPath = source.parentId?.let { ConversationTree.activePath(nodes, it) }.orEmpty()
                user = userNode(target, source.parentId, command.newText.trim(), nextTime(nodes, now))
                parent = user.id
                path = parentPath + user
            }
            is TemporaryCommand.Regenerate -> {
                val source = nodes.firstOrNull { it.id == command.messageId && it.role == Role.ASSISTANT }
                    ?: return refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE)
                parent = source.parentId ?: return refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE)
                if (nodes.none { it.id == parent && it.role == Role.USER }) {
                    return refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE)
                }
                user = null
                path = ConversationTree.activePath(nodes, parent)
            }
        }
        if (path.any { it.attachmentIds.isNotEmpty() }) return refused(TemporaryRefusal.ATTACHMENTS_UNSUPPORTED)
        val context = ContextBudget.buildContext(path, maxInputTokens = maxInputTokens, maxMessages = maxMessages)
        if (context.messages.isEmpty()) return refused(TemporaryRefusal.EMPTY_CONTEXT)
        if (command is TemporaryCommand.Edit && user != null && !storage.append(target, user)) {
            return refused(TemporaryRefusal.SAVE_FAILED)
        }
        val placeholder = MessageNode(
            id = idFactory(), conversationId = target.id, parentId = parent, role = Role.ASSISTANT,
            profileId = profileId, modelId = modelId, status = MessageStatus.STREAMING,
            createdAt = nextTime(nodes + listOfNotNull(user), now), updatedAt = now,
        )
        val identity = session.appendAndBeginRun(target, placeholder)
            ?: return refused(TemporaryRefusal.SAVE_FAILED)
        val permit = checkNotNull(session.dispatchPermit(identity))
        return TemporaryPreparation.Ready(identity, placeholder, context, permit)
    }

    private fun userNode(target: ChatTarget.Temporary, parent: String?, text: String, time: Long) =
        MessageNode(idFactory(), target.id, parent, Role.USER, text, status = MessageStatus.COMPLETED,
            createdAt = time, updatedAt = time)

    private fun nextTime(nodes: List<MessageNode>, now: Long): Long =
        maxOf(now, (nodes.maxOfOrNull { it.createdAt } ?: (now - 1L)) + 1L)
}
