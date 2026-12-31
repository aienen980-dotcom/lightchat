package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode

/**
 * Pure helpers for navigating the message tree stored in `message_nodes`.
 *
 * A conversation can branch: several messages may share the same parent
 * (regenerated assistant answers, edited user messages). The tree is stored as
 * a flat list; every helper here is deterministic, never mutates the input and
 * tolerates corrupt data (missing parents, parent cycles, duplicate ids).
 */
object ConversationTree {

    /** Ordering used everywhere in this file: creation time, then id. */
    private val NEWEST_ORDER: Comparator<MessageNode> =
        compareBy<MessageNode>({ it.createdAt }, { it.id })

    private fun byId(nodes: List<MessageNode>): HashMap<String, MessageNode> {
        val map = HashMap<String, MessageNode>(nodes.size * 2)
        for (node in nodes) {
            // Keep the first occurrence for duplicate ids so the result is
            // deterministic regardless of how the DAO ordered duplicates.
            map.putIfAbsent(node.id, node)
        }
        return map
    }

    /**
     * Returns the path from the root to [activeLeafId] (inclusive), oldest
     * message first.
     *
     * - Returns an empty list when [activeLeafId] is not present in [nodes].
     * - When [activeLeafId] is `null`, the newest node (by `createdAt`, then
     *   `id`) is treated as the leaf.
     * - A missing parent ends the walk at the last reachable node; a parent
     *   cycle stops as soon as a node repeats, so this never loops forever.
     */
    fun activePath(nodes: List<MessageNode>, activeLeafId: String?): List<MessageNode> {
        if (nodes.isEmpty()) return emptyList()
        val map = byId(nodes)
        val leaf: MessageNode = if (activeLeafId != null) {
            map[activeLeafId] ?: return emptyList()
        } else {
            nodes.maxWithOrNull(NEWEST_ORDER) ?: return emptyList()
        }

        val reversedPath = ArrayList<MessageNode>()
        val seen = HashSet<String>()
        var current: MessageNode? = leaf
        while (current != null && seen.add(current.id)) {
            reversedPath.add(current)
            val parentId = current.parentId ?: break
            current = map[parentId] // null when the parent row is missing
        }
        reversedPath.reverse()
        return reversedPath
    }

    /**
     * Returns every node that shares [parentId] and the role of [nodeId],
     * ordered by `createdAt` then `id`. The node itself is included when it
     * matches. Returns an empty list when [nodeId] is unknown.
     */
    fun siblings(nodes: List<MessageNode>, parentId: String?, nodeId: String): List<MessageNode> {
        val node = nodes.firstOrNull { it.id == nodeId } ?: return emptyList()
        return nodes
            .filter { it.parentId == parentId && it.role == node.role }
            .sortedWith(NEWEST_ORDER)
    }

    /**
     * Walks from [nodeId] toward the newest leaf below it and returns that
     * leaf. At each step the newest child (by `createdAt`, then `id`) is
     * chosen. When the node has no children the node itself is returned, so
     * this is also a safe "leaf for this branch" lookup while the node is
     * still streaming. Cycles are broken by tracking visited ids.
     *
     * @throws IllegalArgumentException when [nodeId] is not in [nodes].
     */
    fun deepestDescendant(nodes: List<MessageNode>, nodeId: String): MessageNode {
        val map = byId(nodes)
        val start = map[nodeId]
            ?: throw IllegalArgumentException("Message node not found: $nodeId")

        val children = HashMap<String, MutableList<MessageNode>>()
        for (node in nodes) {
            val parentId = node.parentId ?: continue
            if (parentId == node.id) continue
            children.getOrPut(parentId) { ArrayList() }.add(node)
        }

        var current = start
        val visited = HashSet<String>()
        visited.add(current.id)
        while (true) {
            val candidates = children[current.id]?.filter { it.id !in visited }.orEmpty()
            val next = candidates.maxWithOrNull(NEWEST_ORDER) ?: break
            if (!visited.add(next.id)) break
            current = next
        }
        return current
    }

    /**
     * Returns the parent node of [nodeId], or `null` when the node is unknown,
     * is a root, or points at a missing parent.
     */
    fun parentOf(nodes: List<MessageNode>, nodeId: String): MessageNode? {
        val node = nodes.firstOrNull { it.id == nodeId } ?: return null
        val parentId = node.parentId ?: return null
        if (parentId == node.id) return null
        return nodes.firstOrNull { it.id == parentId }
    }
}
