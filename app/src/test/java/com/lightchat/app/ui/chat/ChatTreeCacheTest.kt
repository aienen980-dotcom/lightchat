package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTreeCacheTest {

    private fun node(
        id: String,
        parentId: String?,
        role: Role,
        createdAt: Long,
        content: String = "text-$id",
        status: MessageStatus = MessageStatus.COMPLETED,
    ) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = parentId,
        role = role,
        content = content,
        status = status,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    @Test fun `same list and leaf reuses cached path and branch info`() {
        val cache = ChatTreeCache()
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val all = listOf(root, a1, a2)

        val first = cache.resolve(all, "a2")
        assertFalse(first.reused)
        assertEquals(listOf("root", "a2"), first.path.map { it.id })
        assertEquals(BranchInfo(1, 2, previousId = "a1", nextId = null), first.branchInfo["a2"])
        assertEquals(BranchInfo(1, 1, null, null), first.branchInfo["root"])

        val second = cache.resolve(all, "a2")
        assertTrue(second.reused)
        assertSame(first.path, second.path)
        assertSame(first.branchInfo, second.branchInfo)
    }

    @Test fun `content-only change refreshes nodes without recomputing structure`() {
        val cache = ChatTreeCache()
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val all = listOf(root, a1, a2)
        val first = cache.resolve(all, "a2")

        val updated = listOf(
            root.copy(content = "root updated"),
            a1,
            a2.copy(content = "partial answer", status = MessageStatus.STREAMING, updatedAt = 99L),
        )
        val second = cache.resolve(updated, "a2")
        assertTrue(second.reused)
        assertSame(first.branchInfo, second.branchInfo)
        assertEquals(listOf("root", "a2"), second.path.map { it.id })
        assertEquals("root updated", second.path[0].content)
        assertEquals("partial answer", second.path[1].content)
        assertEquals(MessageStatus.STREAMING, second.path[1].status)
    }

    @Test fun `leaf change recomputes path`() {
        val cache = ChatTreeCache()
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val all = listOf(root, a1, a2)
        cache.resolve(all, "a2")

        val switched = cache.resolve(all, "a1")
        assertFalse(switched.reused)
        assertEquals(listOf("root", "a1"), switched.path.map { it.id })
        assertEquals(BranchInfo(2, 2, previousId = null, nextId = "a2"), switched.branchInfo["a1"])
    }

    @Test fun `added sibling changes structure and branch totals`() {
        val cache = ChatTreeCache()
        val root = node("root", null, Role.USER, 1L)
        val a1 = node("a1", "root", Role.ASSISTANT, 10L)
        val a2 = node("a2", "root", Role.ASSISTANT, 20L)
        val base = listOf(root, a1, a2)
        cache.resolve(base, "a2")

        val a3 = node("a3", "root", Role.ASSISTANT, 30L)
        val expanded = base + a3
        val result = cache.resolve(expanded, "a3")
        assertFalse(result.reused)
        assertEquals(listOf("root", "a3"), result.path.map { it.id })
        assertEquals(BranchInfo(1, 3, previousId = "a2", nextId = null), result.branchInfo["a3"])
        assertEquals(BranchInfo(1, 1, null, null), result.branchInfo["root"])
    }

    @Test fun `empty draft path resolves and caches`() {
        val cache = ChatTreeCache()
        val first = cache.resolve(emptyList(), null)
        assertFalse(first.reused)
        assertTrue(first.path.isEmpty())
        assertTrue(first.branchInfo.isEmpty())

        val second = cache.resolve(emptyList(), null)
        assertTrue(second.reused)
    }

    @Test fun `chain path keeps branch info for every node`() {
        val cache = ChatTreeCache()
        val root = node("root", null, Role.USER, 1L)
        val u = node("u", "root", Role.ASSISTANT, 2L)
        val a = node("a", "u", Role.ASSISTANT, 3L)
        val all = listOf(root, u, a)

        val result = cache.resolve(all, "a")
        assertEquals(listOf("root", "u", "a"), result.path.map { it.id })
        assertTrue(result.branchInfo.keys.containsAll(listOf("root", "u", "a")))
    }
}
