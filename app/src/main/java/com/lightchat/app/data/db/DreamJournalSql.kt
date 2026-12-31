package com.lightchat.app.data.db

import com.lightchat.app.domain.DreamAdmissionOrigin
import com.lightchat.app.domain.DreamBranchState
import com.lightchat.app.domain.DreamJournalAdmission
import com.lightchat.app.domain.DreamJournalConsent
import com.lightchat.app.domain.DreamJournalSource
import com.lightchat.app.domain.DreamSourceJournal
import com.lightchat.app.domain.DreamSourceKey
import com.lightchat.app.domain.DreamSourceRevision
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role

/** Bound parameters may include source text. Never expose them via diagnostics. */
internal data class DreamSqlStatement(val sql: String, val args: List<Any?> = emptyList()) {
    override fun toString(): String = "DreamSqlStatement(redacted)"
}

/** The caller must execute advance first and after only on a one-row CAS, all in one writer transaction. */
internal data class DreamSqlConsentChange(val advance: DreamSqlStatement, val after: List<DreamSqlStatement>)

/** The caller must execute both in the same actual source-write transaction, advancing only after one insert. */
internal data class DreamSqlAppend(
    val insert: DreamSqlStatement,
    val advance: DreamSqlStatement,
    val key: DreamSourceKey,
)

/**
 * Local durable journal SQL contract. It neither starts work nor confers the
 * user's permission by itself. All calls require an authoritative local writer
 * transaction; no model, restored data, generic insert or temporary session
 * may supply an ordinary-commit receipt. Unknown scope is denied.
 */
internal object DreamJournalSql {
    private const val MAX_LONG = "9223372036854775807"

    /**
     * Global consent changes invalidate older epochs. Turning OFF removes every
     * scope grant, and turning historical permission off removes old-history
     * grants. Neither operation discards independent terminal fingerprints or
     * mutates an outstanding batch/attempt; the eventual budget protocol must
     * resolve those separately. An explicit re-enable cannot resurrect grants.
     */
    fun globalConsent(
        generation: Long, revision: Long, enabled: Boolean, history: Boolean,
    ): DreamSqlConsentChange? {
        if (!validCas(generation, revision) || history && !enabled) return null
        val nextGeneration = generation + 1
        val nextRevision = revision + 1
        val advance = DreamSqlStatement(
            """
            UPDATE dream_journal_meta
            SET enabled = ?, historical_backfill_allowed = ?, generation = generation + 1, revision = revision + 1
            WHERE singleton_id = 1 AND generation = ? AND revision = ?
              AND generation < $MAX_LONG AND revision < $MAX_LONG
            """.trimIndent(),
            listOf(flag(enabled), flag(history), generation, revision),
        )
        val after = when {
            !enabled -> listOf(DreamSqlStatement(
                """
                DELETE FROM dream_scope_consent
                WHERE EXISTS (SELECT 1 FROM dream_journal_meta
                    WHERE singleton_id = 1 AND generation = ? AND revision = ? AND enabled = 0)
                """.trimIndent(),
                listOf(nextGeneration, nextRevision),
            ))
            !history -> listOf(DreamSqlStatement(
                """
                UPDATE dream_scope_consent SET allow_history = 0, updated_generation = ?
                WHERE allow_history = 1 AND EXISTS (SELECT 1 FROM dream_journal_meta
                    WHERE singleton_id = 1 AND generation = ? AND revision = ? AND historical_backfill_allowed = 0)
                """.trimIndent(),
                listOf(nextGeneration, nextGeneration, nextRevision),
            ))
            else -> emptyList()
        }
        return DreamSqlConsentChange(advance, after)
    }

    /**
     * Only an actual existing durable conversation can be granted. History is
     * separate global AND local opt-in. SQLite versions on supported Android
     * need not implement UPSERT/RETURNING: this is guarded UPDATE+INSERT.
     */
    fun scopeConsent(
        generation: Long, revision: Long, conversationId: String,
        allowNew: Boolean, allowHistory: Boolean,
    ): DreamSqlConsentChange? {
        if (!validCas(generation, revision) || !validId(conversationId)) return null
        val nextGeneration = generation + 1
        val nextRevision = revision + 1
        val advance = DreamSqlStatement(
            """
            UPDATE dream_journal_meta SET generation = generation + 1, revision = revision + 1
            WHERE singleton_id = 1 AND enabled = 1 AND generation = ? AND revision = ?
              AND generation < $MAX_LONG AND revision < $MAX_LONG
              AND (? = 0 OR historical_backfill_allowed = 1)
              AND EXISTS (SELECT 1 FROM conversations WHERE id = ?)
            """.trimIndent(),
            listOf(generation, revision, flag(allowHistory), conversationId),
        )
        val guard = """
            EXISTS (SELECT 1 FROM dream_journal_meta
                WHERE singleton_id = 1 AND enabled = 1 AND generation = ? AND revision = ?)
        """.trimIndent()
        val after = if (!allowNew && !allowHistory) {
            listOf(DreamSqlStatement(
                "DELETE FROM dream_scope_consent WHERE conversation_id = ? AND $guard",
                listOf(conversationId, nextGeneration, nextRevision),
            ))
        } else {
            listOf(
                DreamSqlStatement(
                    """
                    UPDATE dream_scope_consent
                    SET allow_new = ?, allow_history = ?, updated_generation = ?
                    WHERE conversation_id = ? AND $guard
                    """.trimIndent(),
                    listOf(flag(allowNew), flag(allowHistory), nextGeneration, conversationId, nextGeneration, nextRevision),
                ),
                DreamSqlStatement(
                    """
                    INSERT INTO dream_scope_consent (conversation_id, allow_new, allow_history, updated_generation)
                    SELECT c.id, ?, ?, ? FROM conversations c
                    WHERE c.id = ? AND $guard
                      AND NOT EXISTS (SELECT 1 FROM dream_scope_consent s WHERE s.conversation_id = c.id)
                    """.trimIndent(),
                    listOf(flag(allowNew), flag(allowHistory), nextGeneration, conversationId, nextGeneration, nextRevision),
                ),
            )
        }
        return DreamSqlConsentChange(advance, after)
    }

    /**
     * Accept raw stored identity, never RecordMapping's display fallbacks for
     * unknown role/status or corrupt JSON. Actual scope/row/attachment policy
     * is checked again in SQL. The exact source hash uses the same shared
     * framed raw identity as the typed planner (no normalization or content
     * copied into the journal). Historical callers must additionally prove an
     * authoritative ACTIVE branch before calling; no history scanner is wired.
     */
    fun append(
        consent: DreamJournalConsent, revision: Long, origin: DreamAdmissionOrigin,
        observedGeneration: Long?, message: MessageRecord, allowed: Boolean,
        branch: DreamBranchState,
    ): DreamSqlAppend? {
        if (!validCas(consent.generation, revision) || message.role != Role.USER.name ||
            message.status != MessageStatus.COMPLETED.name || message.attachmentIdsJson != "[]"
        ) return null
        val node = MessageNode(
            id = message.id, conversationId = message.conversationId, parentId = message.parentId,
            role = Role.USER, status = MessageStatus.COMPLETED, content = message.content,
            createdAt = message.createdAt, updatedAt = message.updatedAt,
        )
        val admission = DreamJournalAdmission(
            DreamJournalSource(node, persisted = true, allowed = allowed, branch = branch),
            origin, observedGeneration,
        )
        if (DreamSourceJournal.admissionProblem(consent, admission) != null) return null
        val hash = DreamSourceRevision.hash(node) ?: return null
        val scope = when (origin) {
            DreamAdmissionOrigin.DURABLE_COMMIT -> "s.allow_new = 1"
            DreamAdmissionOrigin.HISTORICAL_BACKFILL -> "s.allow_history = 1 AND j.historical_backfill_allowed = 1"
            DreamAdmissionOrigin.RESTORE, DreamAdmissionOrigin.TEMPORARY -> return null
        }
        val insert = DreamSqlStatement(
            """
            INSERT INTO dream_source_events (message_id, conversation_id, revision_hash, generation, origin)
            SELECT m.id, m.conversation_id, ?, j.generation, ?
            FROM message_nodes m
            JOIN dream_scope_consent s ON s.conversation_id = m.conversation_id
            JOIN dream_journal_meta j ON j.singleton_id = 1
            WHERE m.id = ? AND m.conversation_id = ? AND m.role = 'USER' AND m.status = 'COMPLETED'
              AND m.parent_id IS ? AND m.content = ? COLLATE BINARY
              AND typeof(m.created_at) = 'integer' AND m.created_at = ?
              AND typeof(m.updated_at) = 'integer' AND m.updated_at = ?
              AND m.attachment_ids = '[]'
              AND NOT EXISTS (SELECT 1 FROM attachments a WHERE a.message_id = m.id)
              AND j.enabled = 1 AND j.generation = ? AND j.revision = ?
              AND j.generation < $MAX_LONG AND j.revision < $MAX_LONG
              AND s.updated_generation <= j.generation AND $scope
              AND NOT EXISTS (SELECT 1 FROM dream_source_events e
                  WHERE e.message_id = m.id AND e.revision_hash = ?)
            """.trimIndent(),
            listOf(
                hash, origin.name, message.id, message.conversationId, message.parentId,
                message.content, message.createdAt, message.updatedAt, consent.generation, revision, hash,
            ),
        )
        val advance = DreamSqlStatement(
            """
            UPDATE dream_journal_meta SET revision = revision + 1
            WHERE singleton_id = 1 AND enabled = 1 AND generation = ? AND revision = ?
              AND generation < $MAX_LONG AND revision < $MAX_LONG
            """.trimIndent(),
            listOf(consent.generation, revision),
        )
        return DreamSqlAppend(insert, advance, DreamSourceKey(message.id, message.conversationId, hash))
    }

    private fun flag(value: Boolean): Long = if (value) 1 else 0
    internal fun validCas(generation: Long, revision: Long): Boolean =
        generation in 0 until Long.MAX_VALUE && revision in 0 until Long.MAX_VALUE

    internal fun validId(value: String): Boolean =
        value.isNotBlank() && value.length <= MemoryPolicy.MAX_SCOPE_ID_CHARS &&
            value == value.trim() && DreamSourceRevision.wellFormedUtf16(value)
}
