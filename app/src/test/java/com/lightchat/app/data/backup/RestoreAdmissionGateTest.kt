package com.lightchat.app.data.backup

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RestoreAdmissionGateTest {
    @Test fun idleRestoreIsExclusiveAcrossScreens() {
        val g = RestoreAdmissionGate()
        val a = requireNotNull(g.beginRestore())
        assertNull(g.beginRestore())
        assertNull(g.beginRun(g.currentEpoch()))
        g.endRestore(a, mutated = false)
        assertNotNull(g.beginRun(g.currentEpoch()))
    }

    @Test fun multipleChatOwnersStillRunInParallel() {
        val g = RestoreAdmissionGate()
        val e = g.currentEpoch()
        val a = requireNotNull(g.beginRun(e))
        val b = requireNotNull(g.beginRun(e))
        assertNotSame(a,b)
        assertNull(g.beginRestore())
        g.endRun(a)
        assertNull(g.beginRestore())
        g.endRun(b)
        assertNotNull(g.beginRestore())
    }

    @Test fun repeatedRunReleaseCannotReleaseAnotherLease() {
        val g = RestoreAdmissionGate()
        val e = g.currentEpoch()
        val a = requireNotNull(g.beginRun(e))
        val b = requireNotNull(g.beginRun(e))
        g.endRun(a); g.endRun(a)
        assertNull(g.beginRestore())
        g.endRun(b)
        assertNotNull(g.beginRestore())
    }

    @Test fun wrongGateCannotReleaseReadOrRestoreLease() {
        val g = RestoreAdmissionGate(); val other = RestoreAdmissionGate()
        val a = requireNotNull(g.beginRun(g.currentEpoch()))
        val foreign = requireNotNull(other.beginRun(other.currentEpoch()))
        g.endRun(foreign)
        assertNull(g.beginRestore())
        g.endRun(a)
        val restore = requireNotNull(g.beginRestore())
        other.endRun(foreign)
        val otherRestore = requireNotNull(other.beginRestore())
        g.endRestore(otherRestore, mutated = true)
        assertNull(g.beginRun(g.currentEpoch()))
        g.endRestore(restore, mutated = false)
        assertNotNull(g.beginRun(g.currentEpoch()))
    }

    @Test fun epochChangesOnlyAfterAdmittedMutatingRestore() {
        val g = RestoreAdmissionGate(); val old = g.currentEpoch()
        val restore = requireNotNull(g.beginRestore())
        g.endRestore(restore, mutated = true)
        assertNotEquals(old, g.currentEpoch())
        assertNull(g.beginRun(old))
        assertNotNull(g.beginRun(g.currentEpoch()))
    }

    @Test fun oldRestoreReplayCannotInvalidateFreshOwners() {
        val g = RestoreAdmissionGate(); val old = g.currentEpoch()
        val a = requireNotNull(g.beginRestore())
        g.endRestore(a, mutated = true)
        val fresh = g.currentEpoch()
        assertNotEquals(old, fresh)
        val b = requireNotNull(g.beginRestore())
        g.endRestore(a, mutated = true)
        assertEquals(fresh, g.currentEpoch())
        assertNull(g.beginRun(fresh))
        g.endRestore(b, mutated = false)
        assertNotNull(g.beginRun(fresh))
    }

    @Test fun deniedOrRolledBackRestoreDoesNotInvalidateOwner() {
        val g = RestoreAdmissionGate(); val e = g.currentEpoch()
        val a = requireNotNull(g.beginRestore())
        g.endRestore(a, mutated = false)
        assertEquals(e, g.currentEpoch())
        assertNotNull(g.beginRun(e))
    }

    @Test fun pendingAndCleanupRemainProtectedUntilTheirExactLeaseEnds() {
        val g = RestoreAdmissionGate(); val e = g.currentEpoch()
        val staged = requireNotNull(g.beginRun(e))
        assertNull(g.beginRestore())
        // One logical generation keeps this same lifetime lease across all phases.
        val active = staged; val cleaning = active
        assertNull(g.beginRestore())
        g.endRun(cleaning)
        assertNotNull(g.beginRestore())
    }

    @Test fun crossThreadRestoreSeesHeldRunAndDoesNotCancelIt() {
        val g = RestoreAdmissionGate()
        val run = requireNotNull(g.beginRun(g.currentEpoch()))
        val enter = CountDownLatch(1); val done = CountDownLatch(1)
        var denied = false
        val t = Thread {
            if (enter.await(3, TimeUnit.SECONDS)) denied = g.beginRestore() == null
            done.countDown()
        }
        t.start(); enter.countDown()
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertTrue(denied)
        assertNull(g.beginRestore())
        g.endRun(run)
        assertNotNull(g.beginRestore())
    }

    @Test fun caseSensitiveRawStatusMustMatchKnownExactStatus() {
        assertEquals("INTERRUPTED", RestoreAdmissionGate.importedStatus("PENDING"))
        assertEquals("INTERRUPTED", RestoreAdmissionGate.importedStatus("STREAMING"))
        listOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED").forEach {
            assertEquals(it, RestoreAdmissionGate.importedStatus(it))
        }
    }
}
