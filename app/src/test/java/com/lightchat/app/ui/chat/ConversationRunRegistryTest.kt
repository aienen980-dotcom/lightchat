package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

/** The work payload models the captured immutable request/options, not global UI selection. */
class ConversationRunRegistryTest {
    private fun id(conversation: String, run: String = "run-$conversation") =
        RunIdentity(ChatTarget.Persisted(conversation), run)

    private fun started(registry: ConversationRunRegistry<String>, identity: RunIdentity, payload: String = identity.runId) {
        assertEquals(RunAdmission.Started(ConversationRunWork(identity, payload)), registry.submit(identity, payload))
    }

    private fun queued(registry: ConversationRunRegistry<String>, identity: RunIdentity, position: Int, payload: String = identity.runId) {
        assertEquals(RunAdmission.Queued(identity, position), registry.submit(identity, payload))
    }

    @Test fun defaultAdmitsThreeIndependentOrdinaryRunsAndQueuesFourth() {
        val registry = ConversationRunRegistry<String>()
        val a = id("a"); val b = id("b"); val c = id("c"); val d = id("d")
        started(registry, a); started(registry, b); started(registry, c)
        queued(registry, d, 1)
        assertEquals(3, registry.limit)
        assertEquals(3, registry.activeCount)
        assertEquals(1, registry.queuedCount)
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.ALREADY_BUSY),
            registry.submit(id("b","replacement"), "duplicate"))
        assertTrue(registry.acceptsEvents(a)); assertTrue(registry.acceptsEvents(b)); assertTrue(registry.acceptsEvents(c))
        assertFalse(registry.acceptsEvents(d))
    }

    @Test fun terminalCompletionPromotesQueuedWorkInFifoOrderWithOriginalPayload() {
        val registry = ConversationRunRegistry<String>(initialLimit = 2)
        val a = id("a"); val b = id("b"); val c = id("c"); val d = id("d")
        started(registry, a, "snapshotA"); started(registry, b, "snapshotB")
        queued(registry, c, 1, "snapshotC"); queued(registry, d, 2, "snapshotD")
        assertEquals(RunCompletion(true, listOf(ConversationRunWork(c,"snapshotC"))), registry.complete(a))
        assertEquals(RunCompletion(true, listOf(ConversationRunWork(d,"snapshotD"))), registry.complete(b))
        assertEquals(0, registry.queuedCount)
        assertEquals(2, registry.activeCount)
        assertTrue(registry.acceptsEvents(c)); assertTrue(registry.acceptsEvents(d))
    }

    @Test fun cancellingQueuedWorkDoesNotCancelOrReleaseRunningConversation() {
        val registry = ConversationRunRegistry<String>(initialLimit = 1)
        val a = id("a"); val b = id("b"); val c = id("c")
        started(registry, a); queued(registry, b, 1); queued(registry, c, 2)
        assertEquals(RunCancelResult.CANCELLED_QUEUED, registry.cancel(b))
        assertNull(registry.stateFor(b.target))
        assertEquals(ConversationRunState(c, ConversationRunPhase.QUEUED, 1), registry.stateFor(c.target))
        assertEquals(1, registry.activeCount)
        assertTrue(registry.acceptsEvents(a))
        assertEquals(RunCompletion(true,listOf(ConversationRunWork(c,c.runId))), registry.complete(a))
    }

    @Test fun cancellingOneRunningSlotRetainsCapacityUntilItsOwnTerminalAndDoesNotStopOtherRuns() {
        val registry = ConversationRunRegistry<String>(initialLimit=2)
        val a = id("a"); val b = id("b"); val c = id("c")
        started(registry,a); started(registry,b); queued(registry,c,1)
        assertEquals(RunCancelResult.CANCEL_RUNNING,registry.cancel(a))
        assertEquals(RunCancelResult.ALREADY_CANCELLING,registry.cancel(a))
        assertTrue(registry.ownsActive(a)) // cancellation finalizer can persist the partial
        assertFalse(registry.acceptsEvents(a))
        assertTrue(registry.acceptsEvents(b))
        assertEquals(ConversationRunState(a,ConversationRunPhase.CANCELLING),registry.stateFor(a.target))
        assertEquals(2,registry.activeCount)
        assertEquals(1,registry.queuedCount)
        assertEquals(RunCompletion(true,listOf(ConversationRunWork(c,c.runId))),registry.complete(a))
        assertTrue(registry.acceptsEvents(b)); assertTrue(registry.acceptsEvents(c))
    }

    @Test fun staleCompletionOrStopCannotReleaseAnotherRunInSameConversation() {
        val registry=ConversationRunRegistry<String>(initialLimit=2)
        val old=id("a","old"); val fresh=id("a","fresh"); val another=id("b","old")
        started(registry,old); started(registry,another)
        assertEquals(RunCompletion<String>(true),registry.complete(old))
        started(registry,fresh)
        assertEquals(RunCancelResult.NOT_FOUND,registry.cancel(old))
        assertEquals(RunCompletion<String>(false),registry.complete(old))
        assertFalse(registry.ownsActive(old))
        assertTrue(registry.acceptsEvents(fresh)); assertTrue(registry.acceptsEvents(another))
        assertEquals(2,registry.activeCount)
    }

    @Test fun switchingVisibleSelectionIsAReadAndCannotCancelAnOrdinaryStream() {
        val registry=ConversationRunRegistry<String>()
        val a=id("a"); val b=id("b")
        started(registry,a);started(registry,b)
        // Projecting the selected conversation repeatedly does not mutate slots.
        repeat(3) {
            assertEquals(ConversationRunState(a,ConversationRunPhase.RUNNING),registry.stateFor(a.target))
            assertEquals(ConversationRunState(b,ConversationRunPhase.RUNNING),registry.stateFor(b.target))
        }
        assertTrue(registry.acceptsEvents(a));assertTrue(registry.acceptsEvents(b))
        assertEquals(listOf(a,b),registry.states().map { it.identity })
    }

    @Test fun decreasingLimitDoesNotCancelActiveAndIncreasingPromotesFifo() {
        val registry=ConversationRunRegistry<String>()
        val a=id("a");val b=id("b");val c=id("c");val d=id("d");val e=id("e")
        started(registry,a);started(registry,b);started(registry,c)
        queued(registry,d,1);queued(registry,e,2)
        assertTrue(registry.setLimit(1).isEmpty())
        assertEquals(1,registry.limit)
        assertEquals(3,registry.activeCount)
        assertTrue(registry.complete(a).started.isEmpty())
        assertTrue(registry.complete(b).started.isEmpty())
        assertTrue(registry.acceptsEvents(c))
        assertEquals(listOf(ConversationRunWork(d,d.runId),ConversationRunWork(e,e.runId)),registry.setLimit(3))
        assertEquals(3,registry.activeCount)
        assertEquals(0,registry.queuedCount)
    }

    @Test fun backgroundPauseAllowsCurrentRunButDoesNotDispatchNewOrPromoteQueue() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");val b=id("b");val c=id("c")
        started(registry,a);queued(registry,b,1)
        assertTrue(registry.setDispatchEnabled(false).isEmpty())
        assertTrue(registry.acceptsEvents(a)) // OS may still allow an existing ordinary call
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.DISPATCH_PAUSED),registry.submit(c,c.runId))
        assertEquals(RunCompletion<String>(true),registry.complete(a))
        assertEquals(0,registry.activeCount)
        assertEquals(1,registry.queuedCount)
        assertEquals(listOf(ConversationRunWork(b,b.runId)),registry.setDispatchEnabled(true))
        assertTrue(registry.acceptsEvents(b))
    }

    @Test fun boundedQueueRejectsOverflowWithoutDroppingEarlierWork() {
        val registry=ConversationRunRegistry<String>(initialLimit=1,queueCapacity=2)
        val a=id("a");val b=id("b");val c=id("c");val d=id("d")
        started(registry,a);queued(registry,b,1,"first");queued(registry,c,2,"second")
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.QUEUE_FULL),registry.submit(d,"overflow"))
        assertEquals(listOf(b,c),registry.states().filter { it.phase == ConversationRunPhase.QUEUED }.map { it.identity })
        assertEquals(listOf(ConversationRunWork(b,"first")),registry.complete(a).started)
        assertEquals(listOf(ConversationRunWork(c,"second")),registry.complete(b).started)
    }

    @Test fun temporaryOwnerNeverQueuesOrConsumesPersistedRunSlot() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val temp=RunIdentity(ChatTarget.Temporary("same",1L),"temp")
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.TEMPORARY_TARGET),registry.submit(temp,"private"))
        assertNull(registry.stateFor(temp.target))
        assertEquals(0,registry.activeCount)
        val a=id("same")
        started(registry,a)
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.TEMPORARY_TARGET),registry.submit(temp,"private"))
        assertEquals(0,registry.queuedCount)
        assertTrue(registry.acceptsEvents(a))
    }

    @Test fun oneSlotPerConversationIncludesQueuedAndStaleQueueIdentityCannotCancelReplacement() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");val b1=id("b","one");val b2=id("b","two")
        started(registry,a);queued(registry,b1,1)
        assertEquals(RunAdmission.Rejected(RunAdmissionRejection.ALREADY_BUSY),registry.submit(b2,"dup"))
        assertEquals(RunCancelResult.CANCELLED_QUEUED,registry.cancel(b1))
        queued(registry,b2,1,"replacement")
        assertEquals(RunCancelResult.NOT_FOUND,registry.cancel(b1))
        assertEquals(RunCompletion<String>(false),registry.complete(b1))
        assertEquals(listOf(ConversationRunWork(b2,"replacement")),registry.complete(a).started)
    }

    @Test fun equalTextualRunIdsAcrossConversationsAreNotAliases() {
        val registry=ConversationRunRegistry<String>(initialLimit=2)
        val a=id("a","same");val b=id("b","same");val c=id("c","same")
        started(registry,a,"first");started(registry,b,"second");queued(registry,c,1,"third")
        assertEquals(RunCancelResult.CANCEL_RUNNING,registry.cancel(b))
        assertTrue(registry.acceptsEvents(a))
        assertFalse(registry.acceptsEvents(b))
        assertEquals(listOf(ConversationRunWork(c,"third")),registry.complete(b).started)
        assertTrue(registry.acceptsEvents(a));assertTrue(registry.acceptsEvents(c))
    }

    @Test fun invalidLimitAndCapacityNeverSilentlyBecomeUnbounded() {
        assertThrows(IllegalArgumentException::class.java) { ConversationRunRegistry<String>(initialLimit=0) }
        assertThrows(IllegalArgumentException::class.java) { ConversationRunRegistry<String>(queueCapacity=-1) }
        val registry=ConversationRunRegistry<String>(initialLimit=1,queueCapacity=0)
        val a=id("a");started(registry,a)
        assertThrows(IllegalArgumentException::class.java) { registry.setLimit(9) }
        assertTrue(registry.acceptsEvents(a))
        assertEquals(1,registry.activeCount)
    }
}
