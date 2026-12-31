package com.lightchat.app.model

/**
 * Long-term memory records. All user-visible text is stored as data, never as
 * instructions; scopes are strictly three-level and never upgraded implicitly.
 */
enum class MemoryScope { GLOBAL, ASSISTANT, CONVERSATION }

enum class MemoryStatus { ACTIVE, ARCHIVED, SUPERSEDED, DELETED, PENDING_REVIEW }

enum class MemoryCategory { FACT, PREFERENCE, PROJECT, EVENT, INSTRUCTION, OTHER }

enum class MemorySensitivity { NORMAL, PERSONAL, SENSITIVE }

/** Per-scope retrieval limits applied on every request. */
data class MemoryBudget(
    val maxItems: Int = DEFAULT_MAX_ITEMS,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
) {
    fun clamped(): MemoryBudget = MemoryBudget(
        maxItems = maxItems.coerceIn(MIN_ITEMS, MAX_ITEMS),
        maxTokens = maxTokens.coerceIn(MIN_TOKENS, MAX_TOKENS),
    )

    companion object {
        const val MIN_ITEMS = 1
        const val MAX_ITEMS = 20
        const val MIN_TOKENS = 100
        const val MAX_TOKENS = 4000
        const val DEFAULT_MAX_ITEMS = 6
        const val DEFAULT_MAX_TOKENS = 700
        val DEFAULT = MemoryBudget()
    }
}

/** Provenance of one memory: a conversation, optionally a specific message. */
data class MemorySource(
    val conversationId: String,
    val messageId: String? = null,
)

/**
 * A single long-term memory. [scopeId] is empty for [MemoryScope.GLOBAL] and a
 * conversation/assistant id otherwise. [version] is the latest stored version.
 */
data class MemoryItem(
    val id: String,
    val scope: MemoryScope = MemoryScope.GLOBAL,
    val scopeId: String = "",
    val category: MemoryCategory = MemoryCategory.FACT,
    val content: String = "",
    val sources: List<MemorySource> = emptyList(),
    val confidence: Double = 0.8,
    val importance: Int = 3,
    val sensitivity: MemorySensitivity = MemorySensitivity.NORMAL,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val lastAccessedAt: Long? = null,
    val validUntil: Long? = null,
    val version: Int = 1,
    val status: MemoryStatus = MemoryStatus.ACTIVE,
    val embeddingReference: String? = null,
    /** Pinned memories are always eligible for prompt injection (within limits). */
    val pinned: Boolean = false,
) {
    val sourceConversationIds: List<String>
        get() = sources.map { it.conversationId }.distinct()

    val sourceMessageIds: List<String>
        get() = sources.mapNotNull { it.messageId }.distinct()
}

/** Immutable snapshot written on every create/edit/status change/rollback. */
data class MemoryVersion(
    val memoryId: String,
    val version: Int,
    val content: String,
    val category: MemoryCategory,
    val status: MemoryStatus,
    val changedAt: Long,
    val reason: String? = null,
)
