package com.lightchat.app.ui.chat

import com.lightchat.app.data.ConversationRepository
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The production workflow uses the tested typed RAM adapter and real ContextBudget. */
class TemporaryChatWorkflowTest {
    private class OrdinaryRepository : ConversationRepository {
        val accesses = ArrayList<String>()
        val saved = MessageNode("ordinary", "same", null, Role.USER, "ordinary_private_sentinel")
        val row = Conversation("same", "Ordinary history", 1L, 1L, activeLeafId = saved.id)
        override suspend fun getConversation(id: String): Conversation? {
            accesses += "get"; return row.takeIf { it.id == id }
        }
        override suspend fun messages(conversationId: String): List<MessageNode> {
            accesses += "messages"; return if (conversationId == row.id) listOf(saved) else emptyList()
        }
        override suspend fun listConversations(): List<Conversation> = error("Unexpected list")
        override suspend fun createConversation(title: String, profileId: String?, modelId: String?): Conversation =
            error("Unexpected create")
        override suspend fun deleteConversation(id: String) { error("Unexpected delete") }
        override suspend fun renameConversation(id: String, title: String) { error("Unexpected rename") }
        override suspend fun updateConversationModel(id: String, profileId: String?, modelId: String?) {
            error("Unexpected model update")
        }
        override suspend fun setActiveLeaf(conversationId: String, messageId: String?) { error("Unexpected leaf") }
        override suspend fun message(id: String): MessageNode? = error("Unexpected message")
        override suspend fun insertMessage(message: MessageNode) { error("Unexpected insert") }
        override suspend fun insertMessageWithAttachments(message: MessageNode, attachments: List<Attachment>) {
            error("Unexpected insert with attachment")
        }
        override suspend fun updateMessage(message: MessageNode) { error("Unexpected update") }
        override suspend fun markStaleStreamingAsInterrupted(now: Long): Int = error("Unexpected interrupt")
    }

    private class Fixture(ids: List<String> = listOf("new-user", "new-assistant", "next-user", "next-assistant")) {
        val repo = OrdinaryRepository()
        val session = TemporaryChatSession()
        val target = session.open("same", 100L)
        val storage = ChatSessionStorage(repo, session)
        private val factory = ArrayDeque(ids)
        val workflow = TemporaryChatWorkflow(storage) { factory.removeFirst() }
        fun editDraft(text: String): ComposerDraft {
            check(session.updateDraft(target, text))
            return requireNotNull(session.draft(target))
        }
        suspend fun prepare(command: TemporaryCommand, owner: ChatTarget.Temporary = target, cap: Int = 5000) =
            workflow.prepare(owner, command, "p", "m", cap, null, 100L)
        suspend fun seed(): Pair<MessageNode, MessageNode> {
            val u = MessageNode("u", target.id, null, Role.USER, "first temp question", createdAt = 1L)
            val a = MessageNode("a", target.id, "u", Role.ASSISTANT, "first temp reply", createdAt = 2L)
            check(storage.append(target, u)); check(storage.append(target, a))
            return u to a
        }
        fun path() = requireNotNull(session.read(target)).path
        fun noPersistentAccess() = assertEquals(emptyList<String>(), repo.accesses)
        fun ready(result: TemporaryPreparation): TemporaryPreparation.Ready {
            assertTrue("expected valid isolated preparation, got $result", result is TemporaryPreparation.Ready)
            return result as TemporaryPreparation.Ready
        }
    }

    @Test fun firstSendUsesOnlyTempDraftAndTempTreeDespiteOrdinaryIdCollision() = runBlocking {
        val f = Fixture()
        val draft = f.editDraft(" hello temporary ")
        val ready = f.ready(f.prepare(TemporaryCommand.Send(draft, emptyList())))
        assertEquals(listOf("hello temporary"), ready.context.messages.map { it.content })
        assertEquals(f.target, ready.identity.target)
        assertEquals("new-user", ready.placeholder.parentId)
        assertEquals("new-assistant", ready.identity.runId)
        assertSame(ready.permit, f.session.dispatchPermit(ready.identity))
        assertTrue(f.session.mayDispatch(ready.identity))
        assertEquals("", f.session.draft(f.target)?.text)
        f.noPersistentAccess()
    }

    @Test fun genuineLateDraftEditSurvivesCommitOfPreviousRevision() = runBlocking {
        val f = Fixture()
        val oldDraft = f.editDraft("first attempted")
        f.editDraft("new unsent")
        val prepared = f.ready(f.prepare(TemporaryCommand.Send(oldDraft, emptyList())))
        assertEquals("new unsent", f.session.draft(f.target)?.text)
        assertEquals("first attempted", prepared.context.messages.single().content)
        f.noPersistentAccess()
    }

    @Test fun regenerateUsesTempParentPreservesPreviousBranchAndCancelledPartial() = runBlocking {
        val f = Fixture()
        val (u,a) = f.seed()
        val prepared = f.ready(f.prepare(TemporaryCommand.Regenerate(a.id)))
        assertEquals(u.id, prepared.placeholder.parentId)
        assertEquals(listOf("first temp question"), prepared.context.messages.map { it.content })
        check(f.session.stop(prepared.identity))
        val cancelled = prepared.placeholder.copy(content = "partial regenerated", status = MessageStatus.CANCELLED)
        assertTrue(f.storage.finish(prepared.identity, cancelled))
        assertTrue(prepared.permit.revoked)
        assertEquals(listOf(u, cancelled), f.path())
        assertTrue(f.storage.selectBranch(f.target, a.id))
        assertEquals(listOf(u,a), f.path())
        f.noPersistentAccess()
    }

    @Test fun editProducesNewUserSiblingAndAssistantWithoutOldReplyInContext() = runBlocking {
        val f = Fixture()
        val (u,a) = f.seed()
        val prepared = f.ready(f.prepare(TemporaryCommand.Edit(u.id, "edited only")))
        assertEquals(listOf("edited only"), prepared.context.messages.map { it.content })
        assertEquals(listOf("new-user", "new-assistant"), f.path().map { it.id })
        assertEquals("new-user", prepared.placeholder.parentId)
        assertEquals(listOf(u,a), requireNotNull(f.session.read(f.target)).messages.take(2))
        f.noPersistentAccess()
    }

    @Test fun foreignSourceAndWrongRoleRejectWithoutLookingUpOrdinaryHistory() = runBlocking {
        val f = Fixture()
        val (u,a) = f.seed()
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE),
            f.prepare(TemporaryCommand.Regenerate("ordinary")))
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE),
            f.prepare(TemporaryCommand.Regenerate(u.id)))
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.SOURCE_NOT_AVAILABLE),
            f.prepare(TemporaryCommand.Edit(a.id, "invalid")))
        assertEquals(listOf(u,a), f.path())
        f.noPersistentAccess()
    }

    @Test fun invalidDraftAttachmentAndBudgetRejectBeforeMutation() = runBlocking {
        val f = Fixture()
        val blank = f.editDraft("   ")
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.EMPTY_MESSAGE),
            f.prepare(TemporaryCommand.Send(blank, emptyList())))
        val text = f.editDraft("keep")
        val fake = text.copy(token = "foreign")
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.STALE_DRAFT),
            f.prepare(TemporaryCommand.Send(fake, emptyList())))
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.ATTACHMENTS_UNSUPPORTED),
            f.prepare(TemporaryCommand.Send(text, listOf("persistent-file"))))
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.INVALID_BUDGET),
            f.prepare(TemporaryCommand.Send(text, emptyList()), cap = 0))
        assertEquals(text, f.session.draft(f.target))
        assertTrue(f.path().isEmpty())
        f.noPersistentAccess()
    }

    @Test fun assistantPlaceholderCollisionLeavesCommittedUserAndReceiptWithoutRun() = runBlocking {
        val f = Fixture(ids = listOf("u-new", "u-new"))
        val draft = f.editDraft("saved user")
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.SAVE_FAILED),
            f.prepare(TemporaryCommand.Send(draft, emptyList())))
        assertEquals(listOf("saved user"), f.path().map { it.content })
        assertEquals("", f.session.draft(f.target)?.text)
        assertTrue(f.session.canPrepare(f.target))
        f.noPersistentAccess()
    }

    @Test fun closedOrBackgroundOwnerCannotPrepareAndNextOwnerStartsEmpty() = runBlocking {
        val f = Fixture()
        val draft = f.editDraft("old")
        f.session.setForeground(f.target, false)
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.CLOSED_OR_BUSY),
            f.prepare(TemporaryCommand.Send(draft, emptyList())))
        f.session.setForeground(f.target, true)
        check(f.session.close(f.target))
        val next = f.session.open(f.target.id, 105L)
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.CLOSED_OR_BUSY),
            f.prepare(TemporaryCommand.Send(draft, emptyList())))
        assertTrue(requireNotNull(f.session.read(next)).path.isEmpty())
        assertEquals("", f.session.draft(next)?.text)
        f.noPersistentAccess()
    }

    @Test fun preparedRunCannotFinishOrMutateNewOwnerAfterCloseAndReplace() = runBlocking {
        val f = Fixture()
        val prepared = f.ready(f.prepare(TemporaryCommand.Send(f.editDraft("old"), emptyList())))
        assertEquals(TemporaryPreparation.Refused(TemporaryRefusal.CLOSED_OR_BUSY),
            f.prepare(TemporaryCommand.Send(f.editDraft("not yet"), emptyList())))
        check(f.session.close(f.target))
        val next = f.session.open(f.target.id, 200L)
        assertTrue(prepared.permit.revoked)
        assertFalse(f.storage.finish(prepared.identity,
            prepared.placeholder.copy(content = "old late reply", status = MessageStatus.COMPLETED)))
        assertTrue(requireNotNull(f.session.read(next)).path.isEmpty())
        assertEquals("", f.session.draft(next)?.text)
        f.noPersistentAccess()
    }
}
