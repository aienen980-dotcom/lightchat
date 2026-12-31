package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import org.junit.Assert.*
import org.junit.Test

class ChatRowProjectionTest {
    private val target = ChatTarget.Persisted("chat")

    private fun message(i: Int, role: Role = Role.ASSISTANT) =
        MessageNode("m$i", "chat", if (i > 0) "m${i-1}" else null, role, content = "body$i")

    private fun update(
        previous: List<ChatRow>, messages: List<MessageNode>, streaming: String? = null,
        busy: Boolean = false, branches: Map<String, BranchInfo> = emptyMap(),
        owner: ChatTarget? = target,
    ) = ChatRowProjection.update(previous, owner, messages, branches, streaming, busy)

    @Test fun tenThousandHistoryRowsDoNotReconstructOnEachTailTick() {
        var messages = (0 until 10_000).map { message(it) }
        messages = messages.dropLast(1) + messages.last().copy(status = MessageStatus.STREAMING)
        var old = update(emptyList(), messages, "m9999", true).rows
        var changedAllocations = 0
        repeat(12) {
            messages = messages.dropLast(1) + messages.last().copy(content = messages.last().content + "x")
            val next = update(old, messages, "m9999", true)
            assertEquals(listOf(ChatRowChange.Changed(9999,1)), next.changes)
            assertEquals(messages.last(), next.rows.last().message)
            changedAllocations += old.indices.count { old[it] !== next.rows[it] }
            old = next.rows
        }
        assertEquals("12 small deltas should create only 12 projected rows, not 120000", 12, changedAllocations)
    }

    @Test fun equalSnapshotRetainsProjectedListWithoutAnyNotification() {
        val messages = (0..12).map { message(it) }
        val old = update(emptyList(), messages).rows
        val current = update(old, messages.map { it.copy() })
        assertTrue(current.changes.isEmpty())
        assertSame(old, current.rows)
    }

    @Test fun sparseStateChangesNeverNotifyUnchangedInterveningRows() {
        val messages = (0..1200).map { message(it) }
        val old = update(emptyList(), messages).rows
        val next = messages.toMutableList().apply {
            this[4] = this[4].copy(status = MessageStatus.INTERRUPTED, errorInfo = "network")
            this[900] = this[900].copy(usage = TokenUsage(promptTokens = 123, completionTokens = 8))
        }
        val result = update(old, next)
        assertEquals(listOf(ChatRowChange.Changed(4,1), ChatRowChange.Changed(900,1)), result.changes)
        assertSame(old[5], result.rows[5])
        assertEquals(next[900], result.rows[900].message)
    }

    @Test fun adjacentChangedRowsAreOneRange() {
        val messages = (0..6).map { message(it) }
        val old = update(emptyList(), messages).rows
        val next = messages.mapIndexed { index, node -> if (index in 2..4) node.copy(content = "new$index") else node }
        assertEquals(listOf(ChatRowChange.Changed(2,3)), update(old,next).changes)
    }

    @Test fun tailAppendNotifiesOnlyInsertedRowsAndPreservesHistoryProjection() {
        val messages = (0..5).map { message(it) }
        val old = update(emptyList(), messages).rows
        val next = messages + listOf(message(6, Role.USER), message(7))
        val result = update(old, next)
        assertEquals(listOf(ChatRowChange.Inserted(6,2)), result.changes)
        assertTrue(old.indices.all { old[it] === result.rows[it] })
        assertEquals(next, result.rows.map { it.message })
    }

    @Test fun appendWithRealBusyTransitionUpdatesEveryAffectedOldActionBeforeInsert() {
        val messages = (0..5).map { message(it) }
        val old = update(emptyList(), messages).rows
        val next = messages + message(6).copy(status = MessageStatus.PENDING)
        val result = update(old, next, busy = true)
        assertEquals(listOf(ChatRowChange.Changed(0,6), ChatRowChange.Inserted(6,1)), result.changes)
        assertTrue(result.rows.all { it.busy })
        assertFalse(result.rows.last().streaming)
    }

    @Test fun sameIdDifferentRoleRequiresSafeStructureReset() {
        val old = update(emptyList(), listOf(message(0))).rows
        assertEquals(listOf(ChatRowChange.Reset), update(old, listOf(message(0, Role.USER))).changes)
    }

    @Test fun branchOrderReplacementAndRemovalRequireSafeReset() {
        val messages = (0..3).map { message(it) }
        val old = update(emptyList(), messages).rows
        assertEquals(listOf(ChatRowChange.Reset), update(old, messages.reversed()).changes)
        assertEquals(listOf(ChatRowChange.Reset), update(old, messages.dropLast(1)).changes)
    }

    @Test fun typedTemporaryEpochAndRegularOwnerWithSameRawIdsCannotReuseRows() {
        val messages = listOf(message(0))
        val old = update(emptyList(), messages).rows
        val temp = ChatTarget.Temporary("chat",1)
        val moved = update(old,messages, owner=temp)
        assertEquals(listOf(ChatRowChange.Reset), moved.changes)
        assertNotSame(old[0], moved.rows[0])
        assertEquals(listOf(ChatRowChange.Reset), update(moved.rows,messages,
            owner=ChatTarget.Temporary("chat",2)).changes)
        assertEquals(listOf(ChatRowChange.Reset), update(moved.rows,messages).changes)
    }

    @Test fun terminalUpdatesCursorStatusContentUsageReasoningAndBusyTogether() {
        val live = message(0).copy(status=MessageStatus.STREAMING, reasoningContent="thinking")
        val old = update(emptyList(),listOf(live),"m0",true).rows
        val terminal = live.copy(content="complete",status=MessageStatus.INTERRUPTED,
            usage=TokenUsage(promptTokens=123),finishReason="network",errorInfo="interrupted")
        val result = update(old,listOf(terminal))
        assertEquals(listOf(ChatRowChange.Changed(0,1)),result.changes)
        assertEquals(terminal,result.rows.single().message)
        assertFalse(result.rows.single().streaming)
        assertFalse(result.rows.single().busy)
    }

    @Test fun branchButtonsAndAttachmentMetadataChangesAreNotLost() {
        val messages = listOf(message(0,Role.USER),message(1))
        val old = update(emptyList(),messages).rows
        val next = listOf(messages[0].copy(attachmentIds=listOf("image")),messages[1])
        val branch = BranchInfo(1,2,null,"m2")
        val result = update(old,next,branches=mapOf("m1" to branch))
        assertEquals(listOf(ChatRowChange.Changed(0,2)),result.changes)
        assertEquals(listOf("image"),result.rows[0].message.attachmentIds)
        assertEquals(branch,result.rows[1].branch)
    }

    @Test fun emptyNewPathUsesInsertionAndEmptySnapshotNoOp() {
        val result = update(emptyList(),listOf(message(0)))
        assertEquals(listOf(ChatRowChange.Inserted(0,1)),result.changes)
        val empty = update(emptyList(),emptyList())
        assertTrue(empty.changes.isEmpty())
    }
}
