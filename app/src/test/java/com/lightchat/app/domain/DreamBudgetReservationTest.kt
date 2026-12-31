package com.lightchat.app.domain

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamBudgetReservationTest {
    private val day = 20_800L
    private val access = DreamBudgetAccess(enabled = true, generation = 7, persistedSourceAllowed = true, scopeAllowed = true)
    private val prices = DreamPriceSnapshot("JPY", 1_000_000, 2_000_000)
    private val limits = DreamBudgetLimits(100, 140, 1, prices)
    private val broad = DreamBudgetLimits(1000, 10_000, 10, prices)
    private val empty = DreamBudgetLedger()

    private fun request(id: String = "a1", fingerprint: String = "f1", period: Long = day,
                        input: Long? = 60, output: Long? = 40) =
        DreamBudgetRequest(id, fingerprint, period, 7, input, output)

    private fun changed(result: DreamBudgetResult, event: DreamBudgetEvent): DreamBudgetLedger {
        assertTrue("Expected changed, got $result", result is DreamBudgetResult.Changed)
        result as DreamBudgetResult.Changed
        assertEquals(event, result.event)
        return result.ledger
    }

    private fun denied(reason: DreamBudgetDenial, result: DreamBudgetResult) =
        assertEquals(DreamBudgetResult.Rejected(reason), result)

    private fun reserve(state: DreamBudgetLedger = empty, r: DreamBudgetRequest = request(),
                        cap: DreamBudgetLimits = limits, auth: DreamBudgetAccess = access) =
        DreamBudgetReservation.reserve(state, state.revision, r, auth, cap)

    private fun reserved(cap: DreamBudgetLimits = limits) =
        changed(reserve(cap = cap), DreamBudgetEvent.RESERVED)

    private fun dispatch(state: DreamBudgetLedger, cap: DreamBudgetLimits = limits,
                         auth: DreamBudgetAccess = access, period: Long = day, id: String = "a1") =
        DreamBudgetReservation.grantDispatch(state, state.revision, id, period, auth, cap)

    private fun dispatched(cap: DreamBudgetLimits = limits) =
        changed(dispatch(reserved(cap), cap), DreamBudgetEvent.DISPATCH_PERMIT)

    private fun settle(state: DreamBudgetLedger, input: Long? = null, output: Long? = null,
                       auth: DreamBudgetAccess = access, id: String = "a1") =
        DreamBudgetReservation.settle(state, state.revision, id, auth, input, output)

    @Test fun defaultOffAndSourceOrScopeExclusionStopReservation() {
        denied(DreamBudgetDenial.OFF, reserve(auth = DreamBudgetAccess()))
        denied(DreamBudgetDenial.SOURCE_DENIED, reserve(auth = access.copy(persistedSourceAllowed = false)))
        denied(DreamBudgetDenial.SCOPE_DENIED, reserve(auth = access.copy(scopeAllowed = false)))
        denied(DreamBudgetDenial.STALE_GENERATION, reserve(auth = access.copy(generation = 8)))
        assertTrue(empty.entries.isEmpty())
    }

    @Test fun missingBudgetPriceOrEstimateNeverMeansZero() {
        denied(DreamBudgetDenial.INVALID_LIMITS, reserve(cap = limits.copy(dailyTokenCap = null)))
        denied(DreamBudgetDenial.INVALID_LIMITS, reserve(cap = limits.copy(dailyFeeCapMicros = null)))
        denied(DreamBudgetDenial.INVALID_LIMITS, reserve(cap = limits.copy(dailyRequestCap = null)))
        denied(DreamBudgetDenial.PRICE_REQUIRED, reserve(cap = limits.copy(prices = null)))
        denied(DreamBudgetDenial.PRICE_REQUIRED, reserve(cap = limits.copy(prices = prices.copy(outputMicrosPerMillion = null))))
        denied(DreamBudgetDenial.INVALID_ESTIMATE, reserve(r = request(input = null)))
        denied(DreamBudgetDenial.INVALID_ESTIMATE, reserve(r = request(output = null)))
    }

    @Test fun exactDailyLimitsReserveBothTokenAndFeeBeforePermit() {
        val ledger = reserved()
        assertEquals(1L, ledger.revision)
        assertEquals(day, ledger.highWaterDay)
        val entry = ledger.entries.single()
        assertEquals(DreamAttemptPhase.RESERVED, entry.phase)
        assertEquals(100L, entry.reservedTokens)
        assertEquals(140L, entry.reservedFeeMicros)
        assertEquals(100L, entry.chargedTokens)
        assertEquals(140L, entry.chargedFeeMicros)
        assertEquals(prices, entry.prices)
        assertEquals(null, entry.actualInputTokens)
        assertEquals(null, entry.actualOutputTokens)
    }

    @Test fun eachDailyHardCapIndependentlyBlocksBeforeDispatch() {
        denied(DreamBudgetDenial.TOKEN_BUDGET, reserve(cap = limits.copy(dailyTokenCap = 99)))
        denied(DreamBudgetDenial.FEE_BUDGET, reserve(cap = limits.copy(dailyFeeCapMicros = 139)))
        denied(DreamBudgetDenial.REQUEST_BUDGET, reserve(cap = limits.copy(dailyRequestCap = 0)))
    }

    @Test fun feeRoundsUpAtMicroUnitAndExplicitFreeIsNotUnknown() {
        val small = limits.copy(dailyTokenCap = 2, dailyFeeCapMicros = 1, prices = DreamPriceSnapshot("JPY", 1, 1))
        val two = request(input = 1, output = 1)
        val entry = changed(reserve(r = two, cap = small), DreamBudgetEvent.RESERVED).entries.single()
        assertEquals(1L, entry.reservedFeeMicros) // ceil((1 + 1) / 1_000_000)
        denied(DreamBudgetDenial.FEE_BUDGET, reserve(r = two, cap = small.copy(dailyFeeCapMicros = 0)))
        val free = small.copy(dailyFeeCapMicros = 0, prices = DreamPriceSnapshot("JPY", 0, 0))
        assertEquals(0L, changed(reserve(r = two, cap = free), DreamBudgetEvent.RESERVED).entries.single().reservedFeeMicros)
    }

    @Test fun negativePricesLimitsOrEstimatesCannotAuthorize() {
        denied(DreamBudgetDenial.INVALID_LIMITS, reserve(cap = limits.copy(dailyTokenCap = -1)))
        denied(DreamBudgetDenial.INVALID_LIMITS, reserve(cap = limits.copy(prices = prices.copy(inputMicrosPerMillion = -1))))
        denied(DreamBudgetDenial.INVALID_ESTIMATE, reserve(r = request(input = -1)))
        denied(DreamBudgetDenial.INVALID_ESTIMATE, reserve(r = request(output = 0)))
    }

    @Test fun overflowCannotWrapIntoAvailableBudget() {
        val huge = DreamBudgetLimits(Long.MAX_VALUE, Long.MAX_VALUE, 1, prices)
        denied(DreamBudgetDenial.OVERFLOW, reserve(r = request(input = Long.MAX_VALUE, output = 1), cap = huge))
        val hugePrice = huge.copy(prices = DreamPriceSnapshot("JPY", Long.MAX_VALUE, Long.MAX_VALUE))
        denied(DreamBudgetDenial.OVERFLOW, reserve(r = request(input = Long.MAX_VALUE / 2, output = 1), cap = hugePrice))
    }

    @Test fun staleCasCannotReserveOrGrantAndDuplicatePermitNeverSucceeds() {
        denied(DreamBudgetDenial.REVISION_CONFLICT,
            DreamBudgetReservation.reserve(empty, 1, request(), access, limits))
        val state = reserved()
        denied(DreamBudgetDenial.REVISION_CONFLICT,
            DreamBudgetReservation.grantDispatch(state, 0, "a1", day, access, limits))
        val once = changed(dispatch(state), DreamBudgetEvent.DISPATCH_PERMIT)
        assertEquals(2L, once.revision)
        assertEquals(DreamAttemptPhase.DISPATCHED, once.entries.single().phase)
        denied(DreamBudgetDenial.INVALID_PHASE, dispatch(once))
        assertEquals(100L, once.entries.single().chargedTokens)
    }

    @Test fun onlyOneActiveAttemptAndDuplicateFingerprintOrIdNeverReserveTwice() {
        val active = reserved(broad)
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(active, request(), broad))
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(active, request("a2", "f1"), broad))
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(active, request("a1", "f2"), broad))
        denied(DreamBudgetDenial.ACTIVE_ATTEMPT, reserve(active, request("a2", "f2"), broad))
    }

    @Test fun serializationRoundTripPreservesReservedThenOneDispatchMarker() {
        val before = reserved()
        val recovered = Json.decodeFromString<DreamBudgetLedger>(Json.encodeToString(before))
        assertEquals(before, recovered)
        val permitted = changed(dispatch(recovered), DreamBudgetEvent.DISPATCH_PERMIT)
        val restarted = Json.decodeFromString<DreamBudgetLedger>(Json.encodeToString(permitted))
        assertEquals(permitted, restarted)
        denied(DreamBudgetDenial.INVALID_PHASE, dispatch(restarted))
    }

    @Test fun beforeDispatchRecheckCurrentAuthorizationCapsPricesAndDay() {
        val state = reserved()
        denied(DreamBudgetDenial.OFF, dispatch(state, auth = access.copy(enabled = false)))
        denied(DreamBudgetDenial.SOURCE_DENIED, dispatch(state, auth = access.copy(persistedSourceAllowed = false)))
        denied(DreamBudgetDenial.SCOPE_DENIED, dispatch(state, auth = access.copy(scopeAllowed = false)))
        denied(DreamBudgetDenial.STALE_GENERATION, dispatch(state, auth = access.copy(generation = 8)))
        denied(DreamBudgetDenial.TOKEN_BUDGET, dispatch(state, cap = limits.copy(dailyTokenCap = 99)))
        denied(DreamBudgetDenial.PRICE_CHANGED, dispatch(state, cap = limits.copy(prices = prices.copy(inputMicrosPerMillion = 2_000_000))))
        denied(DreamBudgetDenial.DAY_CHANGED, dispatch(state, period = day + 1))
        denied(DreamBudgetDenial.CLOCK_ROLLBACK, dispatch(state, period = day - 1))
    }

    @Test fun cancelledBeforeDispatchReleasesOnlyThatReservationButKeepsDedup() {
        val state = reserved()
        val canceled = changed(DreamBudgetReservation.cancel(state, state.revision, "a1"), DreamBudgetEvent.CANCELLED_BEFORE_DISPATCH)
        val entry = canceled.entries.single()
        assertEquals(0L, entry.chargedTokens)
        assertEquals(0L, entry.chargedFeeMicros)
        assertEquals(DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH, entry.phase)
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(canceled, request("a2", "f1")))
        val next = changed(reserve(canceled, request("a2", "f2")), DreamBudgetEvent.RESERVED)
        assertEquals(2, next.entries.size)
        assertEquals(100L, next.entries.last().chargedTokens)
    }

    @Test fun cancellationAfterDispatchIsUncertainAndNeverFreesOrRepeats() {
        val state = dispatched()
        val uncertain = changed(DreamBudgetReservation.cancel(state, state.revision, "a1"), DreamBudgetEvent.UNCERTAIN)
        val entry = uncertain.entries.single()
        assertEquals(DreamAttemptPhase.UNCERTAIN, entry.phase)
        assertEquals(100L, entry.chargedTokens)
        assertEquals(140L, entry.chargedFeeMicros)
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(uncertain, request("a2", "f1")))
        denied(DreamBudgetDenial.TOKEN_BUDGET, reserve(uncertain, request("a2", "f2")))
        denied(DreamBudgetDenial.INVALID_PHASE, dispatch(uncertain))
    }

    @Test fun noUsageReportRetainsFullReserveAndExplicitZeroRemainsMeasuredZero() {
        val unknown = changed(settle(dispatched()), DreamBudgetEvent.COMMIT_ALLOWED).entries.single()
        assertEquals(DreamAttemptPhase.COMMITTED, unknown.phase)
        assertEquals(null, unknown.actualInputTokens)
        assertEquals(null, unknown.actualOutputTokens)
        assertEquals(100L, unknown.chargedTokens)
        assertEquals(140L, unknown.chargedFeeMicros)
        val zero = changed(settle(dispatched(), 0, 0), DreamBudgetEvent.COMMIT_ALLOWED).entries.single()
        assertEquals(0L, zero.actualInputTokens)
        assertEquals(0L, zero.actualOutputTokens)
        assertEquals(100L, zero.chargedTokens)
        assertEquals(140L, zero.chargedFeeMicros)
    }

    @Test fun partialActualCountsIncreaseOnlyKnownOverageAndKeepUnknownReserve() {
        val result = changed(settle(dispatched(broad), null, 65), DreamBudgetEvent.COMMIT_ALLOWED).entries.single()
        assertEquals(null, result.actualInputTokens)
        assertEquals(65L, result.actualOutputTokens)
        assertEquals(125L, result.chargedTokens) // 60 estimate + 65 actual
        assertEquals(190L, result.chargedFeeMicros) // 60 + 2 * 65
    }

    @Test fun actualOverReserveIsRecordedAndStopsNextAttempt() {
        val final = changed(settle(dispatched(), 120, 60), DreamBudgetEvent.COMMIT_ALLOWED)
        val entry = final.entries.single()
        assertEquals(180L, entry.chargedTokens)
        assertEquals(240L, entry.chargedFeeMicros)
        assertEquals(100L, entry.reservedTokens)
        assertEquals(140L, entry.reservedFeeMicros)
        denied(DreamBudgetDenial.TOKEN_BUDGET, reserve(final, request("a2", "f2", input = 1, output = 1)))
    }

    @Test fun actualOverflowRecordsKnownCountsSaturatesAndBlocksSameDay() {
        val huge = DreamBudgetLimits(Long.MAX_VALUE, Long.MAX_VALUE, 10, prices)
        val result = changed(settle(dispatched(huge), Long.MAX_VALUE, Long.MAX_VALUE), DreamBudgetEvent.COMMIT_ALLOWED)
        val entry = result.entries.single()
        assertEquals(Long.MAX_VALUE, entry.actualInputTokens)
        assertEquals(Long.MAX_VALUE, entry.actualOutputTokens)
        assertEquals(Long.MAX_VALUE, entry.chargedTokens)
        assertEquals(Long.MAX_VALUE, entry.chargedFeeMicros)
        assertTrue(entry.overflowed)
        denied(DreamBudgetDenial.OVERFLOW, reserve(result, request("a2", "f2", input = 1, output = 1), huge))
    }

    @Test fun noCommitOnRevocationAndNoSecondSettlement() {
        val sent = dispatched(broad)
        val discarded = changed(settle(sent, 80, 40, access.copy(generation = 8)), DreamBudgetEvent.REVOKED_RESULT)
        assertEquals(DreamAttemptPhase.UNCERTAIN, discarded.entries.single().phase)
        assertEquals(120L, discarded.entries.single().chargedTokens)
        assertEquals(160L, discarded.entries.single().chargedFeeMicros)
        denied(DreamBudgetDenial.INVALID_PHASE, settle(discarded))
        denied(DreamBudgetDenial.REVISION_CONFLICT,
            DreamBudgetReservation.settle(discarded, sent.revision, "a1", access, null, null))
    }

    @Test fun malformedNegativeActualUsageCannotCommitOrDropReserve() {
        val bad = changed(settle(dispatched(broad), -1, 50), DreamBudgetEvent.INVALID_USAGE_RESULT)
        val entry = bad.entries.single()
        assertEquals(DreamAttemptPhase.UNCERTAIN, entry.phase)
        assertEquals(null, entry.actualInputTokens)
        assertEquals(50L, entry.actualOutputTokens)
        assertEquals(110L, entry.chargedTokens)
        assertEquals(160L, entry.chargedFeeMicros)
    }

    @Test fun settlingBeforeDispatchNeverGrantsCommit() {
        val state = reserved()
        denied(DreamBudgetDenial.INVALID_PHASE, settle(state, 1, 1))
        denied(DreamBudgetDenial.UNKNOWN_ATTEMPT, settle(state, id = "not-present"))
    }

    @Test fun newDayGetsNewCapsButCannotRepeatFingerprintOrRollClockBack() {
        val prior = changed(settle(dispatched()), DreamBudgetEvent.COMMIT_ALLOWED)
        denied(DreamBudgetDenial.DUPLICATE_ATTEMPT, reserve(prior, request("a2", "f1", day + 1)))
        val next = changed(reserve(prior, request("a2", "f2", day + 1)), DreamBudgetEvent.RESERVED)
        assertEquals(day + 1, next.highWaterDay)
        val cancelled = changed(DreamBudgetReservation.cancel(next, next.revision, "a2"), DreamBudgetEvent.CANCELLED_BEFORE_DISPATCH)
        denied(DreamBudgetDenial.CLOCK_ROLLBACK, reserve(cancelled, request("a3", "f3", day)))
    }

    @Test fun sameDayCurrencyCannotChangeAndOldPriceSnapshotIsNeverRevalued() {
        val prior = changed(settle(dispatched(broad)), DreamBudgetEvent.COMMIT_ALLOWED)
        val otherCurrency = broad.copy(prices = DreamPriceSnapshot("USD", 1, 1))
        denied(DreamBudgetDenial.CURRENCY_MISMATCH, reserve(prior, request("a2", "f2"), otherCurrency))
        val higher = broad.copy(dailyFeeCapMicros = 400, prices = DreamPriceSnapshot("JPY", 3_000_000, 4_000_000))
        denied(DreamBudgetDenial.FEE_BUDGET, reserve(prior, request("a2", "f2"), higher))
        val next = changed(reserve(prior, request("a2", "f2"), higher.copy(dailyFeeCapMicros = 500)), DreamBudgetEvent.RESERVED)
        assertEquals(140L, next.entries.first().chargedFeeMicros)
        assertEquals(340L, next.entries.last().chargedFeeMicros)
        assertEquals(prices, next.entries.first().prices)
    }

    @Test fun freePricingStillRespectsDailyRequestCount() {
        val free = broad.copy(dailyFeeCapMicros = 0, dailyRequestCap = 1, prices = DreamPriceSnapshot("JPY", 0, 0))
        val prior = changed(settle(dispatched(free)), DreamBudgetEvent.COMMIT_ALLOWED)
        denied(DreamBudgetDenial.REQUEST_BUDGET, reserve(prior, request("a2", "f2"), free))
    }

    @Test fun corruptReloadedLedgerCannotGrantPermitOrEraseSpend() {
        val valid = reserved()
        val corrupt = valid.copy(entries = listOf(valid.entries.single().copy(chargedTokens = -1)))
        denied(DreamBudgetDenial.INVALID_LEDGER, dispatch(corrupt))
        val invalidPeriod = valid.copy(highWaterDay = null)
        denied(DreamBudgetDenial.INVALID_LEDGER, dispatch(invalidPeriod))
        val duplicate = valid.copy(entries = valid.entries + valid.entries)
        denied(DreamBudgetDenial.INVALID_LEDGER, dispatch(duplicate))
    }

    @Test fun opaqueAttemptIdentityAndSafeLedgerDebugOutput() {
        denied(DreamBudgetDenial.INVALID_REQUEST, reserve(r = request(id = "")))
        denied(DreamBudgetDenial.INVALID_REQUEST, reserve(r = request(fingerprint = "unsafe text")))
        val state = reserved()
        assertFalse(state.toString().contains("f1"))
        assertFalse(state.toString().contains("a1"))
    }
}
