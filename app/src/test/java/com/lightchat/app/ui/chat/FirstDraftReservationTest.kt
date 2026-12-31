package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

/** Exact first-draft capacity and receipt contract on the real ordinary registry. */
class FirstDraftReservationTest {
    private fun id(conversation: String, run: String = "run-$conversation") =
        RunIdentity(ChatTarget.Persisted(conversation), run)

    private fun attempt(n: String = "one", composer: ComposerDraftSession = ComposerDraftSession("unsent")) =
        FirstDraftAttempt(
            attemptId = "attempt-$n",
            draftToken = composer.current.token,
            draftRevision = composer.current.revision,
            candidateConversationId = "planned-$n",
            runId = "run-$n",
            userMessageId = "user-$n",
            assistantMessageId = "assistant-$n",
        )

    private fun receipt(a: FirstDraftAttempt) = FirstDraftCommitReceipt(
        a.attemptId, id(a.candidateConversationId, a.runId),
        a.userMessageId, a.assistantMessageId,
    )

    private fun reserve(
        registry: ConversationRunRegistry<String>,
        a: FirstDraftAttempt,
        phase: ConversationRunPhase,
        position: Int? = null,
        payload: String = "immutable-first",
    ): FirstDraftReservation {
        val result = registry.reserveFirstDraft(a, payload)
        assertTrue("a real capacity reservation is required, got $result",
            result is FirstDraftReservationDecision.Reserved)
        result as FirstDraftReservationDecision.Reserved
        assertEquals(FirstDraftReservationState(phase, position), result.state)
        assertSame(a, result.reservation.attempt)
        return result.reservation
    }

    private fun started(registry: ConversationRunRegistry<String>, identity: RunIdentity, payload: String = identity.runId) {
        assertEquals(RunAdmission.Started(ConversationRunWork(identity,payload)), registry.submit(identity,payload))
    }

    private fun queued(registry: ConversationRunRegistry<String>, identity: RunIdentity, position: Int, payload: String = identity.runId) {
        assertEquals(RunAdmission.Queued(identity,position),registry.submit(identity,payload))
    }

    @Test fun idleReservationConsumesCapacityWithoutInventingPersistedOwner() {
        val registry = ConversationRunRegistry<String>(initialLimit=2)
        val a = attempt()
        val birth = reserve(registry,a,ConversationRunPhase.RUNNING)
        assertEquals(1,registry.activeCount)
        assertEquals(0,registry.queuedCount)
        assertTrue(registry.states().isEmpty())
        assertNull(registry.stateFor(ChatTarget.Persisted(a.candidateConversationId)))
        assertFalse(registry.ownsActive(receipt(a).identity))
        assertFalse(registry.acceptsEvents(receipt(a).identity))
        assertEquals(FirstDraftReservationState(ConversationRunPhase.RUNNING),registry.stateForFirstDraft(birth))
        val other=id("existing")
        started(registry,other)
        assertEquals(2,registry.activeCount)
        assertTrue(registry.acceptsEvents(other))
    }

    @Test fun busyOrdinaryConversationsReserveBirthAheadOfLaterWorkWithoutOpeningUnboundSlot() {
        val registry=ConversationRunRegistry<String>()
        val a=id("a");val b=id("b");val c=id("c");val later=id("later")
        started(registry,a);started(registry,b);started(registry,c)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.QUEUED,1)
        queued(registry,later,2,"later-snapshot")
        assertEquals(2,registry.queuedCount)
        assertEquals(listOf(a,b,c,later),registry.states().map{it.identity})
        assertEquals(RunCompletion<String>(true),registry.complete(a)) // unbound birth only takes a slot
        assertEquals(3,registry.activeCount)
        assertEquals(1,registry.queuedCount)
        assertEquals(FirstDraftReservationState(ConversationRunPhase.RUNNING),registry.stateForFirstDraft(birth))
        assertFalse(registry.acceptsEvents(receipt(planned).identity))
        assertTrue(registry.acceptsEvents(b));assertTrue(registry.acceptsEvents(c))
        val committed=receipt(planned)
        assertEquals(RunAdmission.Started(ConversationRunWork(committed.identity,"immutable-first")),
            registry.bindFirstDraft(birth,committed))
        assertEquals(listOf(ConversationRunWork(later,"later-snapshot")),registry.complete(committed.identity).started)
    }

    @Test fun bindingQueuedBirthRetainsItsOriginalFifoPositionAndPayload() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");val before=id("before");val after=id("after")
        started(registry,a);queued(registry,before,1,"first-existing")
        val plan=attempt()
        val birth=reserve(registry,plan,ConversationRunPhase.QUEUED,2,payload="captured-new")
        queued(registry,after,3,"last-existing")
        val committed=receipt(plan)
        assertEquals(RunAdmission.Queued(committed.identity,2),registry.bindFirstDraft(birth,committed))
        assertNull(registry.stateForFirstDraft(birth))
        assertEquals(listOf(a,before,committed.identity,after),registry.states().map{it.identity})
        assertEquals(listOf(ConversationRunWork(before,"first-existing")),registry.complete(a).started)
        assertEquals(listOf(ConversationRunWork(committed.identity,"captured-new")),registry.complete(before).started)
        assertEquals(listOf(ConversationRunWork(after,"last-existing")),registry.complete(committed.identity).started)
    }

    @Test fun fullQueueRefusesFirstDraftWithoutConsumingScopeOrOrdinaryWork() {
        val registry=ConversationRunRegistry<String>(initialLimit=1,queueCapacity=1)
        val a=id("a");val b=id("b")
        started(registry,a);queued(registry,b,1)
        val composer=ComposerDraftSession("do not erase")
        val before=composer.current
        assertEquals(FirstDraftReservationDecision.Rejected(RunAdmissionRejection.QUEUE_FULL),
            registry.reserveFirstDraft(attempt(composer=composer),"new"))
        assertEquals(before,composer.current)
        assertEquals(1,registry.activeCount);assertEquals(1,registry.queuedCount)
        assertTrue(registry.acceptsEvents(a))
        assertEquals(ConversationRunState(b,ConversationRunPhase.QUEUED,1),registry.stateFor(b.target))
    }

    @Test fun duplicateReservationAndWrongDurableReceiptCannotBindButExactReceiptBindsOnce() {
        val registry=ConversationRunRegistry<String>(initialLimit=2)
        val a=attempt()
        val birth=reserve(registry,a,ConversationRunPhase.RUNNING)
        assertEquals(FirstDraftReservationDecision.Rejected(RunAdmissionRejection.ALREADY_BUSY),
            registry.reserveFirstDraft(attempt("two"),"another birth"))
        val good=receipt(a)
        assertNull(registry.bindFirstDraft(birth,good.copy(attemptId="wrong")))
        assertNull(registry.bindFirstDraft(birth,good.copy(identity=id("wrong",a.runId))))
        assertNull(registry.bindFirstDraft(birth,good.copy(identity=id(a.candidateConversationId,"wrong"))))
        assertNull(registry.bindFirstDraft(birth,good.copy(userMessageId="wrong")))
        assertNull(registry.bindFirstDraft(birth,good.copy(assistantMessageId="wrong")))
        assertNull(registry.bindFirstDraft(FirstDraftReservation(a),good)) // forged ticket object
        assertTrue(registry.states().isEmpty())
        assertEquals(RunAdmission.Started(ConversationRunWork(good.identity,"immutable-first")),
            registry.bindFirstDraft(birth,good))
        assertNull(registry.bindFirstDraft(birth,good))
        assertEquals(RunCancelResult.NOT_FOUND,registry.cancelFirstDraft(birth))
        assertEquals(RunCompletion<String>(false),registry.settleFirstDraft(birth))
        assertTrue(registry.acceptsEvents(good.identity))
    }

    @Test fun cancellingQueuedBirthReleasesOnlyItsPlaceAndLateReceiptCannotDispatch() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");val later=id("later")
        started(registry,a)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.QUEUED,1)
        queued(registry,later,2)
        assertEquals(RunCancelResult.CANCELLED_QUEUED,registry.cancelFirstDraft(birth))
        assertNull(registry.stateForFirstDraft(birth))
        assertNull(registry.bindFirstDraft(birth,receipt(planned)))
        assertEquals(RunCompletion<String>(false),registry.settleFirstDraft(birth))
        assertTrue(registry.acceptsEvents(a))
        assertEquals(ConversationRunState(later,ConversationRunPhase.QUEUED,1),registry.stateFor(later.target))
        assertEquals(listOf(ConversationRunWork(later,later.runId)),registry.complete(a).started)
    }

    @Test fun activeBirthCancellationRetainsSlotUntilItsOwnSettlementAndNeverBinds() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.RUNNING)
        val other=id("other")
        queued(registry,other,1)
        assertEquals(RunCancelResult.CANCEL_RUNNING,registry.cancelFirstDraft(birth))
        assertEquals(RunCancelResult.ALREADY_CANCELLING,registry.cancelFirstDraft(birth))
        assertEquals(FirstDraftReservationState(ConversationRunPhase.CANCELLING),registry.stateForFirstDraft(birth))
        assertEquals(1,registry.activeCount);assertEquals(1,registry.queuedCount)
        assertNull(registry.bindFirstDraft(birth,receipt(planned)))
        assertEquals(listOf(ConversationRunWork(other,other.runId)),registry.settleFirstDraft(birth).started)
        assertEquals(RunCompletion<String>(false),registry.settleFirstDraft(birth))
        assertTrue(registry.acceptsEvents(other))
    }

    @Test fun failedUncommittedBirthSettlesAndPreservesNewDraftAndOtherReservation() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val composer=ComposerDraftSession("original")
        val planned=attempt(composer=composer)
        val birth=reserve(registry,planned,ConversationRunPhase.RUNNING)
        val waiting=id("waiting")
        queued(registry,waiting,1)
        composer.updateText("new revision or unsent text")
        val current=composer.current
        assertEquals(RunCompletion(true,listOf(ConversationRunWork(waiting,waiting.runId))),registry.settleFirstDraft(birth))
        assertEquals(current,composer.current)
        assertNull(registry.bindFirstDraft(birth,receipt(planned)))
        assertTrue(registry.acceptsEvents(waiting))
    }

    @Test fun unboundBirthPromotionWaitsForForegroundThenOccupiesSlotWithoutReturningWork() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");started(registry,a)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.QUEUED,1)
        registry.setDispatchEnabled(false)
        assertEquals(RunCompletion<String>(true),registry.complete(a))
        assertEquals(0,registry.activeCount);assertEquals(1,registry.queuedCount)
        assertEquals(FirstDraftReservationState(ConversationRunPhase.QUEUED,1),registry.stateForFirstDraft(birth))
        assertTrue(registry.setDispatchEnabled(true).isEmpty())
        assertEquals(1,registry.activeCount);assertEquals(0,registry.queuedCount)
        assertEquals(FirstDraftReservationState(ConversationRunPhase.RUNNING),registry.stateForFirstDraft(birth))
        val committed=receipt(planned)
        assertEquals(RunAdmission.Started(ConversationRunWork(committed.identity,"immutable-first")),
            registry.bindFirstDraft(birth,committed))
    }

    @Test fun increasingLimitPromotesUnboundBirthAndOrdinaryWorkWithoutForgingBirthDispatch() {
        val registry=ConversationRunRegistry<String>(initialLimit=1)
        val a=id("a");val b=id("b")
        started(registry,a)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.QUEUED,1)
        queued(registry,b,2,"existing")
        assertEquals(listOf(ConversationRunWork(b,"existing")),registry.setLimit(3))
        assertEquals(3,registry.activeCount);assertEquals(0,registry.queuedCount)
        assertTrue(registry.acceptsEvents(a));assertTrue(registry.acceptsEvents(b))
        assertEquals(FirstDraftReservationState(ConversationRunPhase.RUNNING),registry.stateForFirstDraft(birth))
        assertFalse(registry.acceptsEvents(receipt(planned).identity))
        assertTrue(registry.setLimit(1).isEmpty())
        assertEquals(3,registry.activeCount) // never cancel admitted work to shrink
    }

    @Test fun aRealTargetCollisionCannotLetBirthOverwriteExistingRun() {
        val registry=ConversationRunRegistry<String>(initialLimit=2)
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.RUNNING)
        // Simulate an already registered persisted target appearing before
        // the actual commit receipt is consumed. Never alias either run.
        val existing=id(planned.candidateConversationId,"existing")
        started(registry,existing)
        assertNull(registry.bindFirstDraft(birth,receipt(planned)))
        assertTrue(registry.acceptsEvents(existing))
        assertEquals(2,registry.activeCount)
        assertEquals(RunCompletion<String>(true),registry.settleFirstDraft(birth))
        assertTrue(registry.acceptsEvents(existing))
        assertEquals(1,registry.activeCount)
    }

    @Test fun temporaryReceiptCannotTurnBirthIntoOrdinaryHistory() {
        val registry=ConversationRunRegistry<String>()
        val planned=attempt()
        val birth=reserve(registry,planned,ConversationRunPhase.RUNNING)
        val temp=receipt(planned).copy(identity=RunIdentity(
            ChatTarget.Temporary(planned.candidateConversationId,1L),planned.runId))
        assertNull(registry.bindFirstDraft(birth,temp))
        assertTrue(registry.states().isEmpty())
        assertNull(registry.stateFor(temp.identity.target))
        assertEquals(RunCompletion<String>(true),registry.settleFirstDraft(birth))
    }

    @Test fun oldOpaqueTicketCannotCancelOrSettleReplacementEvenWithSameDraftScope() {
        val registry=ConversationRunRegistry<String>()
        val composer=ComposerDraftSession("kept")
        val a=attempt("old",composer)
        val old=reserve(registry,a,ConversationRunPhase.RUNNING)
        assertEquals(RunCompletion<String>(true),registry.settleFirstDraft(old))
        val b=attempt("new",composer)
        val fresh=reserve(registry,b,ConversationRunPhase.RUNNING)
        assertEquals(RunCancelResult.NOT_FOUND,registry.cancelFirstDraft(old))
        assertEquals(RunCompletion<String>(false),registry.settleFirstDraft(old))
        assertNull(registry.bindFirstDraft(old,receipt(b)))
        assertEquals(FirstDraftReservationState(ConversationRunPhase.RUNNING),registry.stateForFirstDraft(fresh))
    }

    @Test fun backgroundDeniesNewBirthWithoutAffectingAlreadyAdmittedOrdinaryOrComposer() {
        val registry=ConversationRunRegistry<String>()
        val existing=id("active");started(registry,existing)
        registry.setDispatchEnabled(false)
        val composer=ComposerDraftSession("still unsent")
        val old=composer.current
        assertEquals(FirstDraftReservationDecision.Rejected(RunAdmissionRejection.DISPATCH_PAUSED),
            registry.reserveFirstDraft(attempt(composer=composer),"no"))
        assertEquals(old,composer.current)
        assertTrue(registry.acceptsEvents(existing))
    }

    @Test fun invalidPlannedIdentityCannotBecomeAnUnboundedOrMalformedReservation() {
        val a=attempt()
        assertThrows(IllegalArgumentException::class.java){ a.copy(attemptId="") }
        assertThrows(IllegalArgumentException::class.java){ a.copy(draftRevision=-1L) }
        assertThrows(IllegalArgumentException::class.java){ a.copy(userMessageId=a.assistantMessageId) }
        assertThrows(IllegalArgumentException::class.java){ a.copy(candidateConversationId=" ") }
    }
}
