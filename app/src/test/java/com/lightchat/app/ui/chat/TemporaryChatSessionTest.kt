package com.lightchat.app.ui.chat

import com.lightchat.app.data.ConversationRepository
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TemporaryChatSessionTest {
    private class RecordingRepository : ConversationRepository {
        val calls = ArrayList<String>()
        val original = Conversation("same", "Ordinary title", 1L, 2L, activeLeafId = "ordinary")
        val originalNode = MessageNode("ordinary", "same", null, Role.USER, content = "ordinary_private_sentinel")
        var row = original
        val nodes = linkedMapOf(originalNode.id to originalNode)
        override suspend fun listConversations(): List<Conversation> {
            calls += "list"; return listOf(row)
        }
        override suspend fun getConversation(id: String): Conversation? {
            calls += "get"; return row.takeIf { it.id == id }
        }
        override suspend fun createConversation(title: String, profileId: String?, modelId: String?): Conversation =
            error("Unexpected create")
        override suspend fun deleteConversation(id: String) { error("Unexpected delete") }
        override suspend fun renameConversation(id: String, title: String) { error("Unexpected rename") }
        override suspend fun updateConversationModel(id: String, profileId: String?, modelId: String?) {
            error("Unexpected model update")
        }
        override suspend fun setActiveLeaf(conversationId: String, messageId: String?) {
            calls += "leaf"; row = row.copy(activeLeafId = messageId)
        }
        override suspend fun messages(conversationId: String): List<MessageNode> {
            calls += "messages"; return nodes.values.filter { it.conversationId == conversationId }
        }
        override suspend fun message(id: String): MessageNode? {
            calls += "message"; return nodes[id]
        }
        override suspend fun insertMessage(message: MessageNode) {
            calls += "insert"; nodes[message.id] = message
        }
        override suspend fun insertMessageWithAttachments(message: MessageNode, attachments: List<Attachment>) {
            calls += "insertWithAttachments"; nodes[message.id] = message
        }
        override suspend fun updateMessage(message: MessageNode) { calls += "update"; nodes[message.id] = message }
        override suspend fun markStaleStreamingAsInterrupted(now: Long): Int { calls += "interrupt"; return 0 }
    }

    private class Fixture {
        val repo = RecordingRepository()
        val session = TemporaryChatSession()
        val storage = ChatSessionStorage(repo, session)
        // Deliberate textual collision: typed storage domains must not alias.
        val target = session.open("same", 30L)
        fun user(id: String, parent: String? = null) =
            MessageNode(id, target.id, parent, Role.USER, content = "temporary-$id", createdAt = 30L)
        fun assistant(id: String, parent: String) =
            MessageNode(id, target.id, parent, Role.ASSISTANT, status = MessageStatus.STREAMING, createdAt = 31L)
        fun noDurableSideEffects() {
            assertEquals(emptyList<String>(), repo.calls)
            assertEquals(repo.original, repo.row)
            assertEquals(listOf(repo.originalNode), repo.nodes.values.toList())
        }
    }

    @Test fun newTemporaryTreeCannotReadEvenMatchingOrdinaryId() = runBlocking {
        val f = Fixture()
        val snapshot = requireNotNull(f.storage.read(f.target))
        assertEquals(emptyList<MessageNode>(), snapshot.messages)
        assertNull(snapshot.conversation.activeLeafId)
        assertTrue(snapshot.path.isEmpty())
        f.noDurableSideEffects()
    }

    @Test fun commitUserIsInRamAndPreservesNewerDraftRevision() = runBlocking {
        val f = Fixture()
        f.session.updateDraft(f.target, "first")
        val attempted = requireNotNull(f.session.draft(f.target))
        f.session.updateDraft(f.target, "second")
        val node = f.user("u").copy(content = attempted.text)
        assertTrue(f.storage.commitUser(f.target, attempted, node))
        assertEquals("second", f.session.draft(f.target)?.text)
        assertNotEquals(attempted.token, f.session.draft(f.target)?.token)
        f.noDurableSideEffects()
        val view = requireNotNull(f.storage.read(f.target))
        assertEquals(listOf(node), view.messages)
        assertEquals("u", view.conversation.activeLeafId)
        f.noDurableSideEffects()
    }

    @Test fun originalBranchAndRegeneratedSiblingRemainIndependent() = runBlocking {
        val f = Fixture()
        val u = f.user("u")
        val a = f.assistant("a", "u")
        val b = f.assistant("b", "u")
        assertTrue(f.storage.append(f.target, u))
        assertTrue(f.storage.append(f.target, a))
        assertTrue(f.storage.append(f.target, b))
        assertEquals(listOf(u, b), f.storage.read(f.target)?.path)
        assertTrue(f.storage.selectBranch(f.target, a.id))
        assertEquals(listOf(u, a), f.storage.read(f.target)?.path)
        assertEquals(listOf(u, a, b), f.storage.read(f.target)?.messages)
        f.noDurableSideEffects()
    }

    @Test fun failedCommitWithForeignParentDoesNotClearDraftOrWrite() = runBlocking {
        val f = Fixture()
        f.session.updateDraft(f.target, "keep")
        val attempted = requireNotNull(f.session.draft(f.target))
        assertFalse(f.storage.commitUser(f.target, attempted, f.user("u", "ordinary")))
        assertEquals(attempted, f.session.draft(f.target))
        assertTrue(requireNotNull(f.storage.read(f.target)).messages.isEmpty())
        f.noDurableSideEffects()
    }

    @Test fun rejectedWrongConversationOrDuplicateNodeNeverMutatesExistingTree() = runBlocking {
        val f = Fixture()
        assertTrue(f.storage.append(f.target, f.user("u")))
        assertFalse(f.storage.append(f.target, f.user("other").copy(conversationId = "foreign")))
        assertFalse(f.storage.append(f.target, f.user("u").copy(content = "overwrite")))
        assertEquals(listOf(f.user("u")), f.storage.read(f.target)?.messages)
        f.noDurableSideEffects()
    }

    @Test fun pendingDurableAttachmentMetadataCannotBeImportedIntoTemporaryStore() = runBlocking {
        val f = Fixture()
        val a = Attachment("img", f.target.id, "u", "secret.png", "image/png", 4L, "/ordinary/file", 1L)
        f.session.updateDraft(f.target, "keep")
        val attempted = requireNotNull(f.session.draft(f.target))
        assertFalse(f.storage.commitUser(f.target, attempted, f.user("u").copy(attachmentIds = listOf(a.id)), listOf(a)))
        assertEquals(attempted, f.session.draft(f.target))
        assertTrue(requireNotNull(f.storage.read(f.target)).messages.isEmpty())
        f.noDurableSideEffects()
    }

    @Test fun persistentOnlyAccessDoesNotReadOrWriteFromTemporary() = runBlocking {
        val f = Fixture()
        var reads = 0
        var writes = 0
        val result = f.storage.persistedOnly(f.target) { reads++; listOf("persisted memory") }
        f.storage.persistedOnly(f.target) { writes++ }
        assertNull(result)
        assertEquals(0, reads)
        assertEquals(0, writes)
        f.noDurableSideEffects()
    }

    @Test fun ordinaryStorageAndPersistentEffectsStillUseExistingRepository() = runBlocking {
        val f = Fixture()
        val normal = ChatTarget.Persisted(f.repo.original.id)
        assertEquals(listOf(f.repo.originalNode), f.storage.read(normal)?.messages)
        assertTrue(f.storage.append(normal, f.user("ordinary-next", "ordinary")))
        assertEquals("ordinary-next", f.repo.row.activeLeafId)
        assertEquals(listOf("get", "messages", "insertWithAttachments", "leaf"), f.repo.calls)
        assertEquals("same", f.storage.persistedOnly(normal) { it.id })
    }

    @Test fun foregroundRevocationIsPermanentForOldRunButTerminalCanBeKept() = runBlocking {
        val f = Fixture()
        assertTrue(f.storage.append(f.target, f.user("u")))
        val a = f.assistant("a", "u")
        assertTrue(f.storage.append(f.target, a))
        val run = requireNotNull(f.session.beginRun(f.target, a.id))
        assertTrue(f.session.mayDispatch(run))
        assertEquals(run, f.session.setForeground(f.target, false))
        assertFalse(f.session.mayDispatch(run))
        f.session.setForeground(f.target, true)
        assertFalse(f.session.mayDispatch(run))
        val partial = a.copy(content = "partial", reasoningContent = "reason", status = MessageStatus.CANCELLED,
            usage = TokenUsage(promptTokens = 9))
        assertTrue(f.storage.finish(run, partial))
        assertEquals(partial, f.storage.read(f.target)?.path?.last())
        assertFalse(f.session.mayDispatch(run))
        f.noDurableSideEffects()
    }

    @Test fun userStopPreventsFurtherRequestsButKeepsTypedInterruptedOrCancelledPartial() = runBlocking {
        val f = Fixture()
        assertTrue(f.storage.append(f.target, f.user("u")))
        val a = f.assistant("a", "u")
        assertTrue(f.storage.append(f.target, a))
        val run = requireNotNull(f.session.beginRun(f.target, a.id))
        assertTrue(f.session.stop(run))
        assertFalse(f.session.mayDispatch(run))
        val partial = a.copy(content = "received", status = MessageStatus.INTERRUPTED, errorInfo = "EOF")
        assertTrue(f.storage.finish(run, partial))
        assertEquals(partial, f.storage.read(f.target)?.path?.last())
        f.noDurableSideEffects()
    }

    @Test fun closeInvalidatesOwnerAndLateTerminalCannotOverwriteNewSession() = runBlocking {
        val f = Fixture()
        assertTrue(f.storage.append(f.target, f.user("u")))
        val oldA = f.assistant("a", "u")
        assertTrue(f.storage.append(f.target, oldA))
        val oldRun = requireNotNull(f.session.beginRun(f.target, "a"))
        f.session.updateDraft(f.target, "old unsent")
        val oldDraft = requireNotNull(f.session.draft(f.target))
        assertTrue(f.session.close(f.target))
        assertNull(f.storage.read(f.target))
        assertFalse(f.session.mayDispatch(oldRun))
        val t2 = f.session.open(f.target.id, 50L)
        assertNotEquals(f.target, t2)
        assertEquals("", f.session.draft(t2)?.text)
        assertFalse(f.session.acceptDraft(f.target, oldDraft))
        assertTrue(f.storage.append(t2, f.user("u").copy(content = "new")))
        assertTrue(f.storage.append(t2, oldA.copy(content = "new reply")))
        val newRun = requireNotNull(f.session.beginRun(t2, "a"))
        assertFalse(f.storage.finish(oldRun, oldA.copy(content = "stale", status = MessageStatus.COMPLETED)))
        assertFalse(f.session.release(oldRun))
        assertTrue(f.session.mayDispatch(newRun))
        assertEquals("new reply", f.storage.read(t2)?.path?.last()?.content)
        f.noDurableSideEffects()
    }

    @Test fun newSessionCannotInheritPriorDraftAndClosedOwnerIsIdempotent() {
        val f = Fixture()
        f.session.updateDraft(f.target, "private draft")
        assertTrue(f.session.close(f.target))
        assertFalse(f.session.close(f.target))
        val next = f.session.open("another", 40L)
        assertEquals("", f.session.draft(next)?.text)
        assertFalse(f.session.updateDraft(f.target, "late update"))
        assertNull(f.session.draft(f.target))
        f.noDurableSideEffects()
    }
}
