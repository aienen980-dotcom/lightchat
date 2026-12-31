package com.lightchat.app.data.db

import com.lightchat.app.data.MemoryProposal
import com.lightchat.app.data.MemoryProposalCursor
import com.lightchat.app.data.MemoryProposalOperation
import com.lightchat.app.data.MemoryProposalPolicy
import com.lightchat.app.data.MemoryProposalState
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode

/** SQL and bindings are pure and consumed by the actual Android SQLite writer
 * and the host SQLite regression probe. Never log any binding/source text. */
internal data class ProposalSql(
    val sql: String,
    val args: List<Any?> = emptyList(),
    val expected: Int? = null,
) {
    override fun toString(): String = "ProposalSql(redacted)"
}

internal data class StoredMemoryProposal(
    val view: MemoryProposal,
    val runId: String,
    val sourceHash: String,
    val consentStamp: String,
    val proposalKey: String,
    val targetHash: String? = null,
) {
    override fun toString(): String = "StoredMemoryProposal(redacted)"
}

internal object MemoryProposalSql {
    const val TABLE = "memory_proposals"
    fun read(id: String) = ProposalSql("SELECT * FROM memory_proposals WHERE id=?", listOf(id))

    fun page(after: MemoryProposalCursor?, maximum: Int): ProposalSql =
        if (after == null) ProposalSql(
            "SELECT * FROM memory_proposals ORDER BY created_at DESC,id DESC LIMIT ?", listOf(maximum))
        else ProposalSql(
            "SELECT * FROM memory_proposals WHERE created_at<? OR (created_at=? AND id<?) ORDER BY created_at DESC,id DESC LIMIT ?",
            listOf(after.createdAt,after.createdAt,after.id,maximum))

    fun pendingCount() = ProposalSql("SELECT count(*) FROM memory_proposals WHERE state='PENDING_REVIEW'")
    fun storedCount() = ProposalSql("SELECT count(*) FROM memory_proposals")

    fun sourceRow(messageId: String) = ProposalSql("SELECT * FROM message_nodes WHERE id=?", listOf(messageId))

    /** Full raw stored source identity, including actual absence of attached files. */
    fun sourceProof(message: MessageNode) = ProposalSql(
        """
        SELECT count(*) FROM message_nodes m
        WHERE m.id=? AND m.conversation_id=? AND m.parent_id IS ?
          AND m.role='USER' AND m.status='COMPLETED' AND m.content=?
          AND m.created_at=? AND m.updated_at=? AND m.attachment_ids='[]'
          AND NOT EXISTS(SELECT 1 FROM attachments a WHERE a.message_id=m.id)
        """.trimIndent(),
        listOf(message.id,message.conversationId,message.parentId,message.content,message.createdAt,message.updatedAt),
    )

    /** Same conversation, actual assistant of this turn, both in a chain
     * that reaches a root from the current active leaf. Cycles/deep broken
     * trees do not prove eligibility. This is not inference from imported history. */
    fun pathProof(conversationId: String, sourceId: String, runId: String) = ProposalSql(
        """
        WITH RECURSIVE active(id,parent_id,depth) AS (
            SELECT m.id,m.parent_id,0 FROM conversations c JOIN message_nodes m
              ON m.id=c.active_leaf_id AND m.conversation_id=c.id WHERE c.id=?
            UNION ALL
            SELECT p.id,p.parent_id,active.depth+1 FROM active JOIN message_nodes p
              ON p.id=active.parent_id AND p.conversation_id=? WHERE active.depth<4096
        )
        SELECT CASE WHEN EXISTS(SELECT 1 FROM active WHERE parent_id IS NULL)
          AND EXISTS(SELECT 1 FROM active WHERE id=?)
          AND EXISTS(SELECT 1 FROM active JOIN message_nodes n ON n.id=active.id
            WHERE active.id=? AND active.parent_id=? AND n.conversation_id=? AND n.role='ASSISTANT')
          THEN 1 ELSE 0 END
        """.trimIndent(),
        listOf(conversationId,conversationId,sourceId,runId,sourceId,conversationId),
    )

    fun target(id: String) = ProposalSql("SELECT * FROM memories WHERE id=?", listOf(id))

    fun duplicateMemory(conversationId: String, content: String, exceptId: String?) = ProposalSql(
        """
        SELECT count(*) FROM memories WHERE scope_type='CONVERSATION' AND scope_id=?
            AND normalized_content=? AND id IS NOT ?
        """.trimIndent(), listOf(conversationId,MemoryPolicy.normalizeForSearch(content),exceptId),
    )

    fun contentTombstone(content: String, targetId: String?) = ProposalSql(
        "SELECT count(*) FROM memory_tombstones WHERE content_hash=? OR memory_id IS ?",
        listOf(MemoryPolicy.contentHash(content),targetId),
    )

    fun duplicatePending(conversationId: String, content: String) = ProposalSql(
        "SELECT count(*) FROM memory_proposals WHERE conversation_id=? AND normalized_content=? AND state='PENDING_REVIEW'",
        listOf(conversationId,MemoryPolicy.normalizeForSearch(content)),
    )

    fun enqueue(row: StoredMemoryProposal): ProposalSql {
        val p = row.view
        require(p.state == MemoryProposalState.PENDING_REVIEW)
        return ProposalSql(
            """
            INSERT INTO memory_proposals(
                id,conversation_id,run_id,source_message_id,source_hash,consent_stamp,operation,
                category,content,source_quote,normalized_content,proposal_key,target_memory_id,target_version,
                target_hash,minimum_sensitivity,source_profile_id,source_model_id,state,created_at,expires_at,reviewed_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, ?,?,NULL)
            """.trimIndent(),
            listOf(p.id,p.conversationId,row.runId,p.sourceMessageId,row.sourceHash,row.consentStamp,
                p.operation.name,p.category.name,p.content,p.sourceQuote,MemoryPolicy.normalizeForSearch(p.content),
                row.proposalKey,p.targetMemoryId,p.targetVersion,row.targetHash,p.minimumSensitivity.name,
                p.sourceProfileId,p.sourceModelId,p.state.name,p.createdAt,p.expiresAt), expected=1,
        )
    }

    /** Checked state transition, erasing duplicated raw user-provided text. */
    fun terminal(id: String, state: MemoryProposalState, now: Long): ProposalSql {
        require(state != MemoryProposalState.PENDING_REVIEW)
        return ProposalSql(
            """
            UPDATE memory_proposals SET state=?,reviewed_at=?,content='',source_quote='',
                normalized_content='',consent_stamp=''
            WHERE id=? AND state='PENDING_REVIEW'
            """.trimIndent(), listOf(state.name,now,id), expected=1,
        )
    }

    fun create(p: MemoryProposal, memoryId: String, sensitivity: MemorySensitivity, now: Long): List<ProposalSql> {
        require(p.operation == MemoryProposalOperation.CREATE && p.state == MemoryProposalState.PENDING_REVIEW)
        return listOf(
            ProposalSql(
                """
                INSERT INTO memories(id,scope_type,scope_id,category,content,normalized_content,
                  confidence,importance,sensitivity,created_at,updated_at,version,status)
                VALUES (?,'CONVERSATION',?,?,?,?,0.8,3,?,?,?,1,'ACTIVE')
                """.trimIndent(),
                listOf(memoryId,p.conversationId,p.category.name,p.content,MemoryPolicy.normalizeForSearch(p.content),
                    sensitivity.name,now,now), expected=1),
            version(memoryId,1,p,now),
            source(memoryId,p),
            terminal(p.id,MemoryProposalState.APPROVED,now),
        )
    }

    fun update(p: MemoryProposal, existing: MemoryItem, sensitivity: MemorySensitivity, now: Long): List<ProposalSql> {
        require(p.operation == MemoryProposalOperation.UPDATE && p.state == MemoryProposalState.PENDING_REVIEW)
        require(existing.id == p.targetMemoryId && existing.version == p.targetVersion &&
            existing.version in 1 until Int.MAX_VALUE && sensitivity.ordinal >= existing.sensitivity.ordinal)
        return listOf(
            ProposalSql(
                """
                UPDATE memories SET content=?,normalized_content=?,category=?,sensitivity=?,
                    updated_at=MAX(updated_at,?),version=version+1,embedding_reference=NULL
                WHERE id=? AND scope_type='CONVERSATION' AND scope_id=?
                    AND version=? AND content=? AND sensitivity=? AND status='ACTIVE'
                    AND (valid_until IS NULL OR valid_until>?)
                """.trimIndent(),
                listOf(p.content,MemoryPolicy.normalizeForSearch(p.content),p.category.name,sensitivity.name,now,
                    existing.id,p.conversationId,existing.version,existing.content,existing.sensitivity.name,now)
                , expected=1),
            version(existing.id,existing.version+1,p,now),
            source(existing.id,p),
            terminal(p.id,MemoryProposalState.APPROVED,now),
        )
    }

    private fun version(memoryId: String, version: Int, p: MemoryProposal, now: Long) =
        ProposalSql(
            """
            INSERT INTO memory_versions(memory_id,version,content,category,status,changed_at,reason)
            VALUES (?,?,?,?,'ACTIVE',?,'approved model proposal')
            """.trimIndent(), listOf(memoryId,version,p.content,p.category.name,now), expected=1,
        )

    private fun source(memoryId: String, p: MemoryProposal) = ProposalSql(
        "INSERT OR IGNORE INTO memory_sources(memory_id,conversation_id,message_id) VALUES (?,?,?)",
        listOf(memoryId,p.conversationId,p.sourceMessageId),
    )

    /** Both restore modes and explicit delete-all must discard all old local proposals. */
    fun reset() = ProposalSql("DELETE FROM memory_proposals")
}
