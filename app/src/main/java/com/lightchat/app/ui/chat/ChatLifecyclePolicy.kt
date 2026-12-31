package com.lightchat.app.ui.chat

internal enum class OrdinaryEndCause { NATURAL, USER_STOP, INTERRUPTED }

internal object ChatLifecyclePolicy {
    /** Every stopped ordinary screen closes first-only admission, including
     * configuration gaps. A retained temporary owner keeps its existing
     * in-memory configuration recreation behavior; true background revokes it. */
    fun onStop(changingConfigurations: Boolean, foregroundChanged: (Boolean, Boolean) -> Unit) {
        foregroundChanged(false, changingConfigurations)
    }

    /** A cancelled scope is not evidence that the user chose Stop. */
    fun ordinaryEnd(cancelled: Boolean, explicitUserStop: Boolean): OrdinaryEndCause = when {
        explicitUserStop -> OrdinaryEndCause.USER_STOP
        cancelled -> OrdinaryEndCause.INTERRUPTED
        else -> OrdinaryEndCause.NATURAL
    }
}
