package com.lightchat.app.data.backup

/**
 * Admission for all ChatViewModels and the database restore writer in one AppContainer.
 * Construction of work and its terminal cleanup share one opaque lease. Locks protect
 * only in-memory identity changes; callers must never hold this monitor during I/O.
 */
class RestoreAdmissionGate {
    class Run internal constructor()
    class Restore internal constructor()

    private val runs = mutableSetOf<Run>()
    private var restoring: Restore? = null
    private var epoch = 0L

    @Synchronized fun currentEpoch(): Long = epoch

    @Synchronized fun beginRun(ownerEpoch: Long): Run? {
        if (ownerEpoch != epoch || restoring != null) return null
        return Run().also(runs::add)
    }

    @Synchronized fun endRun(run: Run) { runs.remove(run) }

    @Synchronized fun beginRestore(): Restore? {
        if (restoring != null || runs.isNotEmpty()) return null
        return Restore().also { restoring = it }
    }

    /** A committed restore (or uncertain transaction ending) invalidates all prior VMs. */
    @Synchronized fun endRestore(lease: Restore, mutated: Boolean) {
        if (restoring !== lease) return
        if (mutated) epoch++
        restoring = null
    }

    companion object {
        /** A backup contains snapshots, never runnable jobs. Old partial output stays intact. */
        fun importedStatus(raw: String): String = when (raw) {
            "PENDING", "STREAMING" -> "INTERRUPTED"
            else -> raw
        }
    }
}
