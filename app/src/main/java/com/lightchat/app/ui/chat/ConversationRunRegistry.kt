package com.lightchat.app.ui.chat

/** Public projection of a run slot; no request text, credential or mutable job. */
enum class ConversationRunPhase { RUNNING, CANCELLING, QUEUED }

enum class RunAdmissionRejection { TEMPORARY_TARGET, ALREADY_BUSY, QUEUE_FULL, DISPATCH_PAUSED }
enum class RunCancelResult { CANCEL_RUNNING, CANCELLED_QUEUED, ALREADY_CANCELLING, NOT_FOUND }

data class ConversationRunState(
    val identity: RunIdentity,
    val phase: ConversationRunPhase,
    val queuePosition: Int? = null,
)

internal data class ConversationRunWork<out W>(val identity: RunIdentity, val payload: W)

internal sealed interface RunAdmission<out W> {
    data class Started<W>(val work: ConversationRunWork<W>) : RunAdmission<W>
    data class Queued(val identity: RunIdentity, val position: Int) : RunAdmission<Nothing>
    data class Rejected(val reason: RunAdmissionRejection) : RunAdmission<Nothing>
}

internal data class RunCompletion<out W>(
    val released: Boolean,
    val started: List<ConversationRunWork<W>> = emptyList(),
)

/**
 * Main-dispatcher-only ordinary generation admission. A caller must create a
 * unique run id for each submitted operation and dispatch only the returned
 * Started tickets (including those promoted by complete/reconfiguration).
 * A first-draft reservation consumes the very same capacity before a real
 * conversation exists. It has no RunIdentity until an exact durable receipt
 * binds it; promotion of an unbound slot returns no network work.
 * No request, DB access or temporary target can enter this registry.
 */
internal class ConversationRunRegistry<W>(
    initialLimit: Int = DEFAULT_LIMIT,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) {
    private class Slot<W>(
        val payload: W,
        var work: ConversationRunWork<W>? = null,
        var birth: FirstDraftReservation? = null,
        var cancelling: Boolean = false,
    )

    // Small, bounded lists (at most 8 active and 64 queued). A slot keeps its
    // position when a provisional birth binds to an actual persisted identity.
    // There is no synthetic ChatTarget.Persisted used as a queue key.
    private val active = ArrayList<Slot<W>>()
    private val pending = ArrayList<Slot<W>>()
    private var dispatchEnabled = true

    init {
        require(initialLimit in MIN_LIMIT..MAX_LIMIT)
        require(queueCapacity in 0..MAX_QUEUE_CAPACITY)
    }

    var limit: Int = initialLimit
        private set
    val activeCount: Int get() = active.size
    val queuedCount: Int get() = pending.size

    private fun hasTarget(target: ChatTarget.Persisted): Boolean =
        active.any { it.work?.identity?.target == target } ||
            pending.any { it.work?.identity?.target == target }

    fun submit(identity: RunIdentity, payload: W): RunAdmission<W> {
        val target = identity.target as? ChatTarget.Persisted
            ?: return RunAdmission.Rejected(RunAdmissionRejection.TEMPORARY_TARGET)
        if (hasTarget(target)) return RunAdmission.Rejected(RunAdmissionRejection.ALREADY_BUSY)
        if (!dispatchEnabled) return RunAdmission.Rejected(RunAdmissionRejection.DISPATCH_PAUSED)
        val work = ConversationRunWork(identity, payload)
        if (active.size < limit && pending.isEmpty()) {
            active.add(Slot(payload, work = work))
            return RunAdmission.Started(work)
        }
        if (pending.size >= queueCapacity) return RunAdmission.Rejected(RunAdmissionRejection.QUEUE_FULL)
        pending.add(Slot(payload, work = work))
        return RunAdmission.Queued(identity, pending.size)
    }

    /** Reserve capacity for the one in-progress unsaved composer birth. */
    fun reserveFirstDraft(attempt: FirstDraftAttempt, payload: W): FirstDraftReservationDecision {
        if (!dispatchEnabled) return FirstDraftReservationDecision.Rejected(RunAdmissionRejection.DISPATCH_PAUSED)
        if (active.any { it.birth != null } || pending.any { it.birth != null }) {
            return FirstDraftReservationDecision.Rejected(RunAdmissionRejection.ALREADY_BUSY)
        }
        val canStart = active.size < limit && pending.isEmpty()
        if (!canStart && pending.size >= queueCapacity) {
            return FirstDraftReservationDecision.Rejected(RunAdmissionRejection.QUEUE_FULL)
        }
        val reservation = FirstDraftReservation(attempt)
        val slot = Slot(payload, birth = reservation)
        val state = if (canStart) {
            active.add(slot)
            FirstDraftReservationState(ConversationRunPhase.RUNNING)
        } else {
            pending.add(slot)
            FirstDraftReservationState(ConversationRunPhase.QUEUED, pending.size)
        }
        return FirstDraftReservationDecision.Reserved(reservation, state)
    }

    private fun activeBirth(reservation: FirstDraftReservation): Slot<W>? =
        active.firstOrNull { it.birth === reservation }

    private fun waitingBirth(reservation: FirstDraftReservation): Slot<W>? =
        pending.firstOrNull { it.birth === reservation }

    fun stateForFirstDraft(reservation: FirstDraftReservation): FirstDraftReservationState? {
        activeBirth(reservation)?.let { slot ->
            return FirstDraftReservationState(
                if (slot.cancelling) ConversationRunPhase.CANCELLING else ConversationRunPhase.RUNNING,
            )
        }
        val slot = waitingBirth(reservation) ?: return null
        return FirstDraftReservationState(ConversationRunPhase.QUEUED, pending.indexOf(slot) + 1)
    }

    /**
     * The caller may bind only after the actual transaction is committed.
     * Reference ownership and every expected durable ID must match. Binding
     * changes the same slot in place, so it can neither jump FIFO nor dispatch
     * twice. A cancelled or already bound reservation has no authority.
     */
    fun bindFirstDraft(
        reservation: FirstDraftReservation,
        receipt: FirstDraftCommitReceipt,
    ): RunAdmission<W>? {
        if (!reservation.attempt.matches(receipt)) return null
        val target = receipt.identity.target as? ChatTarget.Persisted ?: return null
        val running = activeBirth(reservation)
        val slot = running ?: waitingBirth(reservation) ?: return null
        if (slot.cancelling || hasTarget(target)) return null
        val work = ConversationRunWork(receipt.identity, slot.payload)
        slot.work = work
        slot.birth = null
        return if (running != null) RunAdmission.Started(work)
        else RunAdmission.Queued(receipt.identity, pending.indexOf(slot) + 1)
    }

    fun cancelFirstDraft(reservation: FirstDraftReservation): RunCancelResult {
        val running = activeBirth(reservation)
        if (running != null) {
            if (running.cancelling) return RunCancelResult.ALREADY_CANCELLING
            running.cancelling = true
            return RunCancelResult.CANCEL_RUNNING
        }
        val waiting = waitingBirth(reservation) ?: return RunCancelResult.NOT_FOUND
        pending.remove(waiting)
        return RunCancelResult.CANCELLED_QUEUED
    }

    /** A failed or cancelled unbound attempt can release only its own slot. */
    fun settleFirstDraft(reservation: FirstDraftReservation): RunCompletion<W> {
        val running = activeBirth(reservation)
        if (running != null) {
            active.remove(running)
            return RunCompletion(true, promote())
        }
        val waiting = waitingBirth(reservation) ?: return RunCompletion(false)
        pending.remove(waiting)
        return RunCompletion(true, promote())
    }

    private fun Slot<W>.summary(): ConversationRunState? =
        work?.let {
            ConversationRunState(it.identity,
                if (cancelling) ConversationRunPhase.CANCELLING else ConversationRunPhase.RUNNING)
        }

    fun stateFor(target: ChatTarget): ConversationRunState? {
        val ordinary = target as? ChatTarget.Persisted ?: return null
        active.firstOrNull { it.work?.identity?.target == ordinary }?.let { return it.summary() }
        val position = pending.indexOfFirst { it.work?.identity?.target == ordinary }
        if (position < 0) return null
        val work = pending[position].work ?: return null
        return ConversationRunState(work.identity, ConversationRunPhase.QUEUED, position + 1)
    }

    // Provisional reservations contribute to the counts/positions, but not to
    // a history-looking list of persisted targets.
    fun states(): List<ConversationRunState> = buildList {
        active.forEach { slot -> slot.summary()?.let { add(it) } }
        pending.forEachIndexed { index, slot ->
            slot.work?.let { add(ConversationRunState(it.identity, ConversationRunPhase.QUEUED, index + 1)) }
        }
    }

    private fun matching(identity: RunIdentity): Slot<W>? =
        if (identity.target is ChatTarget.Persisted) active.firstOrNull { it.work?.identity == identity }
        else null

    /** A cancelling job still owns its slot until its own terminal cleanup. */
    fun ownsActive(identity: RunIdentity): Boolean = matching(identity) != null
    fun acceptsEvents(identity: RunIdentity): Boolean = matching(identity)?.cancelling == false

    fun cancel(identity: RunIdentity): RunCancelResult {
        if (identity.target !is ChatTarget.Persisted) return RunCancelResult.NOT_FOUND
        val running = matching(identity)
        if (running != null) {
            if (running.cancelling) return RunCancelResult.ALREADY_CANCELLING
            running.cancelling = true
            return RunCancelResult.CANCEL_RUNNING
        }
        val waiting = pending.firstOrNull { it.work?.identity == identity } ?: return RunCancelResult.NOT_FOUND
        pending.remove(waiting)
        return RunCancelResult.CANCELLED_QUEUED
    }

    fun complete(identity: RunIdentity): RunCompletion<W> {
        val running = matching(identity) ?: return RunCompletion(false)
        active.remove(running)
        return RunCompletion(true, promote())
    }

    /** Lowering the limit never cancels an already admitted job. */
    fun setLimit(value: Int): List<ConversationRunWork<W>> {
        require(value in MIN_LIMIT..MAX_LIMIT)
        limit = value
        return promote()
    }

    /** Pause new admissions and promotions; leave currently admitted ordinary runs alone. */
    fun setDispatchEnabled(enabled: Boolean): List<ConversationRunWork<W>> {
        dispatchEnabled = enabled
        return promote()
    }

    private fun promote(): List<ConversationRunWork<W>> {
        if (!dispatchEnabled || active.size >= limit || pending.isEmpty()) return emptyList()
        val started = ArrayList<ConversationRunWork<W>>()
        while (active.size < limit && pending.isNotEmpty()) {
            val slot = pending.removeAt(0)
            active.add(slot)
            // A birth may reserve this slot while still committing its real
            // SQLite turn. It cannot produce work until its receipt binds.
            slot.work?.let { started.add(it) }
        }
        return started
    }

    companion object {
        const val DEFAULT_LIMIT = 3
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 8
        const val DEFAULT_QUEUE_CAPACITY = 16
        const val MAX_QUEUE_CAPACITY = 64
    }
}
