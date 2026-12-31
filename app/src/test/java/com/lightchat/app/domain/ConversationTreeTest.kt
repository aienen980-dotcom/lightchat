package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ConversationTreeTest {

    private fun node(
        id: String,
        role: Role = Role.ASSISTANT,
        parent: String? = null,
        createdAt: Long = 0L,
        content: String = "content-$id",
        status: MessageStatus = MessageStatus.COMPLETED,
    ): MessageNode = MessageNode(
        id = id,
        conversationId = "conv-1",
        parentId = parent,
        role = role,
        content = content,
        status = status,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    private fun List<MessageNode>.ids(): List<String> = map { it.id }

    // ----- activePath -----

    @Test
    fun activePath_returnsRootToLeafInOrder() {
        val u1 = node("u1", Role.USER, parent = null, createdAt = 1)
        val a1 = node("a1", parent = "u1", createdAt = 2)
        val u2 = node("u2", Role.USER, parent = "a1", createdAt = 3)
        val a2 = node("a2", parent = "u2", createdAt = 4)
        val nodes = listOf(a2, u1, a1, u2) // deliberately shuffled

        val path = ConversationTree.activePath(nodes, "a2")

        assertEquals(listOf("u1", "a1", "u2", "a2"), path.ids())
        assertSame(u1, path.first())
        assertSame(a2, path.last())
    }

    @Test
    fun activePath_usesOnlyTheBranchOfTheGivenLeaf() {
        val u1 = node("u1", Role.USER, parent = null, createdAt = 1)
        val a1 = node("a1", parent = "u1", createdAt = 2)
        val a2 = node("a2", parent = "u1", createdAt = 3) // sibling branch
        val u2 = node("u2", Role.USER, parent = "a2", createdAt = 4)
        val nodes = listOf(u1, a1, a2, u2)

        val path = ConversationTree.activePath(nodes, "a1")

        assertEquals(listOf("u1", "a1"), path.ids())
    }

    @Test
    fun activePath_returnsEmptyWhenLeafIsUnknown() {
        val nodes = listOf(node("u1", Role.USER, createdAt = 1))
        assertEquals(emptyList<MessageNode>(), ConversationTree.activePath(nodes, "missing"))
    }

    @Test
    fun activePath_returnsEmptyForEmptyNodeList() {
        assertEquals(emptyList<MessageNode>(), ConversationTree.activePath(emptyList(), "a1"))
        assertEquals(emptyList<MessageNode>(), ConversationTree.activePath(emptyList(), null))
    }

    @Test
    fun activePath_nullLeafPicksNewestByCreatedAt() {
        val u1 = node("u1", Role.USER, parent = null, createdAt = 1)
        val a1 = node("a1", parent = "u1", createdAt = 2)
        val u2 = node("u2", Role.USER, parent = "a1", createdAt = 3)
        val a2 = node("a2", parent = "u2", createdAt = 10)
        val nodes = listOf(u1, a1, u2, a2)

        assertEquals(listOf("u1", "a1", "u2", "a2"), ConversationTree.activePath(nodes, null).ids())
    }

    @Test
    fun activePath_nullLeafBreaksCreatedAtTiesById() {
        val p = node("p", Role.USER, parent = null, createdAt = 1)
        val a = node("a", parent = "p", createdAt = 2)
        val z = node("z", parent = "p", createdAt = 2)
        val nodes = listOf(p, a, z)

        assertEquals(listOf("p", "z"), ConversationTree.activePath(nodes, null).ids())
    }

    @Test
    fun activePath_stopsAtMissingParent() {
        val orphan = node("orphan", parent = "ghost", createdAt = 1)

        assertEquals(listOf("orphan"), ConversationTree.activePath(listOf(orphan), "orphan").ids())
    }

    @Test
    fun activePath_survivesParentCycle() {
        val c1 = node("c1", parent = "c2", createdAt = 1)
        val c2 = node("c2", parent = "c1", createdAt = 2)
        val nodes = listOf(c1, c2)

        val path = ConversationTree.activePath(nodes, "c2")

        assertEquals(listOf("c1", "c2"), path.ids())
        assertEquals("c2", path.last().id)
    }

    @Test
    fun activePath_survivesSelfParent() {
        val s = node("s", parent = "s", createdAt = 1)
        assertEquals(listOf("s"), ConversationTree.activePath(listOf(s), "s").ids())
    }

    @Test
    fun activePath_ignoresDuplicateIdsAfterFirstOccurrence() {
        val first = node("dup", parent = null, createdAt = 1, content = "first")
        val second = node("dup", parent = null, createdAt = 2, content = "second")

        val path = ConversationTree.activePath(listOf(first, second), "dup")

        assertEquals(1, path.size)
        assertEquals("first", path.first().content)
    }

    // ----- siblings -----

    @Test
    fun siblings_filtersByParentAndRoleAndSortsByCreatedAtThenId() {
        val u1 = node("u1", Role.USER, parent = null, createdAt = 0)
        val a1 = node("a1", parent = "u1", createdAt = 5)
        val a2 = node("a2", parent = "u1", createdAt = 2)
        val a3 = node("a3", parent = "u1", createdAt = 2)
        val otherRole = node("u2", Role.USER, parent = "u1", createdAt = 1)
        val otherParent = node("a4", parent = "a1", createdAt = 3)
        val nodes = listOf(u1, a1, a2, a3, otherRole, otherParent)

        val result = ConversationTree.siblings(nodes, "u1", "a1")

        assertEquals(listOf("a2", "a3", "a1"), result.ids())
    }

    @Test
    fun siblings_nullParentGroupsRootMessagesOfSameRole() {
        val r1 = node("r1", parent = null, createdAt = 2)
        val r2 = node("r2", parent = null, createdAt = 1)
        val rUser = node("rUser", Role.USER, parent = null, createdAt = 0)
        val child = node("child", parent = "r1", createdAt = 3)
        val nodes = listOf(r1, r2, rUser, child)

        val result = ConversationTree.siblings(nodes, null, "r1")

        assertEquals(listOf("r2", "r1"), result.ids())
    }

    @Test
    fun siblings_returnsEmptyForUnknownNode() {
        val nodes = listOf(node("u1", Role.USER, parent = null, createdAt = 1))
        assertEquals(emptyList<MessageNode>(), ConversationTree.siblings(nodes, "u1", "missing"))
        assertEquals(emptyList<MessageNode>(), ConversationTree.siblings(emptyList(), null, "x"))
    }

    @Test
    fun siblings_returnsEmptyWhenNoOtherNodeSharesParentAndRole() {
        val root = node("root", Role.USER, parent = null, createdAt = 1)
        val only = node("only", parent = "root", createdAt = 2)
        assertEquals(listOf("only"), ConversationTree.siblings(listOf(root, only), "root", "only").ids())
    }

    // ----- deepestDescendant -----

    private fun sampleTree(): List<MessageNode> = listOf(
        node("u1", Role.USER, parent = null, createdAt = 1),
        node("a1", parent = "u1", createdAt = 2),
        node("u2", Role.USER, parent = "a1", createdAt = 3),
        node("a2", parent = "u1", createdAt = 4),
        node("u3", Role.USER, parent = "a2", createdAt = 5),
        node("a3", parent = "u3", createdAt = 6),
    )

    @Test
    fun deepestDescendant_followsNewestChildrenToLeaf() {
        val nodes = sampleTree()

        assertEquals("a3", ConversationTree.deepestDescendant(nodes, "u1").id)
        assertEquals("u2", ConversationTree.deepestDescendant(nodes, "a1").id)
        assertEquals("a3", ConversationTree.deepestDescendant(nodes, "u3").id)
    }

    @Test
    fun deepestDescendant_returnsNodeItselfWhenLeaf() {
        val nodes = sampleTree()
        assertEquals("u2", ConversationTree.deepestDescendant(nodes, "u2").id)
        assertEquals("a3", ConversationTree.deepestDescendant(nodes, "a3").id)
    }

    @Test
    fun deepestDescendant_breaksCreatedAtTiesById() {
        val p = node("p", Role.USER, parent = null, createdAt = 1)
        val k1 = node("k1", parent = "p", createdAt = 2)
        val k2 = node("k2", parent = "p", createdAt = 2)
        val nodes = listOf(p, k1, k2)

        assertEquals("k2", ConversationTree.deepestDescendant(nodes, "p").id)
    }

    @Test
    fun deepestDescendant_breaksCycles() {
        val c1 = node("c1", parent = "c2", createdAt = 1)
        val c2 = node("c2", parent = "c1", createdAt = 2)
        val nodes = listOf(c1, c2)

        assertEquals("c2", ConversationTree.deepestDescendant(nodes, "c1").id)
        assertEquals("c1", ConversationTree.deepestDescendant(nodes, "c2").id)
    }

    @Test
    fun deepestDescendant_ignoresSelfParent() {
        val s = node("s", parent = "s", createdAt = 1)
        assertEquals("s", ConversationTree.deepestDescendant(listOf(s), "s").id)
    }

    @Test(expected = IllegalArgumentException::class)
    fun deepestDescendant_throwsForUnknownNode() {
        ConversationTree.deepestDescendant(sampleTree(), "missing")
    }

    // ----- parentOf -----

    @Test
    fun parentOf_returnsParentOrNull() {
        val u1 = node("u1", Role.USER, parent = null, createdAt = 1)
        val a1 = node("a1", parent = "u1", createdAt = 2)
        val orphan = node("orphan", parent = "ghost", createdAt = 3)
        val self = node("self", parent = "self", createdAt = 4)
        val nodes = listOf(u1, a1, orphan, self)

        assertSame(u1, ConversationTree.parentOf(nodes, "a1"))
        assertNull(ConversationTree.parentOf(nodes, "u1"))
        assertNull(ConversationTree.parentOf(nodes, "orphan"))
        assertNull(ConversationTree.parentOf(nodes, "self"))
        assertNull(ConversationTree.parentOf(nodes, "missing"))
    }
}
