package com.lightchat.app.data

import com.lightchat.app.data.backup.RestoreAdmissionGate
import com.lightchat.app.data.backup.RestoreChatWork
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ProcessChatRecoveryTest {
    @Test fun warmScreenCannotInterruptActuallyLiveOldScreen() = runBlocking {
        var repairCalls=0
        var liveStatus="STREAMING"
        val repair=ProcessChatRecovery({0L},{repairCalls++; liveStatus="INTERRUPTED"},{true})
        val first=Job(); val second=Job()
        repair.registerOwner(first); repair.registerOwner(second)
        assertTrue(repair.prepare(first))
        liveStatus="STREAMING" // actual same-process HTTP opened after startup repair
        assertTrue(repair.prepare(second))
        assertEquals("STREAMING",liveStatus); assertEquals(1,repairCalls)
        first.cancel(); second.cancel()
    }

    @Test fun concurrentRefreshWaitsForActualStartupRepair() = runBlocking {
        val entered=CompletableDeferred<Unit>(); val unblock=CompletableDeferred<Unit>()
        var calls=0
        val repair=ProcessChatRecovery({0L},{ calls++; entered.complete(Unit); unblock.await() },{true})
        val old=Job(); val fresh=Job()
        repair.registerOwner(old); repair.registerOwner(fresh)
        val a=async(start=CoroutineStart.UNDISPATCHED){ repair.prepare(old) }
        entered.await()
        val b=async(start=CoroutineStart.UNDISPATCHED){ repair.prepare(fresh) }
        val waiting=!b.isCompleted; val before=calls; val readyBefore=repair.startupReady
        unblock.complete(Unit)
        assertTrue(a.await()); assertTrue(b.await())
        assertTrue(waiting); assertFalse(readyBefore); assertEquals(1,before); assertEquals(1,calls)
        old.cancel(); fresh.cancel()
    }

    @Test fun failedStartupIsNotReadyAndLocalRetryMaySucceed() = runBlocking {
        var calls=0
        val recovery=ProcessChatRecovery({0L},{if(++calls==1) error("synthetic disk failure")},{true})
        val owner=Job(); recovery.registerOwner(owner)
        assertFalse(recovery.prepare(owner)); assertFalse(recovery.startupReady)
        assertTrue(recovery.prepare(owner)); assertTrue(recovery.startupReady); assertEquals(2,calls)
        owner.cancel()
    }

    @Test fun waitOnlyCancelledOldOwnerThroughActualNoncancellableCleanup() = runBlocking {
        val gate=RestoreAdmissionGate()
        val old=Job()
        val oldScope=CoroutineScope(coroutineContext + old)
        val work=RestoreChatWork(gate,oldScope){}
        val entered=CompletableDeferred<Unit>(); val release=CompletableDeferred<Unit>()
        val recovery=ProcessChatRecovery({gate.currentEpoch()},{},{true},1000)
        val fresh=Job()
        recovery.registerOwner(old); recovery.registerOwner(fresh)
        assertTrue(recovery.prepare(old))
        val actual=requireNotNull(work.start {
            oldScope.launch(start=CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { entered.complete(Unit); release.await() }
                }
            }
        })
        old.cancel(); entered.await()
        val successor=async(start=CoroutineStart.UNDISPATCHED){
            val lease=requireNotNull(gate.beginRun(gate.currentEpoch()))
            try { recovery.prepare(fresh) } finally { gate.endRun(lease) }
        }
        val waits=!successor.isCompleted
        val restoreDenied=gate.beginRestore()==null
        release.complete(Unit)
        assertTrue(successor.await()); actual.join(); old.join()
        assertTrue(waits); assertTrue(restoreDenied)
        val restore=requireNotNull(gate.beginRestore()); gate.endRestore(restore,false)
        fresh.cancel()
    }

    @Test fun cleanupTimeoutDoesNotClaimReadyUntilActualRelease() = runBlocking {
        val old=Job(); val fresh=Job()
        val entered=CompletableDeferred<Unit>(); val release=CompletableDeferred<Unit>()
        val cleanup=CoroutineScope(coroutineContext + old).launch(start=CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { entered.complete(Unit); release.await() }
            }
        }
        val recovery=ProcessChatRecovery({0L},{},{true},20)
        recovery.registerOwner(old); recovery.registerOwner(fresh)
        assertTrue(recovery.prepare(old))
        old.cancel(); entered.await()
        try { assertFalse(recovery.prepare(fresh)) } finally { release.complete(Unit); cleanup.join(); old.join() }
        assertTrue(recovery.prepare(fresh)); fresh.cancel()
    }

    @Test fun exactUnsettledFinalizationRepairIsRetriedOnlyAfterItsActualJobEnds() = runBlocking {
        val repaired=mutableListOf<UnsettledOrdinaryRow>()
        var fail=true
        val recovery=ProcessChatRecovery({4L},{},{ row -> repaired.add(row); !fail })
        val owner=Job(); val oldRun=Job(); val next=Job()
        recovery.registerOwner(owner); recovery.registerOwner(next)
        assertTrue(recovery.prepare(owner))
        val row=UnsettledOrdinaryRow(4L,"conversation","assistant","user")
        recovery.noteUnsettled(oldRun,row)
        assertTrue(recovery.prepare(next)); assertTrue(repaired.isEmpty()) // still actual live job
        oldRun.complete()
        assertFalse(recovery.prepare(next)); assertEquals(listOf(row),repaired)
        fail=false
        assertTrue(recovery.prepare(next)); assertEquals(listOf(row,row),repaired)
        assertTrue(recovery.prepare(next)); assertEquals(listOf(row,row),repaired)
        owner.cancel(); next.cancel()
    }

    @Test fun restoredEpochDiscardsOldRepairEvenForReusedIds() = runBlocking {
        var epoch=8L; var repairs=0
        val recovery=ProcessChatRecovery({epoch},{},{repairs++; true})
        val owner=Job(); val run=Job()
        recovery.registerOwner(owner); assertTrue(recovery.prepare(owner))
        recovery.noteUnsettled(run,UnsettledOrdinaryRow(8L,"conversation","assistant","user"))
        run.complete(); epoch=9L
        assertTrue(recovery.prepare(owner)); assertEquals(0,repairs)
        owner.cancel()
    }

    @Test fun cancellationDuringInitialRepairDoesNotClaimCompletedOrSwallowCancellation() = runBlocking {
        var count=0
        val entered=CompletableDeferred<Unit>()
        val repair=ProcessChatRecovery({0L},{
            if(++count==1){entered.complete(Unit); awaitCancellation()}
        },{true})
        val old=Job(); val new=Job()
        repair.registerOwner(old); repair.registerOwner(new)
        val load=launch(start=CoroutineStart.UNDISPATCHED){repair.prepare(old)}
        entered.await(); load.cancelAndJoin()
        assertFalse(repair.startupReady); assertTrue(repair.prepare(new)); assertEquals(2,count)
        old.cancel(); new.cancel()
    }
}
