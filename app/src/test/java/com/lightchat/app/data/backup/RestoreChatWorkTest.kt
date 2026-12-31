package com.lightchat.app.data.backup

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class RestoreChatWorkTest {
    @Test fun restoreRefusesQueuedJobAndItsNoncancellableCleanup() = runBlocking {
        val gate = RestoreAdmissionGate()
        val tasks = RestoreChatWork(gate, this) {}
        val cleaning = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val job = requireNotNull(tasks.start {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { cleaning.complete(Unit); releaseCleanup.await() }
                }
            }
        })
        val first = gate.beginRestore()
        job.cancel()
        cleaning.await()
        val second = gate.beginRestore()
        releaseCleanup.complete(Unit); job.join()
        assertNull(first); assertNull(second)
        assertNotNull(gate.beginRestore())
    }

    @Test fun writerPreventsFactoryAndRacingReadbackStartingAcrossTwoScreens() = runBlocking {
        val gate = RestoreAdmissionGate()
        var denials = 0; var actions = 0
        val a = RestoreChatWork(gate, this) { denials++ }
        val b = RestoreChatWork(gate, this) { denials++ }
        val lease = requireNotNull(gate.beginRestore())
        assertNull(a.start { actions++; launch {} })
        assertNull(b.launch { actions++ })
        assertEquals(2, denials); assertEquals(0,actions)
        gate.endRestore(lease, mutated = false)
        requireNotNull(a.launch { actions++ }).join()
        assertEquals(1, actions)
    }

    @Test fun explicitReopenIsNeededAfterCommittedRestoreAndLateOldCallbackCannotWrite() = runBlocking {
        val gate = RestoreAdmissionGate()
        val old = RestoreChatWork(gate, this) {}
        val lease = requireNotNull(gate.beginRestore())
        gate.endRestore(lease, mutated = true)
        var writes = 0
        assertNull(old.launch { writes++ })
        val fresh = RestoreChatWork(gate, this) {}
        requireNotNull(fresh.launch { writes++ }).join()
        assertEquals(1,writes)
    }

    @Test fun unstartedLazyJobCancellationReleasesExactlyOnce() = runBlocking {
        val gate = RestoreAdmissionGate()
        val tasks = RestoreChatWork(gate, this) {}
        val job = requireNotNull(tasks.start { launch(start = CoroutineStart.LAZY) { fail("cancelled before start") } })
        val before = gate.beginRestore()
        job.cancel(); job.join()
        assertNull(before)
        assertNotNull(gate.beginRestore())
    }

    @Test fun refusedOrThrowingSetupLeavesNoLease() = runBlocking {
        val gate = RestoreAdmissionGate(); val tasks = RestoreChatWork(gate, this) {}
        assertNull(tasks.start { null })
        assertTrue(runCatching { tasks.start { error("synthetic setup") } }.isFailure)
        assertNotNull(gate.beginRestore())
    }

    @Test fun detachedWriterIsCountedUntilItsOwnCompletion() = runBlocking {
        val gate = RestoreAdmissionGate(); val tasks = RestoreChatWork(gate, this) {}
        val entered = CompletableDeferred<Unit>(); val unblock = CompletableDeferred<Unit>()
        lateinit var child: kotlinx.coroutines.Job
        val parent = requireNotNull(tasks.start {
            launch(start = CoroutineStart.UNDISPATCHED) {
                child = requireNotNull(tasks.launch { entered.complete(Unit); unblock.await() })
            }
        })
        parent.join(); entered.await()
        val restore = gate.beginRestore()
        unblock.complete(Unit); child.join()
        assertNull(restore)
        assertNotNull(gate.beginRestore())
    }
}
