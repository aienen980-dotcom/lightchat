package com.lightchat.app.data.db

import com.lightchat.app.data.db.LightChatSchema.Memories
import com.lightchat.app.domain.MemoryScopeRef
import com.lightchat.app.model.MemoryStatus

/**
 * Retrieval-only candidate query. The actual scoring and budget rules remain
 * in MemoryRetrieval. Scope pairs are exact, active/unexpired predicates are
 * identical to the pure domain filter, and every user value is bound.
 *
 * Normal writes, rollbacks and backup restores all derive normalized_content
 * with MemoryPolicy.normalizeForSearch, the same text that domain scoring
 * checks. For large term sets we deliberately omit the term predicate rather
 * than truncate the query and lose otherwise eligible candidates.
 */
internal object MemoryRetrievalQuery {
    data class Statement(val sql: String, val args: List<String>)

    private const val MAX_TERM_BINDINGS = 64
    private const val MAX_SCOPE_BINDINGS = 64

    fun candidates(
        scopes: List<MemoryScopeRef>,
        now: Long,
        terms: Set<String>,
    ): Statement? {
        val allowed = scopes.distinct()
        if (allowed.isEmpty()) return null
        // Production scopesFor supplies at most three; even an anomalously
        // broad caller cannot silently widen the scope or exceed binder limits.
        require(allowed.size <= MAX_SCOPE_BINDINGS) { "Too many retrieval scopes." }

        val args = ArrayList<String>()
        val scopePredicate = allowed.joinToString(" OR ", prefix = "(", postfix = ")") { scope ->
            args += scope.scope.name
            args += scope.scopeId
            "(${Memories.SCOPE_TYPE} = ? AND ${Memories.SCOPE_ID} = ?)"
        }
        val predicates = arrayListOf(
            scopePredicate,
            "NOT EXISTS (SELECT 1 FROM memory_tombstones t WHERE t.memory_id = memories.id)",
            "${Memories.STATUS} = ?",
            "(${Memories.VALID_UNTIL} IS NULL OR ${Memories.VALID_UNTIL} > ?)",
        )
        args += MemoryStatus.ACTIVE.name
        args += now.toString()

        if (terms.size <= MAX_TERM_BINDINGS) {
            // Pinned entries can match any query, including no terms.
            val matches = arrayListOf("${Memories.PINNED} <> 0")
            for (term in terms.sorted()) {
                matches += "instr(${Memories.NORMALIZED_CONTENT}, ?) > 0"
                args += term
            }
            predicates += matches.joinToString(" OR ", prefix = "(", postfix = ")")
        }

        val columns = Memories.ALL_COLUMNS.filterNot { it == Memories.NORMALIZED_CONTENT }
        val sql = "SELECT ${columns.joinToString(", ")} FROM ${Memories.TABLE}" +
            predicates.joinToString(" AND ", prefix = " WHERE ")
        // No LIMIT or recency-based pre-truncation: all eligible candidates
        // must remain available to the deterministic ranker.
        return Statement(sql, args.toList())
    }
}
