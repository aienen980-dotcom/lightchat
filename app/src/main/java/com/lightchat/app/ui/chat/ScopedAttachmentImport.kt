package com.lightchat.app.ui.chat

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Owns the imported file until the composer claims it. Import itself may finish
 * after cancellation; acquire ownership before returning to the cancellable context
 * so the finally block can always clean up a completed but unclaimed file.
 *
 * [isCurrent] and the handoff execute on the caller's dispatcher. The caller must
 * hold its state mutex when invoking claim(), then publish the already prepared
 * pending item with no suspension between claim and insertion.
 */
internal suspend fun <T : Any> consumeAttachmentImport(
    isCurrent: () -> Boolean,
    importer: suspend () -> Result<T>,
    onFailure: suspend (Throwable?) -> Unit,
    deleteUnclaimed: suspend (T) -> Unit,
    onImported: suspend (T, claim: () -> Boolean) -> Unit,
) {
    var unclaimed: T? = null
    try {
        val result = withContext(NonCancellable) {
            importer().also { unclaimed = it.getOrNull() }
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val imported = result.getOrNull()
        if (imported == null) {
            onFailure(result.exceptionOrNull())
            return
        }
        onImported(imported) {
            if (!isCurrent() || unclaimed == null) {
                false
            } else {
                unclaimed = null
                true
            }
        }
    } finally {
        unclaimed?.let { imported ->
            withContext(NonCancellable) { deleteUnclaimed(imported) }
        }
    }
}
