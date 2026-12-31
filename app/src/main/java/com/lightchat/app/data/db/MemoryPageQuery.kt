package com.lightchat.app.data.db

import com.lightchat.app.data.MemoryPage
import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryPageOrder
import com.lightchat.app.data.db.LightChatSchema.Memories
import com.lightchat.app.data.db.LightChatSchema.MemorySources

/**
 * The manager's page queries, independent of Android. All user input and ids are
 * bound, not interpolated; only schema constants and enum-chosen order are SQL.
 */
internal object MemoryPageQuery {
    data class Statement(val sql: String, val args: List<String>)

    fun memories(filter: MemoryPageFilter, after: MemoryPageCursor?, size: Int): Statement {
        require(size in 1..MemoryPage.MAX_SIZE)
        val predicates = ArrayList<String>()
        val args = ArrayList<String>()
        filter.scope?.let {
            predicates += "${Memories.SCOPE_TYPE} = ?"
            args += it.name
        }
        filter.status?.let {
            predicates += "${Memories.STATUS} = ?"
            args += it.name
        }
        if (filter.query.isNotEmpty()) {
            val matches = arrayListOf("instr(${Memories.NORMALIZED_CONTENT}, ?) > 0")
            args += filter.query
            if (filter.matchingScopes.isNotEmpty()) {
                val scopes = filter.matchingScopes.sortedBy { it.name }
                matches += "${Memories.SCOPE_TYPE} IN (${placeholders(scopes.size)})"
                args += scopes.map { it.name }
            }
            if (filter.matchingCategories.isNotEmpty()) {
                val categories = filter.matchingCategories.sortedBy { it.name }
                matches += "${Memories.CATEGORY} IN (${placeholders(categories.size)})"
                args += categories.map { it.name }
            }
            predicates += matches.joinToString(" OR ", prefix = "(", postfix = ")")
        }
        val ascending = filter.order == MemoryPageOrder.OLDEST
        val timeComparison = if (ascending) ">" else "<"
        val timeDirection = if (ascending) "ASC" else "DESC"
        if (after != null) {
            predicates += "(${Memories.PINNED} < ? OR (${Memories.PINNED} = ? AND " +
                "(${Memories.UPDATED_AT} $timeComparison ? OR (${Memories.UPDATED_AT} = ? AND ${Memories.ID} > ?))))"
            val pin = if (after.pinned) "1" else "0"
            val time = after.updatedAt.toString()
            args += listOf(pin, pin, time, time, after.id)
        }
        val columns = Memories.ALL_COLUMNS.filterNot { it == Memories.NORMALIZED_CONTENT }
        val sql = buildString {
            append("SELECT ${columns.joinToString(", ")} FROM ${Memories.TABLE}")
            if (predicates.isNotEmpty()) append(predicates.joinToString(" AND ", prefix = " WHERE "))
            append(" ORDER BY ${Memories.PINNED} DESC, ${Memories.UPDATED_AT} $timeDirection, ${Memories.ID} ASC LIMIT ?")
        }
        args += (size + 1).toString()
        return Statement(sql, args.toList())
    }

    fun sources(ids: List<String>): Statement {
        require(ids.isNotEmpty() && ids.size <= MemoryPage.MAX_SIZE)
        val sql = "SELECT ${MemorySources.ALL_COLUMNS.joinToString(", ")} FROM ${MemorySources.TABLE}" +
            " WHERE ${MemorySources.MEMORY_ID} IN (${placeholders(ids.size)})" +
            " ORDER BY ${MemorySources.MEMORY_ID}, ${MemorySources.CONVERSATION_ID}, ${MemorySources.MESSAGE_ID}"
        return Statement(sql, ids.toList())
    }

    private fun placeholders(size: Int) = List(size) { "?" }.joinToString(", ")
}
