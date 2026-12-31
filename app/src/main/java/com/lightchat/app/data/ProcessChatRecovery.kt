package com.lightchat.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Exact ordinary terminal write needing readback/recovery, never a request
 * payload; its epoch cannot be reused across a restore of the same ids. */
internal data class UnsettledOrdinaryRow(
    val epoch: Long, val conversationId: String, val messageId: String, val parentId: String,
)

/**
 * One process owner. The global startup repair can run only until its first
 * confirmed success, before any chat screen is ready for a new generation.
 * Warm Activity/ViewModel recreation must not interrupt a real live stream.
 *
 * A cancelled older VM can still be completing noncancellable local writes.
 * Wait only for those jobs, not for another normally running screen or the
 * network. A bounded failed wait/readback blocks a new send rather than
 * inventing a terminal state. Caller keeps the ordinary restore-work lease
 * for the whole prepare/repair. No synchronized block spans a wait or I/O.
 */
internal class ProcessChatRecovery(
    private val currentEpoch: () -> Long,
    private val startupRepair: suspend () -> Unit,
    private val recoverOwned: suspend (UnsettledOrdinaryRow) -> Boolean,
    private val settlingTimeoutMs: Long = 3000L,
) {
    private val lock = Any()
    private val repairMutex = Mutex()
    private val owners = LinkedHashSet<Job>()
    private val unsettled = LinkedHashMap<UnsettledOrdinaryRow, Job>()

    @Volatile var startupReady: Boolean = false
        private set

    fun registerOwner(owner: Job) {
        synchronized(lock) { owners.add(owner) }
        owner.invokeOnCompletion { synchronized(lock) { owners.remove(owner) } }
    }

    /** Called only after actual persisted ordinary terminal save failed or was
     * unconfirmed. Do not repair that id until its actual writer has exited. */
    fun noteUnsettled(owner: Job, row: UnsettledOrdinaryRow) {
        synchronized(lock) { unsettled[row] = owner }
    }

    private fun settlingOwners(owner: Job): List<Job> = synchronized(lock) {
        owners.filter { it !== owner && it.isCancelled && !it.isCompleted }
    }

    fun maySubmit(owner: Job): Boolean {
        if (!startupReady || !owner.isActive || settlingOwners(owner).isNotEmpty()) return false
        val epoch = currentEpoch()
        return synchronized(lock) { unsettled.none { (row, job) -> row.epoch == epoch && job.isCompleted } }
    }

    suspend fun prepare(owner: Job): Boolean {
        if (!owner.isActive) return false
        val old = settlingOwners(owner)
        if (old.isNotEmpty() &&
            withTimeoutOrNull(settlingTimeoutMs) { old.joinAll(); true } != true
        ) return false

        return repairMutex.withLock {
            try {
                if (!startupReady) {
                    startupRepair()
                    startupReady = true
                }
                val epoch = currentEpoch()
                val repairs = synchronized(lock) {
                    // The restore writer itself normalizes imported active states;
                    // an old terminal failure must never touch newly restored ids.
                    unsettled.keys.removeAll { it.epoch != epoch }
                    unsettled.entries.filter { it.value.isCompleted }.map { it.key to it.value }
                }
                for ((row, job) in repairs) {
                    if (!recoverOwned(row)) return@withLock false
                    synchronized(lock) { if (unsettled[row] === job) unsettled.remove(row) }
                }
                // An Activity may have been disposed while a prior repair was
                // running. Revisit after the actual cleanup rather than racing it.
                maySubmit(owner)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
        }
    }
}
