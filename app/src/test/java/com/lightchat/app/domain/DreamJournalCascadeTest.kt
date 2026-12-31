package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure transitions on the shape produced by the actual v5 source FK cascade. */
class DreamJournalCascadeTest {
    private val consent = DreamJournalConsent(enabled = true, generation = 9)
    private val cap = DreamJournalLimits(2, 100L, 5L)
    private val rows = listOf(
        MessageNode("u1", "c1", null, Role.USER, "Synthetic durable source one"),
        MessageNode("u2", "c1", "u1", Role.USER, "Synthetic durable source two"),
        MessageNode("u3", "c2", null, Role.USER, "Synthetic durable source three"),
    ).map { DreamJournalSource(it, persisted = true, allowed = true, branch = DreamBranchState.ACTIVE) }
    private val lookup: Map<Long, DreamSourceLookup> = rows.mapIndexed { i, r ->
        (i + 1L) to DreamSourceLookup.Found(r, 20L)
    }.toMap()

    private fun changed(result: DreamJournalResult, event: DreamJournalEvent): DreamJournalState {
        assertTrue("Expected changed, got $result", result is DreamJournalResult.Changed)
        result as DreamJournalResult.Changed
        assertEquals(event, result.event)
        return result.state
    }

    private fun prepared(): DreamJournalState {
        var s = DreamJournalState()
        for (row in rows) {
            s = changed(DreamSourceJournal.admit(s, s.revision, consent,
                DreamJournalAdmission(row, DreamAdmissionOrigin.DURABLE_COMMIT, 9L)), DreamJournalEvent.ENQUEUED)
        }
        val result = changed(DreamSourceJournal.prepare(s, s.revision, consent, lookup, cap), DreamJournalEvent.PREPARED)
        assertEquals(listOf(1L,2L), result.activeBatch!!.events.map { it.sequence })
        return result
    }

    private fun budget(state: DreamJournalState, terminal: DreamBudgetEvent): DreamBudgetResult.Changed {
        val ticket = requireNotNull(state.activeBatch)
        val price = DreamPriceSnapshot("JPY", 0L, 0L)
        val limits = DreamBudgetLimits(1000L, 0L, 10, price)
        val access = DreamBudgetAccess(true, 9L, true, true)
        val request = DreamBudgetRequest("a1", ticket.fingerprint, 10L, 9L, ticket.estimatedInputTokens, 10L)
        val reserved = DreamBudgetReservation.reserve(DreamBudgetLedger(), 0, request, access, limits) as DreamBudgetResult.Changed
        if (terminal == DreamBudgetEvent.RESERVED) return reserved
        val sent = DreamBudgetReservation.grantDispatch(reserved.ledger, reserved.ledger.revision, "a1", 10L, access, limits) as DreamBudgetResult.Changed
        return (if (terminal == DreamBudgetEvent.UNCERTAIN) {
            DreamBudgetReservation.recordUncertain(sent.ledger, sent.ledger.revision, "a1", null, null)
        } else DreamBudgetReservation.settle(sent.ledger, sent.ledger.revision, "a1", access, null, null)) as DreamBudgetResult.Changed
    }

    @Test fun oneCascadedSourceCanBeDiscardedAfterActualUncertainBudgetAndLaterEventSurvives() {
        val original = prepared()
        val ticket = original.activeBatch!!
        // SQL cascade removed seq1, immutable ticket still holds both refs.
        val surviving = original.copy(events = original.events.filter { it.sequence != 1L })
        val done = changed(DreamSourceJournal.discard(surviving, surviving.revision, ticket.fingerprint,
            budget(original, DreamBudgetEvent.UNCERTAIN).ledger), DreamJournalEvent.DISCARDED)
        assertEquals(2L, done.cursor)
        assertTrue(ticket.fingerprint in done.terminalFingerprints)
        val next = changed(DreamSourceJournal.prepare(done,done.revision,consent,lookup,cap),DreamJournalEvent.PREPARED)
        assertEquals(listOf(3L), next.activeBatch!!.events.map { it.sequence })
    }

    @Test fun staleFoundSourceLookupCannotCommitWhenItsRealEventWasCascaded() {
        val original = prepared()
        val ticket = original.activeBatch!!
        val surviving = original.copy(events = original.events.filter { it.sequence != 1L })
        val node = rows.first().message
        val context = DreamValidationContext(ticket.fingerprint,"c1",9,9,
            mapOf("s1" to DreamSourceSnapshot(node,node,persistedAndAllowed=true)),enabled=true)
        val plan = DreamProposalValidator.validate(DreamSuggestionBatch(ticket.fingerprint,emptyList()),context)
        assertTrue(plan is DreamValidationResult.Accepted)
        val commit = DreamSourceJournal.commit(surviving,surviving.revision,ticket.fingerprint,consent,
            lookup,plan,budget(original,DreamBudgetEvent.COMMIT_ALLOWED))
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.STALE_SOURCE),commit)
        assertEquals(0L,surviving.cursor)
    }

    @Test fun allActiveSourceRowsCascadedStillAllowUnreservedDiscardOnlyToOriginalLastSeq() {
        val original = prepared()
        val ticket = original.activeBatch!!
        val surviving = original.copy(events = original.events.filter { it.sequence > 2L })
        val done = changed(DreamSourceJournal.discard(surviving,surviving.revision,ticket.fingerprint,DreamBudgetLedger()),
            DreamJournalEvent.DISCARDED)
        assertEquals(2L,done.cursor)
        assertEquals(listOf(3L),done.events.map { it.sequence })
    }

    @Test fun deletedSourceCannotBypassActiveBudgetSettlementRequirement() {
        val original = prepared()
        val ticket = original.activeBatch!!
        val surviving = original.copy(events = original.events.filter { it.sequence != 2L })
        val result = DreamSourceJournal.discard(surviving,surviving.revision,ticket.fingerprint,
            budget(original,DreamBudgetEvent.RESERVED).ledger)
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.BUDGET_NOT_TERMINAL),result)
    }

    @Test fun unrelatedPendingEventInsideTicketRangeCannotBeSkippedByDiscard() {
        val original = prepared()
        val ticket = original.activeBatch!!
        val unrelated = original.events.last().copy(sequence = 1L)
        // Corrupt snapshot has a different live event at seq1: do not treat
        // it as a ghost of the original ticket and advance past it.
        val wrong = original.copy(events = listOf(unrelated, original.events[1]))
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.INVALID_STATE),
            DreamSourceJournal.discard(wrong,wrong.revision,ticket.fingerprint,DreamBudgetLedger()))
    }
}
