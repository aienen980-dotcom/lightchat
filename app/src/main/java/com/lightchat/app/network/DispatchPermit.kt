package com.lightchat.app.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import okhttp3.HttpUrl

/**
 * Process-local, monotonically revocable permission to enqueue a request.
 * A run can retain the same token across all its model rounds and search
 * calls. Foreground pausing affects only a never-admitted first dispatch;
 * after actual admission, the token cannot return to that state.
 * Revocation, the foreground gate and actual nonblocking enqueue are
 * ordered under one short lock. Each search registers its own child scope
 * so revocation stops active calls as well as denying the next enqueue.
 * Normal model calls retain their independent cancellation mechanism.
 */
class DispatchPermit {
    private val lock = Any()

    @Volatile var revoked: Boolean = false
        private set

    @Volatile var hasAdmittedFirst: Boolean = false
        private set

    private var pausedBeforeFirst: Boolean = false

    private var searches: MutableSet<Job>? = null

    fun revoke() {
        val pending = synchronized(lock) {
            revoked = true
            searches.also { searches = null }
        }
        // Cancellation can run handlers immediately. Never do it under the
        // admission lock or while iterating a collection still owned by calls.
        pending?.forEach { it.cancel(CancellationException("Search permission was revoked.")) }
    }

    internal fun attachSearch(child: Job) = synchronized(lock) {
        if (revoked) throw CancellationException("Search permission was revoked.")
        val active = searches ?: mutableSetOf<Job>().also { searches = it }
        active.add(child)
        Unit
    }

    internal fun detachSearch(child: Job) {
        synchronized(lock) { searches?.remove(child) }
    }

    fun setForegroundBeforeFirstDispatch(foreground: Boolean) {
        synchronized(lock) {
            if (!revoked && !hasAdmittedFirst) pausedBeforeFirst = !foreground
        }
    }

    internal fun <T : Any> admit(start: () -> T?): DispatchOutcome<T> = synchronized(lock) {
        when {
            revoked -> DispatchOutcome.Revoked
            pausedBeforeFirst && !hasAdmittedFirst -> DispatchOutcome.Paused
            else -> {
                val opened = start()
                if (opened == null) DispatchOutcome.NotOpened
                else {
                    hasAdmittedFirst = true
                    DispatchOutcome.Opened(opened)
                }
            }
        }
    }
}

internal sealed interface DispatchOutcome<out T : Any> {
    data class Opened<T : Any>(val value: T) : DispatchOutcome<T>
    data object Paused : DispatchOutcome<Nothing>
    data object Revoked : DispatchOutcome<Nothing>
    data object NotOpened : DispatchOutcome<Nothing>
    data object MemoryDenied : DispatchOutcome<Nothing>
}

/** This denial means no HTTP call was enqueued, not a provider/network error. */
class DispatchPausedException : CancellationException("The first dispatch is paused until foreground.")

/** Absent token is the original ordinary-request path, not an implicit denial. */
internal fun <T : Any> dispatchIfAllowed(permit: DispatchPermit?, start: () -> T?): DispatchOutcome<T> =
    if (permit != null) permit.admit(start)
    else start()?.let { DispatchOutcome.Opened(it) } ?: DispatchOutcome.NotOpened


/** Actual provider admission: live privacy gate and normal run permit order the same nonblocking opener. */
internal fun <T : Any> dispatchModelIfAllowed(
    request: ChatRequest, actualUrl: HttpUrl, start: () -> T?,
): DispatchOutcome<T> {
    val guard = request.memoryPrivacy ?: return dispatchIfAllowed(request.dispatchPermit, start)
    return guard.admit(request.profile, request.modelId, request.conversationId, actualUrl, request.dispatchPermit) {
        dispatchIfAllowed(request.dispatchPermit, start).also {
            if (it is DispatchOutcome.Opened) guard.noteAdmitted(request)
        }
    } ?: DispatchOutcome.MemoryDenied
}

internal const val MEMORY_PRIVACY_DENIED_DETAIL = "Memory privacy permission changed before network admission."

internal fun memoryPrivacyDeniedError() = ChatEvent.Error(
    ChatErrorKind.INVALID_REQUEST, detail = MEMORY_PRIVACY_DENIED_DETAIL, retryable = false,
)
