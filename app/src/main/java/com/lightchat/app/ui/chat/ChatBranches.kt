package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ConversationTree
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role

/**
 * Turns the flat message store into the branch navigation metadata the message
 * rows render. Ordering comes from [ConversationTree.siblings] (oldest first)
 * reversed into newest-first order, so this helper never invents a second
 * ordering rule.
 *
 * [BranchInfo.position] is 1-based in that newest-first order (1 = newest);
 * [BranchInfo.previousId] points at the older sibling and [BranchInfo.nextId]
 * at the newer one.
 */
internal object ChatBranches {

    fun compute(allMessages: List<MessageNode>, path: List<MessageNode>): Map<String, BranchInfo> {
        if (path.isEmpty()) return emptyMap()
        val index = SiblingIndex(allMessages)
        val result = HashMap<String, BranchInfo>(path.size * 2)
        for (node in path) {
            result[node.id] = index.infoFor(node)
        }
        return result
    }

    /** Sibling ids in the tree's newest-first order, including [node] itself. */
    fun orderedSiblingIds(allMessages: List<MessageNode>, node: MessageNode): List<String> {
        val siblings = SiblingIndex(allMessages).orderedSiblings(node)
        return if (siblings.isEmpty()) listOf(node.id) else siblings.map { it.id }
    }
}

/**
 * A reusable view over one message store. Building it is O(n); sibling groups
 * are ordered lazily and each ordered group is cached, so looking up the
 * branch metadata of every path node no longer filters and sorts the whole
 * store once per node.
 *
 * Semantics match [ConversationTree.siblings]: the role comes from the first
 * node with the same id, siblings share the node's `parentId` and that role,
 * and ordering is `createdAt` then `id`, newest first.
 */
internal class SiblingIndex(nodes: List<MessageNode>) {

    private data class Key(val parentId: String?, val role: Role)

    private class Group(
        val newest: List<MessageNode>,
        val indexById: Map<String, Int>,
    )

    private val firstRoleById = HashMap<String, Role>(nodes.size * 2)
    private val groups = HashMap<Key, MutableList<MessageNode>>()
    private val prepared = HashMap<Key, Group>()

    init {
        for (node in nodes) {
            firstRoleById.putIfAbsent(node.id, node.role)
            groups.getOrPut(Key(node.parentId, node.role)) { ArrayList() }.add(node)
        }
    }

    /** Newest-first siblings, including [node] itself; empty when unknown. */
    fun orderedSiblings(node: MessageNode): List<MessageNode> {
        val role = firstRoleById[node.id] ?: return emptyList()
        return group(node.parentId, role)?.newest ?: emptyList()
    }

    fun infoFor(node: MessageNode): BranchInfo {
        val role = firstRoleById[node.id] ?: return SINGLE
        val group = group(node.parentId, role) ?: return SINGLE
        val index = group.indexById[node.id] ?: return SINGLE
        val newest = group.newest
        if (newest.size <= 1) return SINGLE
        return BranchInfo(
            position = index + 1,
            total = newest.size,
            previousId = newest.getOrNull(index + 1)?.id,
            nextId = newest.getOrNull(index - 1)?.id,
        )
    }

    private fun group(parentId: String?, role: Role): Group? {
        val key = Key(parentId, role)
        prepared[key]?.let { return it }
        val raw = groups[key] ?: return null
        val newest = raw.sortedWith(ORDER).asReversed()
        val indexById = HashMap<String, Int>(newest.size * 2)
        for (index in newest.indices) {
            // First occurrence in newest-first order, matching List.indexOf.
            indexById.putIfAbsent(newest[index].id, index)
        }
        val group = Group(newest, indexById)
        prepared[key] = group
        return group
    }

    private companion object {
        val SINGLE = BranchInfo(position = 1, total = 1, previousId = null, nextId = null)
        val ORDER: Comparator<MessageNode> = compareBy({ it.createdAt }, { it.id })
    }
}
