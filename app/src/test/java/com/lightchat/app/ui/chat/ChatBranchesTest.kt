package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBranchesTest {

    private fun node(
        id: String,
        parentId: String?,
        role: Role,
        createdAt: Long,
    ) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = parentId,
        role = role,
        content = "text-$id",
        createdAt = createdAt,
    )

    @Test fun `empty path yields empty map`() {
        val all = listOf(node("a", null, Role.USER, 1L))
        assertTrue(ChatBranches.compute(all, emptyList()).isEmpty())
    }

    @Test fun `three assistant siblings are numbered newest first with correct neighbours`() {
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val a3 = node("a3", "root", Role.ASSISTANT, 30L)
        val all = listOf(root, a1, a2, a3)

        val onNewest = ChatBranches.compute(all, listOf(root, a3))
        assertEquals(BranchInfo(1, 3, previousId = "a2", nextId = null), onNewest["a3"])
        assertEquals(BranchInfo(1, 1, null, null), onNewest["root"])

        val onMiddle = ChatBranches.compute(all, listOf(root, a2))
        assertEquals(BranchInfo(2, 3, previousId = "a1", nextId = "a3"), onMiddle["a2"])

        val onOldest = ChatBranches.compute(all, listOf(root, a1))
        assertEquals(BranchInfo(3, 3, previousId = null, nextId = "a2"), onOldest["a1"])
    }

    @Test fun `siblings with equal timestamps are ordered by id`() {
        val root = node("root", null, Role.USER, 1L)
        val a = node("a", "root", Role.ASSISTANT, 50L)
        val b = node("b", "root", Role.ASSISTANT, 50L)
        val all = listOf(root, a, b)

        val info = ChatBranches.compute(all, listOf(root, a))
        assertEquals(BranchInfo(2, 2, previousId = null, nextId = "b"), info["a"])
    }

    @Test fun `edited user messages branch under the same parent`() {
        val first = node("u1", null, Role.USER, 1L)
        val edited = node("u2", null, Role.USER, 2L)
        val answer = node("a1", "u1", Role.ASSISTANT, 3L)
        val all = listOf(first, edited, answer)

        val info = ChatBranches.compute(all, listOf(first, answer))
        assertEquals(BranchInfo(2, 2, previousId = null, nextId = "u2"), info["u1"])
        assertNull(info["u2"])
        assertEquals(BranchInfo(1, 1, null, null), info["a1"])
    }

    @Test fun `latest path node with no siblings reports single branch`() {
        val root = node("root", null, Role.USER, 1L)
        val info = ChatBranches.compute(listOf(root), listOf(root))
        assertEquals(BranchInfo(1, 1, null, null), info["root"])
        assertTrue(info.getValue("root").hasBranches.not())
    }

    @Test fun `orderedSiblingIds includes the node itself newest first`() {
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val all = listOf(a1, root, a2)

        assertEquals(listOf("a2", "a1"), ChatBranches.orderedSiblingIds(all, a1))
    }

    @Test fun `orderedSiblingIds falls back to the node itself when unknown to the store`() {
        val orphan = node("orphan", "missing-parent", Role.ASSISTANT, 5L)
        assertEquals(listOf("orphan"), ChatBranches.orderedSiblingIds(emptyList(), orphan))
    }
}
