package com.lightchat.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamBudgetUncertainTest {
    private val day = 20_800L
    private val access = DreamBudgetAccess(enabled = true, generation = 1, persistedSourceAllowed = true, scopeAllowed = true)
    private val prices = DreamPriceSnapshot("JPY", 1_000_000, 2_000_000)
    private val exact = DreamBudgetLimits(100, 140, 1, prices)
    private val broad = DreamBudgetLimits(1000, 10_000, 10, prices)
    private val request = DreamBudgetRequest("a1", "f1", day, 1, 60, 40)

    private fun changed(result: DreamBudgetResult, event: DreamBudgetEvent): DreamBudgetLedger {
        assertTrue("Expected changed, got $result", result is DreamBudgetResult.Changed)
        result as DreamBudgetResult.Changed
        assertEquals(event, result.event)
        return result.ledger
    }

    private fun reserved(cap: DreamBudgetLimits = exact) = changed(
        DreamBudgetReservation.reserve(DreamBudgetLedger(), 0, request, access, cap),
        DreamBudgetEvent.RESERVED,
    )

    private fun dispatched(cap: DreamBudgetLimits = exact): DreamBudgetLedger {
        val ledger = reserved(cap)
        return changed(DreamBudgetReservation.grantDispatch(ledger, ledger.revision, "a1", day, access, cap), DreamBudgetEvent.DISPATCH_PERMIT)
    }

    private fun uncertain(state: DreamBudgetLedger, input: Long?, output: Long?) = changed(
        DreamBudgetReservation.recordUncertain(state, state.revision, "a1", input, output),
        DreamBudgetEvent.UNCERTAIN,
    )

    private fun deny(reason: DreamBudgetDenial, result: DreamBudgetResult) =
        assertEquals(DreamBudgetResult.Rejected(reason), result)

    @Test fun knownPartialFailedResponseKeepsUnknownComponentAndRecordsOverageWithoutCommit() {
        val state = uncertain(dispatched(broad), null, 65)
        val entry = state.entries.single()
        assertEquals(DreamAttemptPhase.UNCERTAIN, entry.phase)
        assertEquals(null, entry.actualInputTokens)
        assertEquals(65L, entry.actualOutputTokens)
        assertEquals(125L, entry.chargedTokens)
        assertEquals(190L, entry.chargedFeeMicros)
        deny(DreamBudgetDenial.INVALID_PHASE,
            DreamBudgetReservation.settle(state, state.revision, "a1", access, 60, 65))
        deny(DreamBudgetDenial.INVALID_PHASE,
            DreamBudgetReservation.grantDispatch(state, state.revision, "a1", day, access, broad))
        deny(DreamBudgetDenial.DUPLICATE_ATTEMPT,
            DreamBudgetReservation.reserve(state, state.revision, request.copy(attemptId = "a2"), access, broad))
    }

    @Test fun knownFailureOverageStopsNewAttemptEvenIfNoProposalWasCommitted() {
        val state = uncertain(dispatched(), 120, 60)
        val entry = state.entries.single()
        assertEquals(180L, entry.chargedTokens)
        assertEquals(240L, entry.chargedFeeMicros)
        deny(DreamBudgetDenial.TOKEN_BUDGET, DreamBudgetReservation.reserve(
            state, state.revision, request.copy(attemptId = "a2", batchFingerprint = "f2"), access, exact,
        ))
    }

    @Test fun unknownFailedUsageStillPreservesReserve() {
        val entry = uncertain(dispatched(), null, null).entries.single()
        assertEquals(null, entry.actualInputTokens)
        assertEquals(null, entry.actualOutputTokens)
        assertEquals(100L, entry.chargedTokens)
        assertEquals(140L, entry.chargedFeeMicros)
    }

    @Test fun reportedZeroIsPreservedButDoesNotReleaseReserveAndNegativeIsUnknown() {
        val zero = uncertain(dispatched(), 0, 0).entries.single()
        assertEquals(0L, zero.actualInputTokens)
        assertEquals(0L, zero.actualOutputTokens)
        assertEquals(100L, zero.chargedTokens)
        assertEquals(140L, zero.chargedFeeMicros)
        val invalid = uncertain(dispatched(broad), -1, 50).entries.single()
        assertEquals(null, invalid.actualInputTokens)
        assertEquals(50L, invalid.actualOutputTokens)
        assertEquals(110L, invalid.chargedTokens)
        assertEquals(160L, invalid.chargedFeeMicros)
    }

    @Test fun uncertainSettlementRequiresDispatchAndFreshRevision() {
        val prepared = reserved()
        deny(DreamBudgetDenial.INVALID_PHASE,
            DreamBudgetReservation.recordUncertain(prepared, prepared.revision, "a1", 120, 60))
        val sent = dispatched()
        deny(DreamBudgetDenial.REVISION_CONFLICT,
            DreamBudgetReservation.recordUncertain(sent, sent.revision - 1, "a1", 120, 60))
    }

    @Test fun uncertainSettlementCannotRepeatAndRemainsNonCommit() {
        val sent = dispatched()
        val terminal = uncertain(sent, null, null)
        deny(DreamBudgetDenial.INVALID_PHASE,
            DreamBudgetReservation.recordUncertain(terminal, terminal.revision, "a1", 200, 200))
        deny(DreamBudgetDenial.INVALID_PHASE,
            DreamBudgetReservation.settle(terminal, terminal.revision, "a1", access, 60, 40))
    }

    @Test fun knownUncertainOverflowFailsClosedSameDay() {
        val huge = DreamBudgetLimits(Long.MAX_VALUE, Long.MAX_VALUE, 10, prices)
        val state = uncertain(dispatched(huge), Long.MAX_VALUE, Long.MAX_VALUE)
        val entry = state.entries.single()
        assertEquals(Long.MAX_VALUE, entry.actualInputTokens)
        assertEquals(Long.MAX_VALUE, entry.actualOutputTokens)
        assertEquals(Long.MAX_VALUE, entry.chargedTokens)
        assertEquals(Long.MAX_VALUE, entry.chargedFeeMicros)
        assertTrue(entry.overflowed)
        deny(DreamBudgetDenial.OVERFLOW, DreamBudgetReservation.reserve(
            state, state.revision, request.copy(attemptId = "a2", batchFingerprint = "f2", estimatedInputTokens = 1, reservedOutputTokens = 1), access, huge,
        ))
    }
}
