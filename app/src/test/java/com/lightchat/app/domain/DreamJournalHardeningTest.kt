package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressions against the actual initial 109/109 pure journal candidate. */
class DreamJournalHardeningTest {
    private val allowed = DreamJournalConsent(enabled = true, generation = 5, historicalBackfillAllowed = true)
    private val revokedHistory = allowed.copy(historicalBackfillAllowed = false)
    private val limits = DreamJournalLimits(8, 100L, 5L)

    private fun row(id: String = "u1") = DreamJournalSource(
        MessageNode(id, "c1", null, Role.USER, "This is a clearly longer durable user statement."),
        persisted = true, allowed = true, branch = DreamBranchState.ACTIVE,
    )

    private fun changed(result: DreamJournalResult, event: DreamJournalEvent): DreamJournalState {
        assertTrue("Expected changed, got $result", result is DreamJournalResult.Changed)
        result as DreamJournalResult.Changed
        assertEquals(event, result.event)
        return result.state
    }

    private fun admit(state: DreamJournalState = DreamJournalState(), source: DreamJournalSource = row(),
                      origin: DreamAdmissionOrigin = DreamAdmissionOrigin.HISTORICAL_BACKFILL) =
        changed(DreamSourceJournal.admit(state, state.revision, allowed, DreamJournalAdmission(source, origin, 5L)),
            DreamJournalEvent.ENQUEUED)

    private fun lookup(source: DreamJournalSource = row(), sequence: Long = 1L): Map<Long, DreamSourceLookup> =
        mapOf(sequence to DreamSourceLookup.Found(source, 40L))

    private fun prepare(state: DreamJournalState, consent: DreamJournalConsent = allowed,
                        sources: Map<Long, DreamSourceLookup> = lookup()) =
        DreamSourceJournal.prepare(state, state.revision, consent, sources, limits)

    private fun active(state: DreamJournalState = admit()) =
        changed(prepare(state), DreamJournalEvent.PREPARED)

    private fun budget(state: DreamJournalState, estimate: Long): DreamBudgetResult {
        val batch = requireNotNull(state.activeBatch)
        val cap = DreamBudgetLimits(1000L, 0L, 10, DreamPriceSnapshot("JPY", 0L, 0L))
        val access = DreamBudgetAccess(true, 5L, true, true)
        val req = DreamBudgetRequest("a1", batch.fingerprint, 10L, 5L, estimate, 5L)
        val reserved = DreamBudgetReservation.reserve(DreamBudgetLedger(), 0L, req, access, cap) as DreamBudgetResult.Changed
        val sent = DreamBudgetReservation.grantDispatch(reserved.ledger, reserved.ledger.revision, "a1", 10L, access, cap) as DreamBudgetResult.Changed
        return DreamBudgetReservation.settle(sent.ledger, sent.ledger.revision, "a1", access, null, null)
    }

    private fun plan(state: DreamJournalState, source: DreamJournalSource = row()): DreamValidationResult {
        val ticket = requireNotNull(state.activeBatch)
        val node = source.message
        val context = DreamValidationContext(ticket.fingerprint, node.conversationId, 5L, 5L,
            mapOf("s1" to DreamSourceSnapshot(node, node, persistedAndAllowed = true)), enabled = true)
        val change = DreamChangeSuggestion(
            DreamOperation.CREATE, MemoryScopeRef(MemoryScope.CONVERSATION, node.conversationId),
            MemoryCategory.FACT, node.content, 0.9, 3, MemorySensitivity.NORMAL, DreamEvidenceKind.DIRECT,
            listOf(DreamEvidence("s1", node.content)), "Candidate",
        )
        return DreamProposalValidator.validate(DreamSuggestionBatch(ticket.fingerprint, listOf(change)), context)
    }

    @Test fun historicalOptInRevokedWithinSameGenerationCannotPrepare() {
        val state = admit()
        val skipped = changed(prepare(state, revokedHistory), DreamJournalEvent.SKIPPED_INELIGIBLE)
        assertEquals(1L, skipped.cursor)
        assertEquals(null, skipped.activeBatch)
    }

    @Test fun lateHistoricalResponseCannotCommitAfterSameGenerationOptInRevocation() {
        val state = active()
        val batch = requireNotNull(state.activeBatch)
        val result = DreamSourceJournal.commit(
            state, state.revision, batch.fingerprint, revokedHistory, lookup(),
            plan(state), budget(state, batch.estimatedInputTokens),
        )
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.STALE_SOURCE), result)
        assertEquals(0L, state.cursor)
    }

    @Test fun queuedNewDurableMessageRemainsEligibleButRevokedHistoryCannotJoinItsBatch() {
        val newRow = row("new")
        val historical = row("historic")
        val state = admit(admit(source = newRow, origin = DreamAdmissionOrigin.DURABLE_COMMIT), historical)
        val sources = lookup(newRow) + lookup(historical, 2L)
        val prepared = changed(prepare(state, revokedHistory, sources), DreamJournalEvent.PREPARED)
        val batch = requireNotNull(prepared.activeBatch)
        assertEquals(listOf(1L), batch.events.map { it.sequence })
        val committed = changed(DreamSourceJournal.commit(
            prepared, prepared.revision, batch.fingerprint, revokedHistory, sources,
            plan(prepared, newRow), budget(prepared, batch.estimatedInputTokens),
        ), DreamJournalEvent.COMMITTED)
        assertEquals(1L, committed.cursor)
        val skipped = changed(prepare(committed, revokedHistory, sources), DreamJournalEvent.SKIPPED_INELIGIBLE)
        assertEquals(2L, skipped.cursor)
    }

    @Test fun tamperedTicketCannotReduceRequiredBudgetBelowLiveRawEstimate() {
        val original = active(admit(origin = DreamAdmissionOrigin.DURABLE_COMMIT))
        val ticket = requireNotNull(original.activeBatch)
        assertTrue(ContextBudget.estimateTokens(row().message.content) > 1)
        val tampered = original.copy(activeBatch = ticket.copy(estimatedInputTokens = 1L))
        val result = DreamSourceJournal.commit(
            tampered, tampered.revision, ticket.fingerprint, allowed, lookup(),
            plan(tampered), budget(tampered, 1L),
        )
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.BUDGET_NOT_COMMITTED), result)
        assertEquals(0L, tampered.cursor)
    }

    @Test fun evenLargerActualReservationCannotAuthenticateCorruptLowerEstimate() {
        val original = active(admit(origin = DreamAdmissionOrigin.DURABLE_COMMIT))
        val ticket = requireNotNull(original.activeBatch)
        val tampered = original.copy(activeBatch = ticket.copy(estimatedInputTokens = 1L))
        val result = DreamSourceJournal.commit(
            tampered, tampered.revision, ticket.fingerprint, allowed, lookup(),
            plan(tampered), budget(tampered, 100L),
        )
        assertEquals(DreamJournalResult.Rejected(DreamJournalDenial.BUDGET_NOT_COMMITTED), result)
    }

    @Test fun honestNewDurableTicketStillCommitsAfterHistoryIsDisabled() {
        val state = active(admit(origin = DreamAdmissionOrigin.DURABLE_COMMIT))
        val ticket = requireNotNull(state.activeBatch)
        val next = changed(DreamSourceJournal.commit(
            state, state.revision, ticket.fingerprint, revokedHistory, lookup(),
            plan(state), budget(state, ticket.estimatedInputTokens),
        ), DreamJournalEvent.COMMITTED)
        assertEquals(1L, next.cursor)
    }
}
