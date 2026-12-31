package com.lightchat.app.data.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Scopes one screen to a database generation shared by every chat screen and the restore writer. */
class RestoreChatWork(
    private val gate: RestoreAdmissionGate,
    private val scope: CoroutineScope,
    private val onBlocked: () -> Unit,
) {
    internal val ownerEpoch = gate.currentEpoch()

    /** Register before even preparing/reserving a request; release only when all of that job's
     * cleanup finishes. Cancellation, a nullable factory, and an already-completed job are safe.
     * The monitor is never held while invoking the caller or performing I/O. */
    fun start(factory: () -> Job?): Job? {
        val lease = gate.beginRun(ownerEpoch) ?: run { onBlocked(); return null }
        val job = try { factory() } catch (t: Throwable) { gate.endRun(lease); throw t }
        if (job == null) gate.endRun(lease)
        else job.invokeOnCompletion { gate.endRun(lease) }
        return job
    }

    /** Detached writers (including checkpoint/readback) need their own lifetime. */
    fun launch(block: suspend CoroutineScope.() -> Unit): Job? = start { scope.launch(block = block) }
}
