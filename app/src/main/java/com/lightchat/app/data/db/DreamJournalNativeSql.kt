package com.lightchat.app.data.db

import com.lightchat.app.domain.DreamSourceKey

/**
 * The query and overwrite SQL consumed by the actual native writer.
 * Keep it separately executable on a real host SQLite for regression tests.
 * All operational writes require the caller's existing writer transaction.
 */
internal object DreamJournalNativeSql {
    private const val MAX_LONG = "9223372036854775807"
    private val digest = Regex("[0-9a-f]{64}")

    fun readMeta(): DreamSqlStatement = DreamSqlStatement(
        """
        SELECT enabled, generation, historical_backfill_allowed, revision, cursor, active_batch_json
        FROM dream_journal_meta WHERE singleton_id = 1
        """.trimIndent(),
    )

    /**
     * Only query an actual durable row after consent was read in this same
     * writer transaction. Initial OFF/absent scope paths never read content.
     * This is not a branch proof: future preparation must check live ACTIVE.
     */
    fun ordinarySource(
        conversationId: String, messageId: String, generation: Long, revision: Long,
    ): DreamSqlStatement? {
        if (!DreamJournalSql.validCas(generation, revision) ||
            !DreamJournalSql.validId(conversationId) || !DreamJournalSql.validId(messageId)
        ) return null
        return DreamSqlStatement(
            """
            SELECT m.* FROM message_nodes m
            JOIN dream_scope_consent s ON s.conversation_id = m.conversation_id
            JOIN dream_journal_meta j ON j.singleton_id = 1
            WHERE m.conversation_id = ? AND m.id = ?
              AND j.enabled = 1 AND j.generation = ? AND j.revision = ?
              AND j.generation < $MAX_LONG AND j.revision < $MAX_LONG
              AND s.allow_new = 1 AND s.updated_generation <= j.generation
              AND m.role = 'USER' AND m.status = 'COMPLETED'
              AND typeof(m.created_at) = 'integer' AND typeof(m.updated_at) = 'integer'
              AND m.attachment_ids = '[]'
              AND NOT EXISTS (SELECT 1 FROM attachments a WHERE a.message_id = m.id)
            LIMIT 1
            """.trimIndent(),
            listOf(conversationId, messageId, generation, revision),
        )
    }

    /** A zero-row append is benign only if the exact stored revision already exists. */
    fun duplicate(key: DreamSourceKey): DreamSqlStatement? {
        if (!DreamJournalSql.validId(key.conversationId) || !DreamJournalSql.validId(key.messageId) ||
            !digest.matches(key.revisionHash)
        ) return null
        return DreamSqlStatement(
            """
            SELECT 1 FROM dream_source_events
            WHERE message_id = ? AND conversation_id = ? AND revision_hash = ?
            LIMIT 1
            """.trimIndent(),
            listOf(key.messageId, key.conversationId, key.revisionHash),
        )
    }

    /**
     * Actual backup OVERWRITE boundary, never MERGE. Invalidate consent and
     * old response epochs; discard only non-dispatched journal metadata
     * (the app has NO actual dispatch/attempt ledger yet). Keep terminal
     * fingerprints and AUTOINCREMENT high-water. Reject a corrupt cursor
     * ahead of the allocator, rather than losing newly admitted sources.
     * Once dispatch is implemented its reserved/uncertain budget ledger MUST
     * participate in this same reset transaction; do not enable work before it.
     */
    fun overwriteReset(generation: Long, revision: Long): DreamSqlConsentChange? {
        if (!DreamJournalSql.validCas(generation, revision)) return null
        val highWater = "COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'dream_source_events'), 0)"
        val advance = DreamSqlStatement(
            """
            UPDATE dream_journal_meta
            SET enabled = 0, historical_backfill_allowed = 0,
                generation = generation + 1, revision = revision + 1,
                cursor = $highWater, active_batch_json = NULL
            WHERE singleton_id = 1 AND generation = ? AND revision = ?
              AND generation < $MAX_LONG AND revision < $MAX_LONG
              AND typeof($highWater) = 'integer' AND cursor <= $highWater
            """.trimIndent(),
            listOf(generation, revision),
        )
        val guard = """
            EXISTS (SELECT 1 FROM dream_journal_meta
                WHERE singleton_id = 1 AND enabled = 0 AND generation = ? AND revision = ?)
        """.trimIndent()
        val args = listOf(generation + 1, revision + 1)
        return DreamSqlConsentChange(advance, listOf(
            DreamSqlStatement("DELETE FROM dream_source_events WHERE $guard", args),
            DreamSqlStatement("DELETE FROM dream_scope_consent WHERE $guard", args),
        ))
    }
}
