package com.lightchat.app.ui.chat

/** Main-thread, per-run append buffer. An immutable snapshot is shared by
 * presentation and persistence, but never reused after a mutation. */
internal class StreamTextBuffer(private val trackPlain: Boolean = false) {
    private val builder = StringBuilder()
    private var cached = ""
    private var changed = false
    // ReasoningSanitizer.parse only starts interpreting tags at '<'. Once
    // any marker or non-append operation occurs, stay conservative for this
    // buffer's entire lifetime. No full reasoning re-scan.
    private var plain = trackPlain

    val length: Int get() = builder.length
    val plainLength: Int? get() = if (plain) builder.length else null

    fun append(text: String) {
        if (text.isEmpty()) return
        builder.append(text)
        cached = ""
        changed = true
        if (plain && '<' in text) plain = false
    }

    fun setLength(length: Int) {
        builder.setLength(length)
        cached = ""
        changed = builder.isNotEmpty()
        plain = false
    }

    fun substring(start: Int): String = builder.substring(start)
    fun isEmpty(): Boolean = builder.isEmpty()
    fun isNotEmpty(): Boolean = builder.isNotEmpty()

    override fun toString(): String {
        if (changed) {
            cached = builder.toString()
            changed = false
        }
        return cached
    }
}

internal data class StreamWorkDecision(
    val publish: Boolean,
    val checkpoint: Boolean,
    /** Null means no pending work. Zero means take due actions then re-evaluate. */
    val delayMs: Long?,
)

/** Main-thread per-run coalescer, with independent monotonic due times.
 * There is at most one checkpoint in flight, and no queue of old snapshots. */
internal class StreamWorkCadence {
    private var closed = false
    private var publicationPending = false
    private var checkpointPending = false
    private var forceCheckpoint = false
    private var latestRevision = 0L
    private var savedRevision = 0L
    private var writingRevision: Long? = null
    private var failedRevision: Long? = null
    private var lastPublishedAt: Long? = null
    private var lastCheckpointAt: Long? = null

    fun markBodyChanged(durable: Boolean) {
        if (closed) return
        publicationPending = true
        if (durable) {
            latestRevision++
            checkpointPending = true
        }
    }

    fun markPresentationChanged() {
        if (!closed) publicationPending = true
    }

    /** Explicit lifecycle flush of latest dirty durable text; never duplicate
     * a snapshot already in flight or acknowledged. */
    fun requestCheckpointNow() {
        if (!closed && latestRevision > savedRevision && writingRevision != latestRevision) {
            checkpointPending = true
            forceCheckpoint = true
        }
    }

    fun next(nowMs: Long, visible: Boolean, writerActive: Boolean, characters: Long): StreamWorkDecision {
        if (closed) return StreamWorkDecision(false, false, null)
        // Direct navigation/foreground publishes the selected owner's latest
        // snapshot. Hidden streams don't invalidate the visible list.
        if (!visible) publicationPending = false
        val ticking = writerActive || writingRevision != null
        val uiWait = if (publicationPending) remaining(nowMs,lastPublishedAt,publishInterval(characters)) else null
        val dbWait = if (checkpointPending && !ticking) {
            if (forceCheckpoint) 0L else remaining(nowMs,lastCheckpointAt,checkpointInterval(characters))
        } else null
        val publish = uiWait == 0L
        val checkpoint = dbWait == 0L
        if (publish || checkpoint) return StreamWorkDecision(publish,checkpoint,0L)
        val wait = listOfNotNull(uiWait,dbWait,if (checkpointPending && ticking) TICK_MS else null).minOrNull()
        // Keep wake-up bounded for newly arriving deltas/explicit STOP flush
        // even when the next large-body checkpoint is farther away.
        return StreamWorkDecision(false,false,wait?.coerceAtMost(TICK_MS))
    }

    fun published(nowMs: Long) {
        if (closed) return
        publicationPending = false
        lastPublishedAt = nowMs
    }

    fun beginCheckpoint(nowMs: Long): Long? {
        if (closed || !checkpointPending || writingRevision != null) return null
        checkpointPending = false
        forceCheckpoint = false
        lastCheckpointAt = nowMs
        return latestRevision.also { writingRevision = it }
    }

    fun checkpointCompleted(revision: Long, success: Boolean) {
        if (writingRevision != revision) return
        writingRevision = null
        if (closed) return
        if (success) {
            savedRevision = maxOf(savedRevision, revision)
            if (failedRevision == revision) failedRevision = null
        }
        if (latestRevision > revision) {
            checkpointPending = true
        } else if (!success && failedRevision != revision) {
            // One throttled retry for this unchanged body. A continuing
            // failure never spins; the next mutation or explicit lifecycle
            // checkpoint can retry; terminal always writes the exact latest.
            failedRevision = revision
            checkpointPending = true
        }
    }

    fun close() {
        closed = true
        publicationPending = false
        checkpointPending = false
        forceCheckpoint = false
    }

    private fun remaining(now: Long, previous: Long?, interval: Long): Long =
        if (previous == null) 0L else (interval - (now - previous).coerceAtLeast(0L)).coerceAtLeast(0L)

    private fun publishInterval(characters: Long): Long = when {
        characters >= 512L * 1024 -> 128L
        characters >= 128L * 1024 -> 80L
        characters >= 32L * 1024 -> 64L
        else -> TICK_MS
    }

    private fun checkpointInterval(characters: Long): Long = when {
        characters >= 512L * 1024 -> 2_000L
        characters >= 128L * 1024 -> 1_000L
        characters >= 32L * 1024 -> 500L
        else -> 250L
    }

    private companion object {
        const val TICK_MS = 32L
    }
}
