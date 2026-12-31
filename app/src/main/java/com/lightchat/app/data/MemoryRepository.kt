package com.lightchat.app.data

import com.lightchat.app.domain.MemoryScopeRef
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.MemoryVersion

/**
 * Persistence and lifecycle for long-term memories.
 *
 * Implementations validate through MemoryPolicy, write an immutable version
 * snapshot for every create/edit/status change/rollback, keep sources linked,
 * and leave a content-hash tombstone after deletion so dreaming cannot
 * resurrect deleted facts.
 */
interface MemoryRepository {
    suspend fun all(): List<MemoryItem>

    /**
     * Retrieval-only candidates within the allowed scope pairs, active and
     * unexpired at [now]. Keyword prefilter preserves domain ranking recall;
     * provenance is deliberately omitted because prompt selection never reads
     * it. The caller still applies MemoryRetrieval's scoring and budgets.
     */
    suspend fun retrievalCandidates(
        scopes: List<MemoryScopeRef>,
        now: Long,
        terms: Set<String>,
    ): List<MemoryItem>

    /** Bounded model-callable lookup: current conversation and global NORMAL
     * matching, active and unexpired records only; no provenance or pin bypass.
     * Unknown repository implementations fail closed, never fall back to all(). */
    suspend fun toolCandidates(conversationId: String, now: Long, terms: Set<String>): List<MemoryItem> = emptyList()

    /** Display-only bounded keyset page; no full-store enumeration for the browser. */
    suspend fun page(
        filter: MemoryPageFilter,
        after: MemoryPageCursor? = null,
        size: Int = MemoryPage.DEFAULT_SIZE,
    ): MemoryPage

    suspend fun get(id: String): MemoryItem?

    /** Creates or updates from [draft]; returns the stored item or null if invalid. */
    suspend fun save(draft: MemoryItem, reason: String? = null): MemoryItem?

    suspend fun setStatus(id: String, status: MemoryStatus, reason: String? = null): Boolean

    /** Pins or unpins a memory; pinning never rewrites content or history. */
    suspend fun setPinned(id: String, pinned: Boolean): Boolean

    /** Hard-deletes the memory and writes a tombstone. */
    suspend fun delete(id: String): Boolean

    /** Restores content/category/status from [version] as a new latest version. */
    suspend fun rollback(id: String, version: Int): MemoryItem?

    suspend fun versions(id: String): List<MemoryVersion>

    suspend fun isTombstoned(content: String): Boolean

    suspend fun recordAccess(ids: Collection<String>, now: Long)

    /** Keeps non-conversation memories after a conversation is deleted, dropping the source link. */
    suspend fun onConversationDeleted(conversationId: String)

    suspend fun deleteAll()
}
