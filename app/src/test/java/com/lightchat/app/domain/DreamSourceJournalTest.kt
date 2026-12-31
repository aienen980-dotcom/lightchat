package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamSourceJournalTest {
    private val consent = DreamJournalConsent(enabled = true, generation = 5)
    private val limits = DreamJournalLimits(8, 100L, 5L)
    private val empty = DreamJournalState()

    private fun message(id: String = "z1", conv: String = "c1", text: String = "I prefer Rust", timestamp: Long = 100L, parent: String? = null) =
        MessageNode(id, conv, parent, Role.USER, text, createdAt = timestamp, updatedAt = timestamp)

    private fun source(node: MessageNode = message(), branch: DreamBranchState = DreamBranchState.ACTIVE) =
        DreamJournalSource(node, persisted = true, allowed = true, branch = branch)

    private fun admission(s: DreamJournalSource = source(), origin: DreamAdmissionOrigin = DreamAdmissionOrigin.DURABLE_COMMIT,
                          observed: Long? = 5L) = DreamJournalAdmission(s, origin, observed)

    private fun changed(result: DreamJournalResult, event: DreamJournalEvent): DreamJournalState {
        assertTrue("Expected changed, got $result", result is DreamJournalResult.Changed)
        result as DreamJournalResult.Changed
        assertEquals(event, result.event)
        return result.state
    }
    private fun deny(reason: DreamJournalDenial, result: DreamJournalResult) =
        assertEquals(DreamJournalResult.Rejected(reason), result)

    private fun admit(state: DreamJournalState = empty, a: DreamJournalAdmission = admission(), policy: DreamJournalConsent = consent) =
        DreamSourceJournal.admit(state, state.revision, policy, a)
    private fun enqueued(state: DreamJournalState = empty, s: DreamJournalSource = source()) =
        changed(admit(state, admission(s)), DreamJournalEvent.ENQUEUED)
    private fun found(s: DreamJournalSource = source(), cost: Long? = 10L) = DreamSourceLookup.Found(s, cost)
    private fun live(s: DreamJournalSource = source(), cost: Long? = 10L): Map<Long, DreamSourceLookup> = mapOf(1L to found(s, cost))
    private fun prepare(state: DreamJournalState, lookup: Map<Long,DreamSourceLookup> = live(),
                        policy: DreamJournalConsent = consent, cap: DreamJournalLimits = limits) =
        DreamSourceJournal.prepare(state, state.revision, policy, lookup, cap)
    private fun prepared(state: DreamJournalState = enqueued(), lookup: Map<Long,DreamSourceLookup> = live()) =
        changed(prepare(state, lookup), DreamJournalEvent.PREPARED)
    private fun batch(state: DreamJournalState) = requireNotNull(state.activeBatch)

    private fun budgetResult(state: DreamJournalState, event: DreamBudgetEvent = DreamBudgetEvent.COMMIT_ALLOWED,
                             alternateFingerprint: String? = null, estimated: Long? = null): DreamBudgetResult.Changed {
        val b = batch(state)
        val config = DreamBudgetLimits(100_000L, 0L, 10, DreamPriceSnapshot("JPY", 0L, 0L))
        val access = DreamBudgetAccess(true, b.generation, true, true)
        val request = DreamBudgetRequest("attempt-1", alternateFingerprint ?: b.fingerprint, 20000L, b.generation,
            estimated ?: b.estimatedInputTokens.coerceAtLeast(1L), 10L)
        val reserved = DreamBudgetReservation.reserve(DreamBudgetLedger(), 0L, request, access, config) as DreamBudgetResult.Changed
        if (event == DreamBudgetEvent.RESERVED) return reserved
        val sent = DreamBudgetReservation.grantDispatch(reserved.ledger, reserved.ledger.revision, request.attemptId, request.day, access, config) as DreamBudgetResult.Changed
        if (event == DreamBudgetEvent.DISPATCH_PERMIT) return sent
        val outcome = if (event == DreamBudgetEvent.UNCERTAIN) {
            DreamBudgetReservation.recordUncertain(sent.ledger, sent.ledger.revision, request.attemptId, null, null)
        } else DreamBudgetReservation.settle(sent.ledger, sent.ledger.revision, request.attemptId, access, null, null)
        return outcome as DreamBudgetResult.Changed
    }

    private fun proposal(state: DreamJournalState, node: MessageNode = message(), batchId: String = batch(state).fingerprint,
                         emptyChanges: Boolean = false): DreamValidationResult.Accepted {
        val context = DreamValidationContext(
            batchId = batchId, conversationId = node.conversationId,
            expectedGeneration = 5L, currentGeneration = 5L, enabled = true,
            sources = mapOf("s1" to DreamSourceSnapshot(node, node, persistedAndAllowed = true)),
        )
        val change = DreamChangeSuggestion(
            operation = DreamOperation.CREATE,
            scope = MemoryScopeRef(MemoryScope.CONVERSATION, node.conversationId),
            category = MemoryCategory.PREFERENCE, content = node.content, confidence = 0.9,
            importance = 3, sensitivity = MemorySensitivity.NORMAL, evidenceKind = DreamEvidenceKind.DIRECT,
            evidence = listOf(DreamEvidence("s1", node.content)), reason = "Direct source",
        )
        return DreamProposalValidator.validate(
            DreamSuggestionBatch(batchId, if (emptyChanges) emptyList() else listOf(change)), context,
        ) as DreamValidationResult.Accepted
    }

    private fun commit(state: DreamJournalState, lookup: Map<Long,DreamSourceLookup> = live(),
                       policy: DreamJournalConsent = consent, proposalResult: DreamValidationResult = proposal(state),
                       budget: DreamBudgetResult = budgetResult(state), fingerprint: String = batch(state).fingerprint,
                       revision: Long = state.revision) =
        DreamSourceJournal.commit(state, revision, fingerprint, policy, lookup, proposalResult, budget)

    @Test fun defaultOffAndNoCommitGenerationCannotAdmit() {
        deny(DreamJournalDenial.OFF, admit(policy = DreamJournalConsent()))
        deny(DreamJournalDenial.STALE_GENERATION, admit(a = admission(observed = null)))
        deny(DreamJournalDenial.STALE_GENERATION, admit(a = admission(observed = 4L)))
        assertTrue(empty.events.isEmpty())
    }

    @Test fun importedAndTemporaryAreNeverSourceEventsEvenWithConsent() {
        deny(DreamJournalDenial.ORIGIN_DENIED, admit(a = admission(origin = DreamAdmissionOrigin.RESTORE)))
        deny(DreamJournalDenial.ORIGIN_DENIED, admit(a = admission(origin = DreamAdmissionOrigin.TEMPORARY),
            policy = consent.copy(historicalBackfillAllowed = true)))
    }

    @Test fun historicalBackfillRequiresExplicitIndependentOptInAndActiveBranch() {
        deny(DreamJournalDenial.HISTORY_NOT_AUTHORIZED, admit(a = admission(origin = DreamAdmissionOrigin.HISTORICAL_BACKFILL)))
        val allowed = consent.copy(historicalBackfillAllowed = true)
        deny(DreamJournalDenial.SOURCE_INELIGIBLE,
            admit(a = admission(source(branch = DreamBranchState.UNRESOLVED), DreamAdmissionOrigin.HISTORICAL_BACKFILL), policy = allowed))
        val imported = changed(admit(a = admission(origin = DreamAdmissionOrigin.HISTORICAL_BACKFILL), policy = allowed), DreamJournalEvent.ENQUEUED)
        assertEquals(DreamAdmissionOrigin.HISTORICAL_BACKFILL, imported.events.single().origin)
    }

    @Test fun durableAllowedCompletedUserOnlyAndNeverCredentialsOrAttachments() {
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source().copy(persisted = false))))
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source().copy(allowed = false))))
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source(message().copy(role = Role.ASSISTANT)))))
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source(message().copy(status = MessageStatus.PENDING)))))
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source(branch = DreamBranchState.INACTIVE))))
        deny(DreamJournalDenial.SOURCE_INELIGIBLE, admit(a = admission(source(message().copy(attachmentIds = listOf("attachment"))))))
        deny(DreamJournalDenial.CREDENTIAL, admit(a = admission(source(message(text = "sk-synthetic123456789012345")))))
    }

    @Test fun newDurableCommitBeforeLeafUpdateWaitsRatherThanDiscardingSource() {
        val unresolved = source(branch = DreamBranchState.UNRESOLVED)
        val state = enqueued(s = unresolved)
        deny(DreamJournalDenial.BRANCH_UNRESOLVED, prepare(state, live(unresolved)))
        val ready = prepared(state, live(source()))
        assertEquals(listOf(1L), batch(ready).events.map { it.sequence })
        assertEquals(0L, ready.cursor)
    }

    @Test fun monotonicSequenceDoesNotDependOnTimeOrLexicalMessageIdAndPreventsDuplicateRevision() {
        val first = enqueued()
        val secondSource = source(message(id = "a1", timestamp = 100L))
        val second = enqueued(first, secondSource)
        val third = enqueued(second, source(message(id = "a0", timestamp = 90L)))
        assertEquals(listOf(1L, 2L, 3L), third.events.map { it.sequence })
        assertEquals(listOf("z1", "a1", "a0"), third.events.map { it.key.messageId })
        deny(DreamJournalDenial.DUPLICATE_REVISION, admit(third, admission(secondSource)))
    }

    @Test fun exactRawRevisionAndParentIdentityDifferEvenAtSameTimestamp() {
        val first = enqueued()
        val whitespaceEdit = enqueued(first, source(message(text = " i  prefer rust ")))
        val parentEdit = enqueued(whitespaceEdit, source(message(parent = "p1")))
        assertNotEquals(first.events[0].key.revisionHash, whitespaceEdit.events[1].key.revisionHash)
        assertNotEquals(first.events[0].key.revisionHash, parentEdit.events[2].key.revisionHash)
        assertTrue(first.events[0].key.revisionHash.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun journalAndRealTypedEvidenceShareExactRevisionIdentity() {
        val state = prepared()
        val plan = proposal(state)
        assertEquals(batch(state).events.single().key.revisionHash, plan.changes.single().evidence.single().revisionHash)
    }

    @Test fun actualBatchOnlyUsesContiguousSameConversationAndNeverCrossesInterleaving() {
        val a = source(message(id = "m1", conv = "c1"))
        val b = source(message(id = "m2", conv = "c2"))
        val c = source(message(id = "m3", conv = "c1"))
        val state = enqueued(enqueued(enqueued(empty, a), b), c)
        val lookup = mapOf(1L to found(a), 2L to found(b), 3L to found(c))
        val first = prepared(state, lookup)
        assertEquals(listOf(1L), batch(first).events.map { it.sequence })
        assertEquals("c1", batch(first).conversationId)
        val committed = changed(commit(first, lookup, proposalResult = proposal(first, a.message)), DreamJournalEvent.COMMITTED)
        val next = prepared(committed, lookup)
        assertEquals(listOf(2L), batch(next).events.map { it.sequence })
        assertEquals("c2", batch(next).conversationId)
    }

    @Test fun estimatedBatchBudgetAndEventCapAreHardAndContinueLater() {
        val a = source(message(id = "m1"))
        val b = source(message(id = "m2"))
        val pending = enqueued(enqueued(empty, a), b)
        val rows = mapOf(1L to found(a, 25), 2L to found(b, 30))
        val result = changed(prepare(pending, rows, cap = DreamJournalLimits(8, 35, 10)), DreamJournalEvent.PREPARED)
        assertEquals(listOf(1L), batch(result).events.map { it.sequence })
        assertEquals(35L, batch(result).estimatedInputTokens)
        val single = changed(prepare(pending, rows, cap = DreamJournalLimits(1, 100, 5)), DreamJournalEvent.PREPARED)
        assertEquals(listOf(1L), batch(single).events.map { it.sequence })
    }

    @Test fun unknownUnderestimatedOrTooSmallBudgetNeverConsumesFirstEvent() {
        val pending = enqueued()
        deny(DreamJournalDenial.BUDGET_TOO_SMALL, prepare(pending, cap = DreamJournalLimits(8, 14, 5)))
        deny(DreamJournalDenial.INVALID_ESTIMATE, prepare(pending, live(cost = null)))
        deny(DreamJournalDenial.INVALID_ESTIMATE, prepare(pending, live(cost = 1)))
        deny(DreamJournalDenial.INVALID_LIMITS, prepare(pending, cap = DreamJournalLimits(8, null, 5)))
        assertEquals(0L, pending.cursor)
    }

    @Test fun missingLookupIsNotAuthoritativeDeletionAndInactiveSourceCanSkipExactlyHead() {
        val pending = enqueued(enqueued(), source(message(id = "m2")))
        deny(DreamJournalDenial.NEED_LIVE_SOURCE, prepare(pending, emptyMap()))
        val deleted = changed(prepare(pending, mapOf(1L to DreamSourceLookup.Missing)), DreamJournalEvent.SKIPPED_STALE)
        assertEquals(1L, deleted.cursor)
        val next = prepared(deleted, mapOf(2L to found(source(message(id = "m2")))))
        assertEquals(listOf(2L), batch(next).events.map { it.sequence })
        val inactive = changed(prepare(pending, live(source(branch = DreamBranchState.INACTIVE))), DreamJournalEvent.SKIPPED_INELIGIBLE)
        assertEquals(1L, inactive.cursor)
    }

    @Test fun staleRevisionOrRevokedGenerationCannotBeSent() {
        val old = enqueued()
        val stale = changed(prepare(old, live(source(message(text = "Edited")))), DreamJournalEvent.SKIPPED_STALE)
        assertEquals(1L, stale.cursor)
        val oldPolicy = changed(prepare(old, policy = consent.copy(generation = 6)), DreamJournalEvent.SKIPPED_STALE)
        assertEquals(1L, oldPolicy.cursor)
        deny(DreamJournalDenial.OFF, prepare(old, policy = consent.copy(enabled = false)))
    }

    @Test fun serializationRetainsMetadataOnlyAndActiveTicketCannotBeReplanned() {
        val state = prepared()
        val encoded = Json.encodeToString(state)
        assertFalse(encoded.contains("I prefer Rust"))
        val restored = Json.decodeFromString<DreamJournalState>(encoded)
        assertEquals(state, restored)
        assertEquals(batch(state).fingerprint, batch(restored).fingerprint)
        deny(DreamJournalDenial.ACTIVE_BATCH, prepare(restored))
    }

    @Test fun realTypedAndBudgetCommittedPlanAdvancesCursorExactlyOnce() {
        val state = prepared()
        val committed = changed(commit(state), DreamJournalEvent.COMMITTED)
        assertEquals(1L, committed.cursor)
        assertEquals(null, committed.activeBatch)
        assertTrue(batch(state).fingerprint in committed.terminalFingerprints)
        deny(DreamJournalDenial.REPLAY, DreamSourceJournal.commit(
            committed, committed.revision, batch(state).fingerprint, consent, live(), proposal(state), budgetResult(state),
        ))
        deny(DreamJournalDenial.NO_WORK, prepare(committed))
    }

    @Test fun commitMustUseActualSameBatchBudgetAndEvenEmptyPlanIdentity() {
        val state = prepared()
        deny(DreamJournalDenial.BUDGET_NOT_COMMITTED, commit(state, budget = budgetResult(state, DreamBudgetEvent.RESERVED)))
        deny(DreamJournalDenial.BUDGET_NOT_COMMITTED, commit(state, budget = budgetResult(state, DreamBudgetEvent.UNCERTAIN)))
        deny(DreamJournalDenial.BUDGET_NOT_COMMITTED, commit(state, budget = budgetResult(state, alternateFingerprint = "different")))
        deny(DreamJournalDenial.BUDGET_NOT_COMMITTED,
            commit(state, budget = budgetResult(state, estimated = batch(state).estimatedInputTokens - 1)))
        deny(DreamJournalDenial.PLAN_NOT_AUTHORIZED, commit(state, proposalResult = proposal(state, batchId = "different", emptyChanges = true)))
        val emptyPlan = changed(commit(state, proposalResult = proposal(state, emptyChanges = true)), DreamJournalEvent.COMMITTED)
        assertEquals(1L, emptyPlan.cursor)
    }

    @Test fun commitRechecksProposalEvidenceAndScopeAgainstActiveBatch() {
        val state = prepared()
        deny(DreamJournalDenial.PLAN_NOT_AUTHORIZED, commit(state, proposalResult = proposal(state, node = message(id = "foreign"))))
        val valid = proposal(state)
        val forgedScope = valid.copy(changes = valid.changes.map {
            it.copy(scope = MemoryScopeRef(MemoryScope.GLOBAL), disposition = DreamDisposition.AUTO_CREATE)
        })
        deny(DreamJournalDenial.PLAN_NOT_AUTHORIZED, commit(state, proposalResult = forgedScope))
    }

    @Test fun responseCannotCommitAfterSourceDeletionEditBranchChangeOrRevocation() {
        val state = prepared()
        deny(DreamJournalDenial.STALE_SOURCE, commit(state, lookup = mapOf(1L to DreamSourceLookup.Missing)))
        deny(DreamJournalDenial.STALE_SOURCE, commit(state, lookup = live(source(message(text = "Edited")))))
        deny(DreamJournalDenial.STALE_SOURCE, commit(state, lookup = live(source(branch = DreamBranchState.INACTIVE))))
        deny(DreamJournalDenial.OFF, commit(state, policy = consent.copy(enabled = false)))
        deny(DreamJournalDenial.STALE_GENERATION, commit(state, policy = consent.copy(generation = 6)))
        assertEquals(0L, state.cursor)
    }

    @Test fun freshCasRequiredAndNewDurableCommitWhilePreparedDoesNotLoseLaterEvent() {
        deny(DreamJournalDenial.REVISION_CONFLICT, DreamSourceJournal.admit(empty, 1L, consent, admission()))
        val state = prepared()
        val later = enqueued(state, source(message(id = "later")))
        deny(DreamJournalDenial.REVISION_CONFLICT, commit(later, revision = state.revision))
        val committed = changed(commit(later), DreamJournalEvent.COMMITTED)
        assertEquals(1L, committed.cursor)
        val next = prepared(committed, mapOf(2L to found(source(message(id = "later")))))
        assertEquals(listOf(2L), batch(next).events.map { it.sequence })
    }

    @Test fun discardRequiresNoActiveBudgetAndNeverReplaysUncertainBatch() {
        val state = prepared()
        val fingerprint = batch(state).fingerprint
        val reserved = budgetResult(state, DreamBudgetEvent.RESERVED).ledger
        deny(DreamJournalDenial.BUDGET_NOT_TERMINAL,
            DreamSourceJournal.discard(state, state.revision, fingerprint, reserved))
        val sent = budgetResult(state, DreamBudgetEvent.DISPATCH_PERMIT).ledger
        deny(DreamJournalDenial.BUDGET_NOT_TERMINAL,
            DreamSourceJournal.discard(state, state.revision, fingerprint, sent))
        val uncertain = budgetResult(state, DreamBudgetEvent.UNCERTAIN).ledger
        val discarded = changed(DreamSourceJournal.discard(state, state.revision, fingerprint, uncertain), DreamJournalEvent.DISCARDED)
        assertEquals(1L, discarded.cursor)
        deny(DreamJournalDenial.REPLAY, DreamSourceJournal.discard(discarded, discarded.revision, fingerprint, uncertain))
        val unreserved = changed(DreamSourceJournal.discard(state, state.revision, fingerprint, DreamBudgetLedger()), DreamJournalEvent.DISCARDED)
        assertEquals(1L, unreserved.cursor)
    }

    @Test fun corruptJournalOrSequenceOverflowFailClosed() {
        val state = enqueued()
        val duplicate = state.copy(events = state.events + state.events)
        deny(DreamJournalDenial.INVALID_STATE, prepare(duplicate))
        deny(DreamJournalDenial.INVALID_STATE, prepare(state.copy(cursor = 9L)))
        deny(DreamJournalDenial.OVERFLOW, admit(empty.copy(nextSequence = Long.MAX_VALUE)))
    }
}
