package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ScrollFollowControllerTest {
    private val a=ChatTarget.Persisted("a")
    private val b=ChatTarget.Persisted("b")
    private val temp1=ChatTarget.Temporary("temp",1)
    private val temp2=ChatTarget.Temporary("temp",2)

    private fun render(
        controller: ScrollFollowController,
        previous: ChatTarget?,
        next: ChatTarget?,
        structure: Boolean = false,
        hasMessages: Boolean = true,
        live: Boolean = false,
        restore: Boolean? = null,
    ): ScrollFollowController.Action {
        controller.onOwnerTransition(previous,next)
        return controller.onSnapshot(previous,next,structure,hasMessages,live,restore)
    }

    @Test fun lateSameChatPlaceholderDoesNotPullUserAwayFromOlderMessages() {
        val controller=ScrollFollowController()
        controller.onScrolled(-80,false)
        assertFalse(controller.following)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,a,a,structure=true,live=true))
        assertFalse(controller.following)
    }

    @Test fun sameOwnerNonStreamingStructuralRefreshKeepsReadingPosition() {
        val controller=ScrollFollowController()
        controller.onScrolled(-24,false)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,a,a,structure=true))
        assertFalse(controller.following)
    }

    @Test fun userScrolledAfterExplicitSendOverridesLateAsynchronousAppend() {
        val controller=ScrollFollowController()
        controller.followExplicitly()
        controller.onScrolled(-30,false)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,b,b,structure=true,live=true))
        assertFalse(controller.following)
    }

    @Test fun explicitSendBranchRegenerateOrEditCanFollowAgainIfUserHasNotScrolledAway() {
        val controller=ScrollFollowController()
        controller.onScrolled(-50,false)
        controller.followExplicitly()
        assertEquals(ScrollFollowController.Action.JUMP,render(controller,a,a,structure=true))
        assertTrue(controller.following)
    }

    @Test fun sameOwnerTextTicksFollowAtBottomButNeverPinAwayFromBottom() {
        val controller=ScrollFollowController()
        assertEquals(ScrollFollowController.Action.PIN,render(controller,a,a,live=true))
        controller.onScrolled(-20,false)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,a,a,live=true))
        assertFalse(controller.following)
        controller.onScrolled(20,true)
        assertEquals(ScrollFollowController.Action.PIN,render(controller,a,a,live=true))
    }

    @Test fun matchingOrdinaryRestoreWinsOverStructuralChangeAndKeepsSavedFollowFlag() {
        val controller=ScrollFollowController()
        assertEquals(ScrollFollowController.Action.RESTORE,render(controller,null,a,structure=true,restore=false))
        assertFalse(controller.following)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,a,a,live=true))
    }

    @Test fun deliberatelyOpeningDifferentConversationKeepsExistingBottomNavigation() {
        val controller=ScrollFollowController()
        controller.onScrolled(-70,false)
        assertEquals(ScrollFollowController.Action.JUMP,render(controller,a,b,structure=true))
        assertTrue(controller.following)
    }

    @Test fun temporaryEpochTransitionStillInvalidatesOldCallbackEvenSameStringId() {
        val controller=ScrollFollowController()
        val stale=controller.requestPin()!!
        render(controller,temp1,temp2,structure=true)
        val current=controller.requestPin()
        assertNotNull(current)
        assertFalse(controller.consumePin(stale))
        assertTrue(controller.consumePin(current!!))
    }

    @Test fun ordinaryAtoBInvalidatesBothOldCallbacksWithoutClearingNewOwnersTickets() {
        val controller=ScrollFollowController()
        val stalePin=controller.requestPin()!!
        val staleJump=controller.requestJump()!!
        render(controller,a,b,structure=true)
        val bPin=controller.requestPin()
        val bJump=controller.requestJump()
        assertNotNull(bPin)
        assertNotNull(bJump)
        assertFalse(controller.consumePin(stalePin))
        assertFalse(controller.consumeJump(staleJump))
        assertNull(controller.requestPin())
        assertNull(controller.requestJump())
        assertTrue(controller.consumePin(bPin!!))
        assertTrue(controller.consumeJump(bJump!!))
    }

    @Test fun ordinaryAtoBtoAOldCallbackCannotActOnNewOwnershipLifetime() {
        val controller=ScrollFollowController()
        val stale=controller.requestJump()!!
        render(controller,a,b,structure=true)
        render(controller,b,a,structure=true)
        val fresh=controller.requestJump()
        assertNotNull(fresh)
        assertFalse(controller.consumeJump(stale))
        assertTrue(controller.consumeJump(fresh!!))
    }

    @Test fun repeatedSameOwnerTicksKeepOneOutstandingPinAndAllowNextAfterConsume() {
        val controller=ScrollFollowController()
        val ticket=controller.requestPin()!!
        repeat(25) {
            render(controller,a,a,live=true)
            assertNull(controller.requestPin())
        }
        assertTrue(controller.consumePin(ticket))
        assertNotNull(controller.requestPin())
        assertFalse(controller.consumePin(ticket))
    }

    @Test fun userScrollAwayAfterSchedulingSuppressesBothCallbacksAndAllowsFollowingLater() {
        val controller=ScrollFollowController()
        val pin=controller.requestPin()!!
        val jump=controller.requestJump()!!
        controller.onScrolled(-5,false)
        assertFalse(controller.consumePin(pin))
        assertFalse(controller.consumeJump(jump))
        assertNull(controller.requestPin())
        controller.onScrolled(100,true)
        assertTrue(controller.following)
        assertNotNull(controller.requestPin())
        assertNotNull(controller.requestJump())
    }

    @Test fun downwardMovementBeforeBottomOrZeroDeltaDoesNotRestoreFollowing() {
        val controller=ScrollFollowController()
        controller.onScrolled(-4,false)
        controller.onScrolled(4,false)
        controller.onScrolled(0,true)
        assertFalse(controller.following)
        controller.onScrolled(4,true)
        assertTrue(controller.following)
    }

    @Test fun emptySameOwnerRefreshDoesNotForceFollowForLaterAppointments() {
        val controller=ScrollFollowController()
        controller.onScrolled(-35,false)
        assertEquals(ScrollFollowController.Action.NONE,render(controller,a,a,structure=true,hasMessages=false))
        assertFalse(controller.following)
    }

    @Test fun idleIdenticalSnapshotDoesNotScheduleAJumpOrPin() {
        val controller=ScrollFollowController()
        assertEquals(ScrollFollowController.Action.NONE,render(controller,b,b))
    }

    @Test fun explicitSavedAnchorCanRestoreFollowingWithoutOverridingRestoreCommand() {
        val controller=ScrollFollowController()
        controller.onScrolled(-80,false)
        assertEquals(ScrollFollowController.Action.RESTORE,render(controller,a,b,structure=true,restore=true))
        assertTrue(controller.following)
    }
}
