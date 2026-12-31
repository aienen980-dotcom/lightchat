package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MessageNode

/** Typed, untrusted model suggestions. No model-chosen database IDs or executable operations. */
enum class DreamOperation { CREATE, UPDATE }
enum class DreamEvidenceKind { DIRECT, INFERRED }

data class DreamEvidence(val sourceHandle: String, val quote: String) {
    override fun toString(): String = "DreamEvidence(redacted)"
}

data class DreamChangeSuggestion(
    val operation: DreamOperation,
    val scope: MemoryScopeRef,
    val category: MemoryCategory,
    val content: String,
    val confidence: Double,
    val importance: Int,
    val sensitivity: MemorySensitivity,
    val evidenceKind: DreamEvidenceKind,
    val evidence: List<DreamEvidence>,
    val reason: String,
    val targetHandle: String? = null,
    val expectedVersion: Int? = null,
) {
    override fun toString(): String = "DreamChangeSuggestion(redacted)"
}

data class DreamSuggestionBatch(
    val batchId: String,
    val changes: List<DreamChangeSuggestion>,
    val schemaVersion: Int = 1,
) {
    override fun toString(): String = "DreamSuggestionBatch(count=${changes.size})"
}

/**
 * Local-only trust boundary: build from authorized persistent DB rows and the
 * actually sent slice, then re-read the live row. Never deserialize this from
 * a model response. The independent direct-normal proof defaults to false.
 * Temporary sessions have no persisted row and must never reach this boundary.
 */
data class DreamSourceSnapshot(
    val sent: MessageNode,
    val live: MessageNode?,
    val sliceStart: Int = 0,
    val sliceEnd: Int = sent.content.length,
    val persistedAndAllowed: Boolean = false,
    val verifiedDirectNormal: Boolean = false,
) {
    override fun toString(): String = "DreamSourceSnapshot(redacted)"
}

data class DreamOfferedTarget(val memoryId: String, val version: Int) {
    override fun toString(): String = "DreamOfferedTarget(redacted)"
}

/**
 * Local authorization and current-state snapshot. The first slice supports a
 * conversation target, and optionally proposes (never auto-applies) promotions.
 * A complete overlap snapshot is required for conservative automatic creation;
 * a partial retrieval result must not claim completeness. Future DB commit
 * must independently re-check all gates in its own transaction.
 */
data class DreamValidationContext(
    val batchId: String,
    val conversationId: String,
    val expectedGeneration: Long,
    val currentGeneration: Long,
    val sources: Map<String, DreamSourceSnapshot>,
    val enabled: Boolean = false,
    val autoApply: Boolean = false,
    val assistantId: String? = null,
    val offeredTargets: Map<String, DreamOfferedTarget> = emptyMap(),
    val liveMemories: List<MemoryItem> = emptyList(),
    val tombstoneHashes: Set<String> = emptySet(),
    val suppressedSources: Set<MemorySource> = emptySet(),
    val completeOverlapSnapshot: Boolean = false,
) {
    override fun toString(): String = "DreamValidationContext(redacted)"
}

enum class DreamRejection {
    DISABLED,
    STALE_GENERATION,
    INVALID_BATCH,
    INVALID_SCOPE,
    INVALID_SOURCE,
    INVALID_EVIDENCE,
    INVALID_FIELDS,
    CREDENTIAL,
    TOMBSTONED,
    SUPPRESSED_SOURCE,
    INVALID_TARGET,
    STALE_TARGET,
    DUPLICATE_TARGET,
}

enum class DreamDisposition { PENDING_REVIEW, PENDING_PROMOTION, AUTO_CREATE, NO_CHANGE }

data class DreamVerifiedEvidence(
    val source: MemorySource,
    val revisionHash: String,
    val startOffset: Int,
    val endOffset: Int,
) {
    override fun toString(): String = "DreamVerifiedEvidence(redacted)"
}

/** A validated suggestion, not a committed memory or an authorization to dispatch. */
data class DreamValidatedChange(
    val operation: DreamOperation,
    val disposition: DreamDisposition,
    val scope: MemoryScopeRef,
    val category: MemoryCategory,
    val content: String,
    val confidence: Double,
    val importance: Int,
    val sensitivity: MemorySensitivity,
    val evidenceKind: DreamEvidenceKind,
    val evidence: List<DreamVerifiedEvidence>,
    val reason: String,
    val targetMemoryId: String? = null,
    val expectedVersion: Int? = null,
) {
    override fun toString(): String = "DreamValidatedChange(disposition=$disposition)"
}

sealed interface DreamValidationResult {
    data class Rejected(val reason: DreamRejection) : DreamValidationResult
    /** Retain the actual validated opaque batch identity, including empty plans. */
    data class Accepted(val changes: List<DreamValidatedChange>, val batchId: String) : DreamValidationResult {
        override fun toString(): String = "DreamValidationResult.Accepted(count=" + changes.size + ")"
    }
}
