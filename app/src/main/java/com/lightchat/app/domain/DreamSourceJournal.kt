package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role

/**
 * Pure source journal/cursor transition planner. A snapshot is not SQLite:
 * the future durable repository must supply complete ordered journal facts,
 * authorized commit/backfill receipts, authoritative branch/source lookups,
 * and CAS all proposed changes atomically with the actual budget/proposals.
 * No work is scheduled and no provider is called by this planner.
 */
object DreamSourceJournal {
    const val MAX_BATCH_EVENTS = 16
    private val digestPattern = Regex("[0-9a-f]{64}")

    fun admit(
        state: DreamJournalState, expectedRevision: Long, consent: DreamJournalConsent,
        admission: DreamJournalAdmission,
    ): DreamJournalResult {
        stateProblem(state, expectedRevision)?.let { return reject(it) }
        admissionProblem(consent, admission)?.let { return reject(it) }
        val message = admission.source.message
        val hash = DreamSourceRevision.hash(message) ?: return reject(DreamJournalDenial.SOURCE_INELIGIBLE)
        val key = DreamSourceKey(message.id, message.conversationId, hash)
        // An immutable in-flight ticket keeps its original identity even
        // when source event rows were cascaded away by message deletion.
        val knownRefs = state.events.asSequence() + state.activeBatch?.events.orEmpty().asSequence()
        if (knownRefs.any { it.key.messageId == key.messageId && it.key.conversationId != key.conversationId }) {
            return reject(DreamJournalDenial.SOURCE_INELIGIBLE)
        }
        if (knownRefs.any { it.key.messageId == key.messageId && it.key.revisionHash == key.revisionHash }) {
            return reject(DreamJournalDenial.DUPLICATE_REVISION)
        }
        if (state.nextSequence == Long.MAX_VALUE) return reject(DreamJournalDenial.OVERFLOW)
        val event = DreamSourceEvent(state.nextSequence, key, consent.generation, admission.origin)
        return DreamJournalResult.Changed(
            state.copy(revision = state.revision + 1, nextSequence = state.nextSequence + 1, events = state.events + event),
            DreamJournalEvent.ENQUEUED,
        )
    }

    fun prepare(
        state: DreamJournalState, expectedRevision: Long, consent: DreamJournalConsent,
        lookup: Map<Long, DreamSourceLookup>, limits: DreamJournalLimits,
    ): DreamJournalResult {
        stateProblem(state, expectedRevision)?.let { return reject(it) }
        consentProblem(consent)?.let { return reject(it) }
        if (state.activeBatch != null) return reject(DreamJournalDenial.ACTIVE_BATCH)
        val cap = limits.maxEstimatedInputTokens ?: return reject(DreamJournalDenial.INVALID_LIMITS)
        val framing = limits.framingTokens ?: return reject(DreamJournalDenial.INVALID_LIMITS)
        if (limits.maxEvents !in 1..MAX_BATCH_EVENTS || cap <= 0L || framing < 0L) return reject(DreamJournalDenial.INVALID_LIMITS)

        val pending = state.events.asSequence().filter { it.sequence > state.cursor }
        val head = pending.firstOrNull() ?: return reject(DreamJournalDenial.NO_WORK)
        when (inspect(head, lookup, consent)) {
            LiveState.MISSING_LOOKUP -> return reject(DreamJournalDenial.NEED_LIVE_SOURCE)
            LiveState.UNRESOLVED -> return reject(DreamJournalDenial.BRANCH_UNRESOLVED)
            LiveState.STALE -> return skip(state, head, DreamJournalEvent.SKIPPED_STALE)
            LiveState.INELIGIBLE -> return skip(state, head, DreamJournalEvent.SKIPPED_INELIGIBLE)
            LiveState.VALID -> Unit
        }
        if (framing > cap) return reject(DreamJournalDenial.BUDGET_TOO_SMALL)

        val selected = ArrayList<DreamSourceEvent>()
        var used = framing
        for (event in pending) {
            if (selected.size >= limits.maxEvents ||
                event.key.conversationId != head.key.conversationId || event.generation != head.generation
            ) break
            if (inspect(event, lookup, consent) != LiveState.VALID) break
            val found = lookup[event.sequence] as? DreamSourceLookup.Found ?: break
            val cost = found.estimatedInputTokens
            // Estimate for the actually encoded source is a caller-supplied
            // local fact; it cannot be missing or even smaller than the raw
            // text estimate. The actual final prompt fitting/reservation is
            // a separate mandatory dispatch gate.
            if (cost == null || cost <= 0L || cost < ContextBudget.estimateTokens(found.source.message.content).toLong()) {
                if (selected.isEmpty()) return reject(DreamJournalDenial.INVALID_ESTIMATE)
                break
            }
            if (cost > cap - used) {
                if (selected.isEmpty()) return reject(DreamJournalDenial.BUDGET_TOO_SMALL)
                break
            }
            selected += event
            used += cost
        }
        // The head is valid and a nonempty plan fit before returning a ticket.
        if (selected.isEmpty()) return reject(DreamJournalDenial.INVALID_STATE)
        val id = fingerprint(selected)
        if (id in state.terminalFingerprints) return reject(DreamJournalDenial.REPLAY)
        val batch = DreamJournalBatch(id, head.generation, head.key.conversationId, selected.toList(), used)
        return DreamJournalResult.Changed(
            state.copy(revision = state.revision + 1, activeBatch = batch), DreamJournalEvent.PREPARED,
        )
    }

    fun commit(
        state: DreamJournalState, expectedRevision: Long, fingerprint: String,
        consent: DreamJournalConsent, lookup: Map<Long, DreamSourceLookup>,
        proposal: DreamValidationResult, budget: DreamBudgetResult,
    ): DreamJournalResult {
        stateProblem(state, expectedRevision)?.let { return reject(it) }
        ticketProblem(state, fingerprint)?.let { return reject(it) }
        val batch = requireNotNull(state.activeBatch)
        consentProblem(consent)?.let { return reject(it) }
        if (batch.generation != consent.generation) return reject(DreamJournalDenial.STALE_GENERATION)
        // A missing journal event is authoritative deletion in the durable
        // snapshot, not permission to rely on stale Found source lookup.
        // Ghost references exist only to recover a noncommit disposition.
        if (batch.events.any { it !in state.events || inspect(it, lookup, consent) != LiveState.VALID }) {
            return reject(DreamJournalDenial.STALE_SOURCE)
        }
        // The logical fingerprint deliberately excludes token estimates so
        // an estimate change cannot authorize a second attempt. Independently
        // guard a damaged ticket's estimate against the true live raw minimum.
        // There are at most MAX_BATCH_EVENTS bounded source texts.
        var rawMinimum = 0L
        for (event in batch.events) {
            val live = (lookup[event.sequence] as? DreamSourceLookup.Found)?.source?.message
                ?: return reject(DreamJournalDenial.STALE_SOURCE)
            rawMinimum += ContextBudget.estimateTokens(live.content).toLong()
        }
        if (batch.estimatedInputTokens < rawMinimum) return reject(DreamJournalDenial.BUDGET_NOT_COMMITTED)

        // The budget result is a proposed local COMMIT_ALLOWED transition,
        // not proof of durable storage. The future DB must CAS its old ledger
        // and this cursor plus the validated memory changes together.
        val changed = budget as? DreamBudgetResult.Changed ?: return reject(DreamJournalDenial.BUDGET_NOT_COMMITTED)
        if (changed.event != DreamBudgetEvent.COMMIT_ALLOWED || !DreamBudgetReservation.isValidSnapshot(changed.ledger)) {
            return reject(DreamJournalDenial.BUDGET_NOT_COMMITTED)
        }
        val entry = changed.ledger.entries.singleOrNull { it.batchFingerprint == fingerprint }
            ?: return reject(DreamJournalDenial.BUDGET_NOT_COMMITTED)
        if (entry.phase != DreamAttemptPhase.COMMITTED || entry.generation != batch.generation ||
            entry.estimatedInputTokens < batch.estimatedInputTokens
        ) return reject(DreamJournalDenial.BUDGET_NOT_COMMITTED)

        val accepted = proposal as? DreamValidationResult.Accepted ?: return reject(DreamJournalDenial.PLAN_NOT_AUTHORIZED)
        if (accepted.batchId != fingerprint || !validPlan(accepted, batch, consent, lookup)) {
            return reject(DreamJournalDenial.PLAN_NOT_AUTHORIZED)
        }
        return finish(state, batch, DreamJournalEvent.COMMITTED)
    }

    /**
     * Noncommit terminal disposition. The budget ledger must be the
     * authoritative same-transaction snapshot; only a never-reserved batch or
     * an already cancelled-before-dispatch/uncertain attempt may be discarded.
     * No automatic replan or retry of this terminal fingerprint.
     */
    fun discard(
        state: DreamJournalState, expectedRevision: Long, fingerprint: String,
        budgetLedger: DreamBudgetLedger,
    ): DreamJournalResult {
        stateProblem(state, expectedRevision)?.let { return reject(it) }
        ticketProblem(state, fingerprint)?.let { return reject(it) }
        val batch = requireNotNull(state.activeBatch)
        if (!DreamBudgetReservation.isValidSnapshot(budgetLedger)) return reject(DreamJournalDenial.BUDGET_NOT_TERMINAL)
        val attempt = budgetLedger.entries.singleOrNull { it.batchFingerprint == fingerprint }
        if (attempt != null && (attempt.generation != batch.generation ||
                (attempt.phase != DreamAttemptPhase.UNCERTAIN && attempt.phase != DreamAttemptPhase.CANCELLED_BEFORE_DISPATCH))
        ) return reject(DreamJournalDenial.BUDGET_NOT_TERMINAL)
        return finish(state, batch, DreamJournalEvent.DISCARDED)
    }

    private fun validPlan(
        plan: DreamValidationResult.Accepted, batch: DreamJournalBatch,
        consent: DreamJournalConsent, lookup: Map<Long, DreamSourceLookup>,
    ): Boolean {
        if (plan.changes.size > DreamProposalValidator.MAX_CHANGES) return false
        val local = MemoryScopeRef(MemoryScope.CONVERSATION, batch.conversationId)
        val allowed = listOfNotNull(
            local, MemoryScopeRef(MemoryScope.GLOBAL),
            consent.assistantId?.let { MemoryScopeRef(MemoryScope.ASSISTANT, it) },
        ).toSet()
        for (change in plan.changes) {
            if (change.scope !in allowed || change.evidence.isEmpty() || change.evidence.size > DreamProposalValidator.MAX_EVIDENCE ||
                change.reason.isBlank() || change.reason.length > DreamProposalValidator.MAX_REASON_CHARS ||
                !DreamSourceRevision.wellFormedUtf16(change.content) || !DreamSourceRevision.wellFormedUtf16(change.reason) ||
                MemoryPolicy.containsCredential(change.reason) ||
                MemoryPolicy.validateDraft(change.scope.scope, change.scope.scopeId, change.content,
                    change.importance, change.confidence) != null
            ) return false

            if (change.operation == DreamOperation.UPDATE) {
                if (change.scope != local || change.disposition != DreamDisposition.PENDING_REVIEW ||
                    change.targetMemoryId.isNullOrBlank() || (change.expectedVersion ?: 0) <= 0
                ) return false
            } else {
                if (change.targetMemoryId != null || change.expectedVersion != null) return false
                if (change.scope == local) {
                    if (change.disposition == DreamDisposition.PENDING_PROMOTION) return false
                } else if (change.disposition != DreamDisposition.PENDING_PROMOTION && change.disposition != DreamDisposition.NO_CHANGE) {
                    return false
                }
            }

            for (evidence in change.evidence) {
                val event = batch.events.firstOrNull {
                    it.key.messageId == evidence.source.messageId && it.key.conversationId == evidence.source.conversationId &&
                        it.key.revisionHash == evidence.revisionHash
                } ?: return false
                val live = (lookup[event.sequence] as? DreamSourceLookup.Found)?.source?.message ?: return false
                if (evidence.startOffset < 0 || evidence.endOffset > live.content.length ||
                    evidence.startOffset >= evidence.endOffset ||
                    !codePointBoundary(live.content, evidence.startOffset) || !codePointBoundary(live.content, evidence.endOffset)
                ) return false
                if (change.disposition == DreamDisposition.AUTO_CREATE) {
                    // Typed validator's direct proof is still required; also
                    // reject obvious scope/content/evidence misbinding here.
                    if (change.operation != DreamOperation.CREATE || change.scope != local ||
                        batch.events.size != 1 || plan.changes.size != 1 || change.evidence.size != 1 ||
                        change.evidenceKind != DreamEvidenceKind.DIRECT || change.sensitivity != MemorySensitivity.NORMAL ||
                        (change.category != MemoryCategory.FACT && change.category != MemoryCategory.PREFERENCE) ||
                        evidence.startOffset != 0 || evidence.endOffset != live.content.length ||
                        change.content != MemoryPolicy.normalizeContent(live.content)
                    ) return false
                }
            }
        }
        return true
    }

    private fun codePointBoundary(value: String, offset: Int): Boolean =
        offset in 0..value.length && (offset == 0 || offset == value.length ||
            !Character.isHighSurrogate(value[offset - 1]) || !Character.isLowSurrogate(value[offset]))

    private enum class LiveState { VALID, MISSING_LOOKUP, STALE, INELIGIBLE, UNRESOLVED }

    private fun inspect(event: DreamSourceEvent, lookup: Map<Long, DreamSourceLookup>, consent: DreamJournalConsent): LiveState {
        if (event.generation != consent.generation) return LiveState.STALE
        // History is a separate current consent, even if a caller has failed
        // to bump generation on a change. It must never authorize new sends
        // or late commits after withdrawal.
        if (event.origin == DreamAdmissionOrigin.HISTORICAL_BACKFILL && !consent.historicalBackfillAllowed) {
            return LiveState.INELIGIBLE
        }
        val row = when (val observed = lookup[event.sequence]) {
            null -> return LiveState.MISSING_LOOKUP
            DreamSourceLookup.Missing -> return LiveState.STALE
            is DreamSourceLookup.Found -> observed.source
        }
        if (sourceProblem(row) != null) return LiveState.INELIGIBLE
        val message = row.message
        if (message.id != event.key.messageId || message.conversationId != event.key.conversationId ||
            DreamSourceRevision.hash(message) != event.key.revisionHash
        ) return LiveState.STALE
        if (row.branch == DreamBranchState.UNRESOLVED) return LiveState.UNRESOLVED
        return LiveState.VALID
    }

    /** Reused by the real SQLite admission boundary, without allocating an imaginary sequence. */
    internal fun admissionProblem(
        consent: DreamJournalConsent,
        admission: DreamJournalAdmission,
    ): DreamJournalDenial? {
        consentProblem(consent)?.let { return it }
        if (admission.observedGeneration != consent.generation) return DreamJournalDenial.STALE_GENERATION
        when (admission.origin) {
            DreamAdmissionOrigin.RESTORE, DreamAdmissionOrigin.TEMPORARY -> return DreamJournalDenial.ORIGIN_DENIED
            DreamAdmissionOrigin.HISTORICAL_BACKFILL -> {
                if (!consent.historicalBackfillAllowed) return DreamJournalDenial.HISTORY_NOT_AUTHORIZED
                if (admission.source.branch != DreamBranchState.ACTIVE) return DreamJournalDenial.SOURCE_INELIGIBLE
            }
            DreamAdmissionOrigin.DURABLE_COMMIT -> Unit
        }
        // The actual durable writer may observe an unresolved leaf; preparation
        // must recheck ACTIVE. Historical backfill never uses that exception.
        return sourceProblem(admission.source)
    }

    private fun sourceProblem(source: DreamJournalSource): DreamJournalDenial? {
        val message = source.message
        if (!source.persisted || !source.allowed || source.branch == DreamBranchState.INACTIVE ||
            !canonicalId(message.id) || !canonicalId(message.conversationId) ||
            message.role != Role.USER || message.status != MessageStatus.COMPLETED ||
            message.content.isBlank() || message.content.length > DreamProposalValidator.MAX_SOURCE_CHARS ||
            message.attachmentIds.isNotEmpty() || !DreamSourceRevision.canHash(message)
        ) return DreamJournalDenial.SOURCE_INELIGIBLE
        if (MemoryPolicy.containsCredential(MemoryPolicy.normalizeContent(message.content))) return DreamJournalDenial.CREDENTIAL
        return null
    }

    private fun consentProblem(consent: DreamJournalConsent): DreamJournalDenial? = when {
        !consent.enabled -> DreamJournalDenial.OFF
        consent.generation < 0L -> DreamJournalDenial.STALE_GENERATION
        consent.assistantId?.let { !canonicalId(it) } == true -> DreamJournalDenial.SOURCE_INELIGIBLE
        else -> null
    }

    private fun stateProblem(state: DreamJournalState, expectedRevision: Long): DreamJournalDenial? {
        if (state.revision != expectedRevision) return DreamJournalDenial.REVISION_CONFLICT
        return if (validState(state)) null else DreamJournalDenial.INVALID_STATE
    }

    private fun validState(state: DreamJournalState): Boolean {
        if (state.revision < 0L || state.revision == Long.MAX_VALUE || state.revision < state.events.size.toLong() ||
            state.nextSequence <= 0L || state.cursor < 0L || state.cursor >= state.nextSequence ||
            state.terminalFingerprints.any { !digestPattern.matches(it) }
        ) return false
        val keys = HashSet<Pair<String, String>>()
        val owners = HashMap<String, String>()
        var prior = 0L
        for (event in state.events) {
            val key = event.key
            if (event.sequence <= prior || event.sequence >= state.nextSequence || event.generation < 0L ||
                (event.origin != DreamAdmissionOrigin.DURABLE_COMMIT && event.origin != DreamAdmissionOrigin.HISTORICAL_BACKFILL) ||
                !canonicalId(key.messageId) || !canonicalId(key.conversationId) || !digestPattern.matches(key.revisionHash) ||
                !keys.add(key.messageId to key.revisionHash)
            ) return false
            val owner = owners.putIfAbsent(key.messageId, key.conversationId)
            if (owner != null && owner != key.conversationId) return false
            prior = event.sequence
        }
        val batch = state.activeBatch ?: return true
        if (batch.events.isEmpty() || batch.events.size > MAX_BATCH_EVENTS || batch.generation < 0L ||
            !canonicalId(batch.conversationId) || batch.estimatedInputTokens <= 0L ||
            batch.fingerprint in state.terminalFingerprints
        ) return false

        // The v5 source FK may delete event rows while the immutable ticket
        // remains. Validate each original reference, including missing rows,
        // so a local terminal discard can recover without recreating them.
        var previous = state.cursor
        val ticketKeys = HashSet<Pair<String, String>>()
        for (event in batch.events) {
            val key = event.key
            if (event.sequence <= previous || event.sequence >= state.nextSequence ||
                event.generation != batch.generation || key.conversationId != batch.conversationId ||
                (event.origin != DreamAdmissionOrigin.DURABLE_COMMIT && event.origin != DreamAdmissionOrigin.HISTORICAL_BACKFILL) ||
                !canonicalId(key.messageId) || !digestPattern.matches(key.revisionHash) ||
                !ticketKeys.add(key.messageId to key.revisionHash) ||
                owners[key.messageId]?.let { it != key.conversationId } == true ||
                state.events.any { it.sequence != event.sequence && it.key.messageId == key.messageId &&
                    it.key.revisionHash == key.revisionHash }
            ) return false
            previous = event.sequence
        }

        // Local DB snapshots must contain every surviving pending row through
        // the original ticket's last sequence. Accept only exact surviving
        // members in that range; never skip an unplanned intervening event.
        // The original metadata/fingerprint, not a recomputed shorter ticket,
        // remains the durable attempt identity after a source deletion.
        val last = batch.events.last().sequence
        val actualPrefix = state.events.asSequence()
            .filter { it.sequence > state.cursor && it.sequence <= last }.toList()
        val survivingTicket = batch.events.filter { original ->
            actualPrefix.any { it.sequence == original.sequence }
        }
        if (actualPrefix != survivingTicket || fingerprint(batch.events) != batch.fingerprint) return false
        return true
    }

    private fun fingerprint(events: List<DreamSourceEvent>): String {
        val fields = ArrayList<String>()
        fields += "dream-journal-batch-v1"
        fields += events.size.toString()
        for (event in events) {
            fields += event.sequence.toString()
            fields += event.generation.toString()
            fields += event.origin.name
            fields += event.key.conversationId
            fields += event.key.messageId
            fields += event.key.revisionHash
        }
        return DreamSourceRevision.framedHash(fields)
    }

    private fun canonicalId(value: String): Boolean =
        value.isNotBlank() && value.length <= MemoryPolicy.MAX_SCOPE_ID_CHARS &&
            value == value.trim() && DreamSourceRevision.wellFormedUtf16(value)

    private fun ticketProblem(state: DreamJournalState, fingerprint: String): DreamJournalDenial? = when {
        fingerprint in state.terminalFingerprints -> DreamJournalDenial.REPLAY
        state.activeBatch == null -> DreamJournalDenial.NO_ACTIVE_BATCH
        state.activeBatch.fingerprint != fingerprint -> DreamJournalDenial.FINGERPRINT_MISMATCH
        else -> null
    }

    private fun skip(state: DreamJournalState, head: DreamSourceEvent, event: DreamJournalEvent) =
        DreamJournalResult.Changed(state.copy(revision = state.revision + 1, cursor = head.sequence), event)

    private fun finish(state: DreamJournalState, batch: DreamJournalBatch, event: DreamJournalEvent) =
        DreamJournalResult.Changed(
            state.copy(revision = state.revision + 1, cursor = batch.events.last().sequence,
                activeBatch = null, terminalFingerprints = state.terminalFingerprints + batch.fingerprint),
            event,
        )

    private fun reject(reason: DreamJournalDenial) = DreamJournalResult.Rejected(reason)
}
