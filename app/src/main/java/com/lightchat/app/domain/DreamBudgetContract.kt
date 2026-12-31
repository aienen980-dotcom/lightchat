package com.lightchat.app.domain

import kotlinx.serialization.Serializable

/** Exact configured micros of a single currency per million tokens; null is unknown, not free. */
@Serializable
data class DreamPriceSnapshot(
    val currency: String,
    val inputMicrosPerMillion: Long?,
    val outputMicrosPerMillion: Long?,
)

data class DreamBudgetLimits(
    val dailyTokenCap: Long? = null,
    val dailyFeeCapMicros: Long? = null,
    val dailyRequestCap: Int? = null,
    val prices: DreamPriceSnapshot? = null,
)

/** Trusted, current local authorization. No model can supply these fields. */
data class DreamBudgetAccess(
    val enabled: Boolean = false,
    val generation: Long = 0,
    val persistedSourceAllowed: Boolean = false,
    val scopeAllowed: Boolean = false,
)

data class DreamBudgetRequest(
    val attemptId: String,
    val batchFingerprint: String,
    /** Epoch day from a configured local period, not from a hidden wall clock. */
    val day: Long,
    val generation: Long,
    val estimatedInputTokens: Long?,
    val reservedOutputTokens: Long?,
) {
    override fun toString(): String = "DreamBudgetRequest(redacted)"
}

@Serializable
enum class DreamAttemptPhase {
    RESERVED, DISPATCHED, COMMITTED, UNCERTAIN, CANCELLED_BEFORE_DISPATCH,
}

/** Local operational accounting only. Never stores request text, outputs, API keys or credentials. */
@Serializable
data class DreamBudgetEntry(
    val attemptId: String,
    val batchFingerprint: String,
    val day: Long,
    val generation: Long,
    val prices: DreamPriceSnapshot,
    val estimatedInputTokens: Long,
    val reservedOutputTokens: Long,
    val reservedTokens: Long,
    val reservedFeeMicros: Long,
    val phase: DreamAttemptPhase = DreamAttemptPhase.RESERVED,
    val chargedTokens: Long = reservedTokens,
    val chargedFeeMicros: Long = reservedFeeMicros,
    val actualInputTokens: Long? = null,
    val actualOutputTokens: Long? = null,
    val overflowed: Boolean = false,
) {
    override fun toString(): String = "DreamBudgetEntry(phase=$phase, chargedTokens=$chargedTokens)"
}

/**
 * Serializable immutable-state contract, not a database. Future storage must
 * compare-and-swap revision and apply a successful transition transactionally,
 * retain fingerprint deduplication across periods, and not restore operational
 * ledgers from chat backups. No external dispatch based on an uncommitted plan.
 */
@Serializable
data class DreamBudgetLedger(
    val revision: Long = 0,
    val highWaterDay: Long? = null,
    val entries: List<DreamBudgetEntry> = emptyList(),
) {
    override fun toString(): String = "DreamBudgetLedger(revision=$revision, entries=$entries)"
}

enum class DreamBudgetDenial {
    OFF, SOURCE_DENIED, SCOPE_DENIED, STALE_GENERATION, REVISION_CONFLICT,
    INVALID_LEDGER, INVALID_LIMITS, PRICE_REQUIRED, INVALID_ESTIMATE, INVALID_REQUEST,
    TOKEN_BUDGET, FEE_BUDGET, REQUEST_BUDGET, DUPLICATE_ATTEMPT, ACTIVE_ATTEMPT,
    CLOCK_ROLLBACK, DAY_CHANGED, CURRENCY_MISMATCH, PRICE_CHANGED,
    UNKNOWN_ATTEMPT, INVALID_PHASE, OVERFLOW,
}

enum class DreamBudgetEvent {
    RESERVED,
    /** The caller must first persist this revision with transactional CAS, then dispatch once. */
    DISPATCH_PERMIT,
    /** Apply validated proposals and this ledger change in a single future DB transaction. */
    COMMIT_ALLOWED,
    CANCELLED_BEFORE_DISPATCH,
    UNCERTAIN,
    REVOKED_RESULT,
    INVALID_USAGE_RESULT,
}

sealed interface DreamBudgetResult {
    data class Rejected(val reason: DreamBudgetDenial) : DreamBudgetResult
    data class Changed(val ledger: DreamBudgetLedger, val event: DreamBudgetEvent) : DreamBudgetResult
}
