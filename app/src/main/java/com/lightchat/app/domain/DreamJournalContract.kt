package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import kotlinx.serialization.Serializable

/** Provenance comes from the actual local durable write/backfill transaction, not model input. */
@Serializable
enum class DreamAdmissionOrigin { DURABLE_COMMIT, HISTORICAL_BACKFILL, RESTORE, TEMPORARY }

enum class DreamBranchState { ACTIVE, INACTIVE, UNRESOLVED }

data class DreamJournalConsent(
    val enabled: Boolean = false,
    val generation: Long = 0,
    val historicalBackfillAllowed: Boolean = false,
    val assistantId: String? = null,
)

/**
 * Authoritative local DB snapshot, not a model response. UNRESOLVED covers
 * the real interval between durable message insertion and active-leaf update.
 * Future repository must validate the row, owner, consent and branch.
 */
data class DreamJournalSource(
    val message: MessageNode,
    val persisted: Boolean = false,
    val allowed: Boolean = false,
    val branch: DreamBranchState = DreamBranchState.UNRESOLVED,
) {
    override fun toString(): String = "DreamJournalSource(redacted)"
}

data class DreamJournalAdmission(
    val source: DreamJournalSource,
    val origin: DreamAdmissionOrigin,
    /** Generation actually observed at durable commit or explicit backfill transaction. */
    val observedGeneration: Long?,
) {
    override fun toString(): String = "DreamJournalAdmission(redacted)"
}

sealed interface DreamSourceLookup {
    /** An authoritative query established the row was deleted/unavailable, not just unloaded. */
    data object Missing : DreamSourceLookup
    data class Found(
        val source: DreamJournalSource,
        /** Local estimate for this actually encoded source; unknown cannot become zero. */
        val estimatedInputTokens: Long?,
    ) : DreamSourceLookup {
        override fun toString(): String = "DreamSourceLookup.Found(redacted)"
    }
}

data class DreamJournalLimits(
    val maxEvents: Int,
    val maxEstimatedInputTokens: Long?,
    /** Reserve for the locally estimated enclosing request/framing. */
    val framingTokens: Long?,
)

@Serializable
data class DreamSourceKey(val messageId: String, val conversationId: String, val revisionHash: String) {
    override fun toString(): String = "DreamSourceKey(redacted)"
}

@Serializable
data class DreamSourceEvent(
    val sequence: Long,
    val key: DreamSourceKey,
    val generation: Long,
    val origin: DreamAdmissionOrigin,
) {
    override fun toString(): String = "DreamSourceEvent(sequence=$sequence)"
}

@Serializable
data class DreamJournalBatch(
    val fingerprint: String,
    val generation: Long,
    val conversationId: String,
    val events: List<DreamSourceEvent>,
    val estimatedInputTokens: Long,
) {
    override fun toString(): String = "DreamJournalBatch(count=" + events.size + ")"
}

/**
 * Pure serializable journal state/snapshot. Not a persistent implementation:
 * future SQLite must allocate truly monotonic sequence values and persist
 * cursor, terminal fingerprint and proposal/budget effects atomically with CAS.
 * No raw message body, credential, model output or attachment path is stored.
 */
@Serializable
data class DreamJournalState(
    val revision: Long = 0,
    val nextSequence: Long = 1,
    val cursor: Long = 0,
    val events: List<DreamSourceEvent> = emptyList(),
    val activeBatch: DreamJournalBatch? = null,
    val terminalFingerprints: Set<String> = emptySet(),
) {
    override fun toString(): String = "DreamJournalState(revision=$revision, cursor=$cursor, eventCount=" + events.size + ")"
}

enum class DreamJournalDenial {
    OFF, STALE_GENERATION, REVISION_CONFLICT, INVALID_STATE, ORIGIN_DENIED,
    HISTORY_NOT_AUTHORIZED, SOURCE_INELIGIBLE, CREDENTIAL, DUPLICATE_REVISION,
    NO_WORK, NEED_LIVE_SOURCE, BRANCH_UNRESOLVED, BUDGET_TOO_SMALL, INVALID_ESTIMATE,
    INVALID_LIMITS, ACTIVE_BATCH, NO_ACTIVE_BATCH, FINGERPRINT_MISMATCH, REPLAY,
    BUDGET_NOT_COMMITTED, BUDGET_NOT_TERMINAL, PLAN_NOT_AUTHORIZED, STALE_SOURCE, OVERFLOW,
}

enum class DreamJournalEvent { ENQUEUED, PREPARED, SKIPPED_STALE, SKIPPED_INELIGIBLE, COMMITTED, DISCARDED }

sealed interface DreamJournalResult {
    data class Rejected(val reason: DreamJournalDenial) : DreamJournalResult
    data class Changed(val state: DreamJournalState, val event: DreamJournalEvent) : DreamJournalResult
}
