package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiblingIndexTest {

    private fun node(id: String, parentId: String?, role: Role, createdAt: Long) = MessageNode(
        id = id,
        conversationId = "c1",
        parentId = parentId,
        role = role,
        content = "text-$id",
        createdAt = createdAt,
    )

    @Test fun `infoFor and orderedSiblings match ConversationTree sibling rules`() {
        val p = node("p", null, Role.USER, 1L)
        val a1 = node("a1", "p", Role.ASSISTANT, 10L)
        val a2 = node("a2", "p", Role.ASSISTANT, 20L)
        val a3 = node("a3", "p", Role.ASSISTANT, 20L)
        val oldUser = node("uOld", "p", Role.USER, 5L)
        val newUser = node("uNew", "p", Role.USER, 30L)
        val otherParent = node("other", "q", Role.ASSISTANT, 15L)
        val dupAssistant = node("dup", "p", Role.ASSISTANT, 40L)
        val dupUser = node("dup", "p", Role.USER, 50L)
        val all = listOf(p, a1, a2, a3, oldUser, newUser, otherParent, dupAssistant, dupUser)
        val unknown = node("ghost", "p", Role.ASSISTANT, 60L)
        val index = SiblingIndex(all)

        val queries = listOf(p, a1, a2, a3, oldUser, newUser, otherParent, dupAssistant, dupUser, unknown)
        for (query in queries) {
            val expectedNewestFirst =
                ConversationTree.siblings(all, query.parentId, query.id).asReversed().map { it.id }
            assertEquals(
                "ordered siblings for ${query.id}",
                expectedNewestFirst,
                index.orderedSiblings(query).map { it.id },
            )

            val expectedInfo = when {
                expectedNewestFirst.size <= 1 -> BranchInfo(1, 1, null, null)
                else -> {
                    val position = expectedNewestFirst.indexOf(query.id)
                    if (position < 0) {
                        BranchInfo(1, 1, null, null)
                    } else {
                        BranchInfo(
                            position = position + 1,
                            total = expectedNewestFirst.size,
                            previousId = expectedNewestFirst.getOrNull(position + 1),
                            nextId = expectedNewestFirst.getOrNull(position - 1),
                        )
                    }
                }
            }
            assertEquals("branch info for ${query.id}", expectedInfo, index.infoFor(query))
        }
        assertTrue(index.orderedSiblings(unknown).isEmpty())
        assertEquals(BranchInfo(1, 1, null, null), index.infoFor(unknown))
    }

    @Test fun `duplicate ids follow first occurrence role`() {
        val first = node("dup", "p", Role.ASSISTANT, 1L)
        val second = node("dup", "p", Role.USER, 2L)
        val index = SiblingIndex(listOf(first, second))

        // ConversationTree.siblings resolves the role from the first node with the id.
        val lookup = node("dup", "p", Role.USER, 99L)
        assertEquals(listOf("dup"), index.orderedSiblings(lookup).map { it.id })
        assertEquals(BranchInfo(1, 1, null, null), index.infoFor(lookup))
    }
}
