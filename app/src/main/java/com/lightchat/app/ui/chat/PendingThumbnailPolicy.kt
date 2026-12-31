package com.lightchat.app.ui.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Pure policy for bounded composer and message thumbnails. */
internal object PendingThumbnailPolicy {
    const val MAX_EDGE = 512
    const val MAX_BITMAP_BYTES = MAX_EDGE * MAX_EDGE * 4

    fun sampleSize(width: Int, height: Int, targetPx: Int): Int? {
        if (width <= 0 || height <= 0 || targetPx <= 0) return null
        // Keep the former short-side quality preference when possible. The
        // hard cap on *both* decoded dimensions wins on extreme aspect ratios.
        var sample = 1
        while (width.toLong() / (2L * sample) >= targetPx &&
            height.toLong() / (2L * sample) >= targetPx
        ) {
            sample *= 2
        }
        // Conservatively round up native sampled dimensions. Positive Int
        // inputs terminate long before the sample multiplier can overflow.
        val longest = maxOf(width, height).toLong()
        while ((longest + sample - 1L) / sample > MAX_EDGE) {
            sample *= 2
        }
        return sample
    }

    /** Actual metadata check after native decode, independent of the estimate. */
    fun acceptsDecoded(width: Int, height: Int, allocationBytes: Int): Boolean =
        width in 1..MAX_EDGE && height in 1..MAX_EDGE && allocationBytes in 1..MAX_BITMAP_BYTES
}

/** Main-dispatcher binding authority; ticket identity also rejects A -> B -> A stale work. */
internal class PendingThumbnailBinding<K : Any> {
    class Ticket<K : Any> internal constructor(val key: K)

    private var current: Ticket<K>? = null

    fun begin(key: K): Ticket<K>? {
        if (current?.key == key) return null
        return Ticket(key).also { current = it }
    }

    fun isCurrent(ticket: Ticket<K>): Boolean = current === ticket

    fun invalidate() {
        current = null
    }
}

/**
 * A sequential batch. Only decode enters the bounded worker dispatcher.
 * Ownership and cancellation are checked on the caller dispatcher before and
 * after native decode (which itself may take time to notice cancellation).
 */
internal suspend fun <Q, R : Any> decodePendingThumbnailBatch(
    requests: List<Q>,
    worker: CoroutineDispatcher,
    isCurrent: () -> Boolean,
    decode: (Q) -> R?,
    onDecoded: (Q, R?) -> Unit,
    onDiscard: (R) -> Unit,
) {
    for (request in requests) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val result = withContext(worker) { decode(request) }
        if (!currentCoroutineContext().isActive || !isCurrent()) {
            result?.let(onDiscard)
            currentCoroutineContext().ensureActive()
            return
        }
        onDecoded(request, result)
    }
}
