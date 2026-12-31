package com.lightchat.app.ui.chat

import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.Attachment
import com.lightchat.app.data.ConversationRepository
import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.network.DispatchPermit

internal data class SessionTreeSnapshot(
    val conversation: Conversation,
    val messages: List<MessageNode>,
) {
    val path: List<MessageNode>
        get() = ConversationTree.activePath(messages, conversation.activeLeafId)
}

/**
 * Main-dispatcher-only, process-local tree and composer scope.
 * The session does not have a repository or a file writer. Closing drops the
 * whole owner; stale targets cannot obtain or recreate its state.
 */
internal class TemporaryChatSession {
    private class Owner(
        val target: ChatTarget.Temporary,
        var conversation: Conversation,
        val draft: ComposerDraftSession = ComposerDraftSession(),
        val messages: LinkedHashMap<String, MessageNode> = LinkedHashMap(),
        var foreground: Boolean = true,
        var run: RunIdentity? = null,
        var permit: DispatchPermit? = null,
        var revoked: Boolean = false,
    )

    private var epoch = 0L
    private var owner: Owner? = null

    fun open(id: String, now: Long): ChatTarget.Temporary {
        require(id.isNotBlank())
        val target = ChatTarget.Temporary(id, ++epoch)
        // Revoke the old owner's actual network admission before discarding it.
        owner?.permit?.revoke()
        // Never inherit the previous ordinary or temporary composer or tree.
        owner = Owner(target, Conversation(id, "", now, now))
        return target
    }

    private fun current(value: ChatTarget.Temporary): Owner? = owner?.takeIf { it.target == value }

    fun close(value: ChatTarget.Temporary): Boolean {
        val state = current(value) ?: return false
        state.permit?.revoke()
        owner = null
        return true
    }

    fun isCurrent(value: ChatTarget.Temporary): Boolean = current(value) != null

    fun canPrepare(value: ChatTarget.Temporary): Boolean =
        current(value)?.let { it.foreground && it.run == null } == true

    fun draft(value: ChatTarget.Temporary): ComposerDraft? = current(value)?.draft?.current

    fun updateDraft(value: ChatTarget.Temporary, text: String): Boolean {
        val state = current(value) ?: return false
        state.draft.updateText(text)
        return true
    }

    fun acceptDraft(value: ChatTarget.Temporary, attempted: ComposerDraft): Boolean =
        current(value)?.draft?.acceptPersisted(attempted) == true

    fun read(value: ChatTarget.Temporary): SessionTreeSnapshot? {
        val state = current(value) ?: return null
        return SessionTreeSnapshot(state.conversation, state.messages.values.toList())
    }

    private fun validNew(state: Owner, node: MessageNode): Boolean =
        node.conversationId == state.target.id &&
            node.id.isNotBlank() && node.id !in state.messages &&
            node.role != Role.SYSTEM &&
            node.attachmentIds.isEmpty() &&
            (node.parentId == null || node.parentId in state.messages) &&
            (node.role != Role.ASSISTANT || state.messages[node.parentId]?.role == Role.USER)

    private fun insert(state: Owner, node: MessageNode) {
        state.messages[node.id] = node
        state.conversation = state.conversation.copy(
            activeLeafId = node.id, updatedAt = maxOf(state.conversation.updatedAt, node.updatedAt),
        )
    }

    /** Only a committed user node may advance its draft token; preserve newer edits. */
    fun commitUser(value: ChatTarget.Temporary, attempted: ComposerDraft, node: MessageNode): Boolean {
        val state = current(value) ?: return false
        if (!state.foreground || node.role != Role.USER ||
            !state.draft.isCurrent(attempted.token) || !validNew(state, node)) return false
        insert(state, node)
        state.draft.acceptPersisted(attempted)
        return true
    }

    /** The first internal phase is text-only; durable attachment rows are never accepted. */
    fun append(value: ChatTarget.Temporary, node: MessageNode): Boolean {
        val state = current(value) ?: return false
        if (!state.foreground || !validNew(state, node)) return false
        insert(state, node)
        return true
    }

    fun selectBranch(value: ChatTarget.Temporary, id: String): Boolean {
        val state = current(value) ?: return false
        if (id !in state.messages || state.run != null) return false
        val leaf = ConversationTree.deepestDescendant(state.messages.values.toList(), id)
        state.conversation = state.conversation.copy(activeLeafId = leaf.id)
        return true
    }

    /** All operations are synchronous on the session owner's dispatcher. */
    fun appendAndBeginRun(value: ChatTarget.Temporary, placeholder: MessageNode): RunIdentity? {
        val state = current(value) ?: return null
        if (!canPrepare(value) || !validNew(state, placeholder) ||
            placeholder.role != Role.ASSISTANT ||
            placeholder.status !in setOf(MessageStatus.PENDING, MessageStatus.STREAMING)) return null
        insert(state, placeholder)
        return beginRun(value, placeholder.id)
    }

    fun beginRun(value: ChatTarget.Temporary, runId: String): RunIdentity? {
        val state = current(value) ?: return null
        val placeholder = state.messages[runId] ?: return null
        if (!state.foreground || state.run != null || placeholder.role != Role.ASSISTANT ||
            placeholder.status !in setOf(MessageStatus.PENDING, MessageStatus.STREAMING)) return null
        state.revoked = false
        state.permit = DispatchPermit()
        return RunIdentity(value, runId).also { state.run = it }
    }

    /**
     * Revocation stops admission immediately. Keep the old slot until its own
     * cancellation/finalizer can commit the partial text into the still-open
     * session. Foreground restoration never re-enables that old identity.
     */
    fun setForeground(value: ChatTarget.Temporary, foreground: Boolean): RunIdentity? {
        val state = current(value) ?: return null
        state.foreground = foreground
        if (foreground || state.run == null) return null
        val firstRevocation = !state.revoked
        state.revoked = true
        state.permit?.revoke()
        return state.run.takeIf { firstRevocation }
    }

    private fun matching(identity: RunIdentity): Owner? =
        (identity.target as? ChatTarget.Temporary)?.let { current(it) }
            ?.takeIf { it.run == identity }

    /** The matching run's actual HTTP token; no other owner can retrieve it. */
    fun dispatchPermit(identity: RunIdentity): DispatchPermit? = matching(identity)?.permit

    fun mayDispatch(identity: RunIdentity): Boolean =
        matching(identity)?.let { it.foreground && !it.revoked } == true

    fun stop(identity: RunIdentity): Boolean {
        val state = matching(identity) ?: return false
        state.revoked = true
        state.permit?.revoke()
        return true
    }

    fun release(identity: RunIdentity): Boolean {
        val state = matching(identity) ?: return false
        state.permit?.revoke()
        state.run = null
        state.permit = null
        state.revoked = false
        return true
    }

    /** Only the owner's original assistant can be finalized, with its original tree position. */
    fun finish(identity: RunIdentity, node: MessageNode): Boolean {
        val state = matching(identity) ?: return false
        val before = state.messages[identity.runId] ?: return false
        if (node.id != before.id || node.conversationId != state.target.id ||
            node.parentId != before.parentId || node.role != Role.ASSISTANT ||
            node.createdAt != before.createdAt || node.attachmentIds != before.attachmentIds ||
            node.status in setOf(MessageStatus.PENDING, MessageStatus.STREAMING)) return false
        state.messages[node.id] = node
        state.conversation = state.conversation.copy(updatedAt = maxOf(state.conversation.updatedAt, node.updatedAt))
        // The placeholder was selected at insertion. Never force another branch
        // selection here; preserve the current valid leaf.
        release(identity)
        return true
    }
}

/**
 * Typed dispatch before an actual repository operation. Neither unknown nor
 * expired temporary targets may fall through to an ordinary id lookup.
 */
internal class ChatSessionStorage(
    private val repo: ConversationRepository,
    val temporary: TemporaryChatSession,
) {
    suspend fun read(target: ChatTarget): SessionTreeSnapshot? = when (target) {
        is ChatTarget.Temporary -> temporary.read(target)
        is ChatTarget.Persisted -> {
            val row = repo.getConversation(target.id)
            if (row == null) null else SessionTreeSnapshot(row, repo.messages(row.id))
        }
    }

    suspend fun commitUser(
        target: ChatTarget,
        attempted: ComposerDraft,
        node: MessageNode,
        attachments: List<Attachment> = emptyList(),
    ): Boolean = when (target) {
        is ChatTarget.Temporary -> attachments.isEmpty() && temporary.commitUser(target, attempted, node)
        is ChatTarget.Persisted -> append(target, node, attachments)
    }

    suspend fun append(target: ChatTarget, node: MessageNode, attachments: List<Attachment> = emptyList()): Boolean =
        when (target) {
            is ChatTarget.Temporary -> attachments.isEmpty() && temporary.append(target, node)
            is ChatTarget.Persisted -> {
                if (node.conversationId != target.id) false else {
                    if (node.role == Role.USER) repo.insertMessageWithAttachments(node, attachments)
                    else repo.insertMessage(node)
                    repo.setActiveLeaf(target.id, node.id)
                    true
                }
            }
        }

    suspend fun selectBranch(target: ChatTarget, id: String): Boolean = when (target) {
        is ChatTarget.Temporary -> temporary.selectBranch(target, id)
        is ChatTarget.Persisted -> {
            val nodes = repo.messages(target.id)
            if (nodes.none { it.id == id }) false else {
                repo.setActiveLeaf(target.id, ConversationTree.deepestDescendant(nodes, id).id)
                true
            }
        }
    }

    suspend fun finish(identity: RunIdentity, node: MessageNode): Boolean = when (val target = identity.target) {
        is ChatTarget.Temporary -> temporary.finish(identity, node)
        is ChatTarget.Persisted -> {
            if (node.id != identity.runId || node.conversationId != target.id) false else {
                repo.updateMessage(node)
                repo.setActiveLeaf(target.id, node.id)
                true
            }
        }
    }

    suspend fun <T> persistedOnly(target: ChatTarget, action: suspend (ChatTarget.Persisted) -> T): T? =
        when (target) {
            is ChatTarget.Temporary -> null
            is ChatTarget.Persisted -> action(target)
        }
}
