package com.lightchat.app.data.db

import com.lightchat.app.data.db.LightChatSchema.Memories
import com.lightchat.app.data.db.LightChatSchema.MemoryTombstones
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemoryStatus

/** Separate, bounded active tool lookup. Never use the broader automatic
 * retrieval (which intentionally considers pinned and assistant scope). */
internal object MemoryToolRetrievalQuery {
    const val MAX_TERMS = 32
    const val MAX_CANDIDATES = 128
    fun candidates(conversationId: String, now: Long, terms: Set<String>): MemoryRetrievalQuery.Statement? {
        if (conversationId.isBlank() || terms.isEmpty() || terms.size > MAX_TERMS ||
            terms.any { it.isBlank() || it.length > 256 }) return null
        val sorted = terms.sorted()
        val conditions = sorted.joinToString(" OR ", prefix = "(", postfix = ")") {
            "instr(${Memories.NORMALIZED_CONTENT}, ?) > 0"
        }
        val overlap = sorted.joinToString(" + ") {
            "CASE WHEN instr(${Memories.NORMALIZED_CONTENT}, ?) > 0 THEN 1 ELSE 0 END"
        }
        val columns = Memories.ALL_COLUMNS.filterNot { it == Memories.NORMALIZED_CONTENT }
        val sql = "SELECT ${columns.joinToString(", ")} FROM ${Memories.TABLE} WHERE " +
            "((${Memories.SCOPE_TYPE} = ? AND ${Memories.SCOPE_ID} = ?) OR " +
            "(${Memories.SCOPE_TYPE} = ? AND ${Memories.SCOPE_ID} = ?)) AND " +
            "${Memories.STATUS} = ? AND ${Memories.SENSITIVITY} = ? AND " +
            "(${Memories.VALID_UNTIL} IS NULL OR ${Memories.VALID_UNTIL} > ?) AND $conditions " +
            "AND NOT EXISTS (SELECT 1 FROM memory_tombstones t WHERE t.memory_id = memories.id) " +
            "ORDER BY ($overlap) DESC, ${Memories.IMPORTANCE} DESC, ${Memories.UPDATED_AT} DESC, ${Memories.ID} ASC " +
            "LIMIT $MAX_CANDIDATES"
        return MemoryRetrievalQuery.Statement(sql, listOf(
            MemoryScope.GLOBAL.name, "", MemoryScope.CONVERSATION.name, conversationId,
            MemoryStatus.ACTIVE.name, MemorySensitivity.NORMAL.name, now.toString(),
        ) + sorted + sorted)
    }

    /** Actual candidate content hashes only, not a model-controlled enumeration. */
    fun tombstones(hashes: Set<String>): MemoryRetrievalQuery.Statement? {
        if (hashes.isEmpty() || hashes.size > MAX_CANDIDATES ||
            hashes.any { it.length != 64 || it.any { c -> c !in "0123456789abcdef" } }) return null
        val placeholders = hashes.joinToString(", ") { "?" }
        return MemoryRetrievalQuery.Statement(
            "SELECT ${MemoryTombstones.CONTENT_HASH} FROM ${MemoryTombstones.TABLE} " +
                "WHERE ${MemoryTombstones.CONTENT_HASH} IN ($placeholders)",
            hashes.sorted(),
        )
    }
}
