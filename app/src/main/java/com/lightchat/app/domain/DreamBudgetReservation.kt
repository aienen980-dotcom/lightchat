package com.lightchat.app.domain

import java.math.BigInteger

/**
 * Pure budget/attempt transition planner. No clock, provider, DB, or scheduler.
 * A Changed result is NOT a durable mutation or a network action: callers
 * must CAS the returned ledger revision transactionally before consuming a
 * DISPATCH_PERMIT, and atomically commit a COMMIT_ALLOWED result with the
 * separately validated proposal plan. A restored DISPATCHED entry can never
 * grant another permit; an interrupted dispatch can be marked UNCERTAIN.
 */
object DreamBudgetReservation {
    private val million = BigInteger.valueOf(1_000_000L)
    private val maxLong = BigInteger.valueOf(Long.MAX_VALUE)
    private val opaqueId = Regex("[A-Za-z0-9_-]{1,128}")
    private val currencyCode = Regex("[A-Z]{3}")

    fun reserve(
        ledger: DreamBudgetLedger, expectedRevision: Long, request: DreamBudgetRequest,
        access: DreamBudgetAccess, limits: DreamBudgetLimits,
    ): DreamBudgetResult {
        stateProblem(ledger, expectedRevision)?.let { return reject(it) }
        accessProblem(access, request.generation)?.let { return reject(it) }
        if (request.day < 0L || !opaqueId.matches(request.attemptId) || !opaqueId.matches(request.batchFingerprint)) {
            return reject(DreamBudgetDenial.INVALID_REQUEST)
        }
        limitsProblem(limits)?.let { return reject(it) }
        val input = request.estimatedInputTokens ?: return reject(DreamBudgetDenial.INVALID_ESTIMATE)
        val output = request.reservedOutputTokens ?: return reject(DreamBudgetDenial.INVALID_ESTIMATE)
        if (input <= 0L || output <= 0L) return reject(DreamBudgetDenial.INVALID_ESTIMATE)
        if (ledger.highWaterDay?.let { request.day < it } == true) return reject(DreamBudgetDenial.CLOCK_ROLLBACK)
        if (ledger.entries.any { it.attemptId == request.attemptId || it.batchFingerprint == request.batchFingerprint }) {
            // Includes uncertain, completed, and pre-dispatch cancellation.
            // There is intentionally no implicit retry of an existing batch,
            // even on a new period. Future explicit retry policy is separate.
            return reject(DreamBudgetDenial.DUPLICATE_ATTEMPT)
        }
        if (ledger.entries.any { it.phase.isActive() }) return reject(DreamBudgetDenial.ACTIVE_ATTEMPT)

        val prices = requireNotNull(limits.prices)
        val charge = charge(input, output, prices)
        if (charge.overflowed) return reject(DreamBudgetDenial.OVERFLOW)
        budgetProblem(ledger, request.day, limits, charge.tokens, charge.feeMicros, 1L)?.let { return reject(it) }
        val entry = DreamBudgetEntry(
            attemptId = request.attemptId,
            batchFingerprint = request.batchFingerprint,
            day = request.day,
            generation = request.generation,
            prices = prices,
            estimatedInputTokens = input,
            reservedOutputTokens = output,
            reservedTokens = charge.tokens,
            reservedFeeMicros = charge.feeMicros,
        )
        return DreamBudgetResult.Changed(
            ledger.copy(revision = ledger.revision + 1, highWaterDay = request.day, entries = ledger.entries + entry),
            DreamBudgetEvent.RESERVED,
        )
    }

    fun grantDispatch(
        ledger: DreamBudgetLedger, expectedRevision: Long, attemptId: String, currentDay: Long,
        access: DreamBudgetAccess, limits: DreamBudgetLimits,
    ): DreamBudgetResult {
        stateProblem(ledger, expectedRevision)?.let { return reject(it) }
        val entry = ledger.entries.find { it.attemptId == attemptId }
            ?: return reject(DreamBudgetDenial.UNKNOWN_ATTEMPT)
        if (entry.phase != DreamAttemptPhase.RESERVED) return reject(DreamBudgetDenial.INVALID_PHASE)
        accessProblem(access, entry.generation)?.let { return reject(it) }
        if (currentDay < entry.day || ledger.highWaterDay?.let { currentDay < it } == true) {
            return reject(DreamBudgetDenial.CLOCK_ROLLBACK)
        }
        if (currentDay != entry.day) return reject(DreamBudgetDenial.DAY_CHANGED)
        limitsProblem(limits)?.let { return reject(it) }
        val prices = requireNotNull(limits.prices)
        if (prices.currency != entry.prices.currency) return reject(DreamBudgetDenial.CURRENCY_MISMATCH)
        if (prices != entry.prices) return reject(DreamBudgetDenial.PRICE_CHANGED)
        // The durable reservation is already in the occupied daily totals;
        // do not add it a second time. Recheck lowered caps before any send.
        budgetProblem(ledger, currentDay, limits, 0L, 0L, 0L)?.let { return reject(it) }

        return replace(ledger, entry.copy(phase = DreamAttemptPhase.DISPATCHED), DreamBudgetEvent.DISPATCH_PERMIT)
    }

    fun settle(
        ledger: DreamBudgetLedger, expectedRevision: Long, attemptId: String,
        access: DreamBudgetAccess, actualInputTokens: Long?, actualOutputTokens: Long?,
    ): DreamBudgetResult {
        stateProblem(ledger, expectedRevision)?.let { return reject(it) }
        val entry = ledger.entries.find { it.attemptId == attemptId }
            ?: return reject(DreamBudgetDenial.UNKNOWN_ATTEMPT)
        if (entry.phase != DreamAttemptPhase.DISPATCHED) return reject(DreamBudgetDenial.INVALID_PHASE)

        val revoked = accessProblem(access, entry.generation) != null
        val malformedUsage = actualInputTokens?.let { it < 0L } == true || actualOutputTokens?.let { it < 0L } == true
        val event = when {
            revoked -> DreamBudgetEvent.REVOKED_RESULT
            malformedUsage -> DreamBudgetEvent.INVALID_USAGE_RESULT
            else -> DreamBudgetEvent.COMMIT_ALLOWED
        }
        val settled = accountUsage(
            entry,
            if (event == DreamBudgetEvent.COMMIT_ALLOWED) DreamAttemptPhase.COMMITTED else DreamAttemptPhase.UNCERTAIN,
            actualInputTokens, actualOutputTokens,
        )
        // Actual usage may exceed local estimates; preserve it and block
        // later attempts if a cap is exhausted. Do not undo a probable bill.
        return replace(ledger, settled, event)
    }

    /**
     * A failed/cancelled/ambiguous dispatched response may still report some
     * actual usage. Account it with the original price snapshot even after
     * consent is revoked, but never grant a proposal commit. For cancellation
     * before dispatch use [cancel], and a completely unknown failure can pass
     * two null values here.
     */
    fun recordUncertain(
        ledger: DreamBudgetLedger, expectedRevision: Long, attemptId: String,
        actualInputTokens: Long?, actualOutputTokens: Long?,
    ): DreamBudgetResult {
        stateProblem(ledger, expectedRevision)?.let { return reject(it) }
        val entry = ledger.entries.find { it.attemptId == attemptId }
            ?: return reject(DreamBudgetDenial.UNKNOWN_ATTEMPT)
        if (entry.phase != DreamAttemptPhase.DISPATCHED) return reject(DreamBudgetDenial.INVALID_PHASE)
        return replace(
            ledger,
            accountUsage(entry, DreamAttemptPhase.UNCERTAIN, actualInputTokens, actualOutputTokens),
            DreamBudgetEvent.UNCERTAIN,
        )
    }

    private fun accountUsage(
        entry: DreamBudgetEntry, terminalPhase: DreamAttemptPhase,
        actualInputTokens: Long?, actualOutputTokens: Long?,
    ): DreamBudgetEntry {
        // Invalid/unknown values remain null. Keep the reserved component,
        // rather than treating a missing or negative provider count as zero.
        val input = actualInputTokens?.takeIf { it >= 0L }
        val output = actualOutputTokens?.takeIf { it >= 0L }
        val conservative = charge(
            maxOf(entry.estimatedInputTokens, input ?: entry.estimatedInputTokens),
            maxOf(entry.reservedOutputTokens, output ?: entry.reservedOutputTokens),
            entry.prices,
        )
        return entry.copy(
            phase = terminalPhase,
            chargedTokens = conservative.tokens,
            chargedFeeMicros = conservative.feeMicros,
            actualInputTokens = input,
            actualOutputTokens = output,
            overflowed = conservative.overflowed,
        )
    }

    fun cancel(ledger: DreamBudgetLedger, expectedRevision: Long, attemptId: String): DreamBudgetResult {
        stateProblem(ledger, expectedRevision)?.let { return reject(it) }
        val entry = ledger.entries.find { it.attemptId == attemptId }
            ?: return reject(DreamBudgetDenial.UNKNOWN_ATTEMPT)
        return when (entry.phase) {
            DreamAttemptPhase.RESERVED -> replace(
                ledger,
                entry.copy(phase = DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH, chargedTokens = 0L, chargedFeeMicros = 0L),
                DreamBudgetEvent.CANCELLED_BEFORE_DISPATCH,
            )
            DreamAttemptPhase.DISPATCHED -> replace(
                ledger, entry.copy(phase = DreamAttemptPhase.UNCERTAIN), DreamBudgetEvent.UNCERTAIN,
            )
            else -> reject(DreamBudgetDenial.INVALID_PHASE)
        }
    }

    private fun stateProblem(ledger: DreamBudgetLedger, expectedRevision: Long): DreamBudgetDenial? {
        if (ledger.revision != expectedRevision) return DreamBudgetDenial.REVISION_CONFLICT
        if (!validLedger(ledger)) return DreamBudgetDenial.INVALID_LEDGER
        return null
    }

    private fun accessProblem(access: DreamBudgetAccess, expectedGeneration: Long): DreamBudgetDenial? = when {
        !access.enabled -> DreamBudgetDenial.OFF
        !access.persistedSourceAllowed -> DreamBudgetDenial.SOURCE_DENIED
        !access.scopeAllowed -> DreamBudgetDenial.SCOPE_DENIED
        expectedGeneration < 0L || access.generation != expectedGeneration -> DreamBudgetDenial.STALE_GENERATION
        else -> null
    }

    private fun limitsProblem(limits: DreamBudgetLimits): DreamBudgetDenial? {
        val tokens = limits.dailyTokenCap ?: return DreamBudgetDenial.INVALID_LIMITS
        val fee = limits.dailyFeeCapMicros ?: return DreamBudgetDenial.INVALID_LIMITS
        val requests = limits.dailyRequestCap ?: return DreamBudgetDenial.INVALID_LIMITS
        if (tokens < 0L || fee < 0L || requests < 0) return DreamBudgetDenial.INVALID_LIMITS
        return priceProblem(limits.prices)
    }

    private fun priceProblem(prices: DreamPriceSnapshot?): DreamBudgetDenial? {
        val price = prices ?: return DreamBudgetDenial.PRICE_REQUIRED
        val input = price.inputMicrosPerMillion ?: return DreamBudgetDenial.PRICE_REQUIRED
        val output = price.outputMicrosPerMillion ?: return DreamBudgetDenial.PRICE_REQUIRED
        if (!currencyCode.matches(price.currency) || input < 0L || output < 0L) return DreamBudgetDenial.INVALID_LIMITS
        return null
    }

    private fun budgetProblem(
        ledger: DreamBudgetLedger, day: Long, limits: DreamBudgetLimits,
        addTokens: Long, addFee: Long, addRequests: Long,
    ): DreamBudgetDenial? {
        var tokens = BigInteger.valueOf(addTokens)
        var fee = BigInteger.valueOf(addFee)
        var requests = addRequests
        val currency = requireNotNull(limits.prices).currency
        for (entry in ledger.entries) {
            if (entry.day != day || entry.phase == DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH) continue
            if (entry.prices.currency != currency) return DreamBudgetDenial.CURRENCY_MISMATCH
            if (entry.overflowed) return DreamBudgetDenial.OVERFLOW
            tokens += BigInteger.valueOf(entry.chargedTokens)
            fee += BigInteger.valueOf(entry.chargedFeeMicros)
            requests++
        }
        return when {
            tokens > BigInteger.valueOf(requireNotNull(limits.dailyTokenCap)) -> DreamBudgetDenial.TOKEN_BUDGET
            fee > BigInteger.valueOf(requireNotNull(limits.dailyFeeCapMicros)) -> DreamBudgetDenial.FEE_BUDGET
            requests > requireNotNull(limits.dailyRequestCap).toLong() -> DreamBudgetDenial.REQUEST_BUDGET
            else -> null
        }
    }

    private data class Charge(val tokens: Long, val feeMicros: Long, val overflowed: Boolean)

    private fun charge(input: Long, output: Long, price: DreamPriceSnapshot): Charge {
        val x = BigInteger.valueOf(input)
        val y = BigInteger.valueOf(output)
        val exactTokens = x + y
        val numerator = x * BigInteger.valueOf(requireNotNull(price.inputMicrosPerMillion)) +
            y * BigInteger.valueOf(requireNotNull(price.outputMicrosPerMillion))
        // Exact nonnegative fixed-micro accounting, rounded upward once.
        val exactFee = (numerator + million - BigInteger.ONE) / million
        val overflow = exactTokens > maxLong || exactFee > maxLong
        return Charge(exactTokens.min(maxLong).toLong(), exactFee.min(maxLong).toLong(), overflow)
    }

    /**
     * Validate the persisted-state shape before every transition. This guards
     * missing periods, invalid pricing, duplicate identities, negative/lowered
     * charges, and invalid phase combinations; it is not an authentication or
     * backup-import mechanism. The future DB owns transactional state integrity.
     */
    internal fun isValidSnapshot(ledger: DreamBudgetLedger): Boolean = validLedger(ledger)

    private fun validLedger(ledger: DreamBudgetLedger): Boolean {
        if (ledger.revision < 0L || ledger.revision == Long.MAX_VALUE ||
            ledger.revision < ledger.entries.size.toLong() || ledger.highWaterDay?.let { it < 0L } == true ||
            (ledger.entries.isNotEmpty() && ledger.highWaterDay == null)
        ) return false
        val attempts = HashSet<String>()
        val batches = HashSet<String>()
        val currencies = HashMap<Long, String>()
        var activeCount = 0
        for (entry in ledger.entries) {
            if (!opaqueId.matches(entry.attemptId) || !opaqueId.matches(entry.batchFingerprint) ||
                !attempts.add(entry.attemptId) || !batches.add(entry.batchFingerprint) ||
                entry.day < 0L || entry.day > (ledger.highWaterDay ?: return false) || entry.generation < 0L ||
                entry.estimatedInputTokens <= 0L || entry.reservedOutputTokens <= 0L ||
                priceProblem(entry.prices) != null ||
                entry.actualInputTokens?.let { it < 0L } == true || entry.actualOutputTokens?.let { it < 0L } == true
            ) return false

            val reserved = charge(entry.estimatedInputTokens, entry.reservedOutputTokens, entry.prices)
            if (reserved.overflowed || reserved.tokens != entry.reservedTokens || reserved.feeMicros != entry.reservedFeeMicros) {
                return false
            }
            if (entry.phase != DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH) {
                val previous = currencies.putIfAbsent(entry.day, entry.prices.currency)
                if (previous != null && previous != entry.prices.currency) return false
            }
            val noActual = entry.actualInputTokens == null && entry.actualOutputTokens == null
            when (entry.phase) {
                DreamAttemptPhase.RESERVED, DreamAttemptPhase.DISPATCHED -> {
                    activeCount++
                    if (activeCount > 1 || entry.day != ledger.highWaterDay || !noActual ||
                        entry.chargedTokens != reserved.tokens || entry.chargedFeeMicros != reserved.feeMicros || entry.overflowed
                    ) return false
                }
                DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH -> {
                    if (!noActual || entry.chargedTokens != 0L || entry.chargedFeeMicros != 0L || entry.overflowed) return false
                }
                DreamAttemptPhase.COMMITTED, DreamAttemptPhase.UNCERTAIN -> {
                    val actual = charge(
                        maxOf(entry.estimatedInputTokens, entry.actualInputTokens ?: entry.estimatedInputTokens),
                        maxOf(entry.reservedOutputTokens, entry.actualOutputTokens ?: entry.reservedOutputTokens),
                        entry.prices,
                    )
                    if (entry.chargedTokens != actual.tokens || entry.chargedFeeMicros != actual.feeMicros ||
                        entry.overflowed != actual.overflowed
                    ) return false
                }
            }
        }
        return true
    }

    private fun DreamAttemptPhase.isActive(): Boolean =
        this == DreamAttemptPhase.RESERVED || this == DreamAttemptPhase.DISPATCHED

    private fun replace(ledger: DreamBudgetLedger, entry: DreamBudgetEntry, event: DreamBudgetEvent): DreamBudgetResult =
        DreamBudgetResult.Changed(
            ledger.copy(revision = ledger.revision + 1, entries = ledger.entries.map { if (it.attemptId == entry.attemptId) entry else it }),
            event,
        )

    private fun reject(reason: DreamBudgetDenial) = DreamBudgetResult.Rejected(reason)
}
