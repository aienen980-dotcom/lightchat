package com.lightchat.app.ui.chat

/** Pure scroll-follow state and one-shot callback ownership; no Android Views. */
internal class ScrollFollowController {
    enum class Action { NONE, PIN, JUMP, RESTORE }

    class Ticket internal constructor()

    var following: Boolean = true
        private set

    private var pendingPin: Ticket? = null
    private var pendingJump: Ticket? = null

    fun onScrolled(dy: Int, atBottom: Boolean) {
        if (dy < 0) {
            following = false
        } else if (dy > 0 && atBottom) {
            following = true
        }
    }

    fun followExplicitly() {
        following = true
    }

    fun onOwnerTransition(previous: ChatTarget?, next: ChatTarget?) {
        // Every owner transition ends the old callback lifetime, including
        // ordinary A -> B -> A and temporary epoch changes.
        if (previous != next) {
            pendingPin = null
            pendingJump = null
        }
    }

    fun onSnapshot(
        previous: ChatTarget?,
        next: ChatTarget?,
        structureChanged: Boolean,
        hasMessages: Boolean,
        liveUpdate: Boolean,
        restoredFollow: Boolean?,
    ): Action {
        if (restoredFollow != null) {
            following = restoredFollow
            return Action.RESTORE
        }
        // Opening a different conversation is deliberate navigation. Within
        // the same owner, an async structural update (e.g. queued placeholder)
        // is not user intent and must never override a later scroll upward.
        if (previous != next) following = true
        return when {
            structureChanged && hasMessages && following -> Action.JUMP
            liveUpdate && following -> Action.PIN
            else -> Action.NONE
        }
    }

    fun requestPin(): Ticket? {
        if (!following || pendingPin != null) return null
        return Ticket().also { pendingPin = it }
    }

    fun requestJump(): Ticket? {
        if (!following || pendingJump != null) return null
        return Ticket().also { pendingJump = it }
    }

    fun consumePin(ticket: Ticket): Boolean {
        if (pendingPin !== ticket) return false
        pendingPin = null
        return following
    }

    fun consumeJump(ticket: Ticket): Boolean {
        if (pendingJump !== ticket) return false
        pendingJump = null
        return following
    }
}
