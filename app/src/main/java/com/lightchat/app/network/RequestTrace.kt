package com.lightchat.app.network

import com.lightchat.app.model.LatencyAttempt
import com.lightchat.app.model.LatencyAttemptKind
import com.lightchat.app.model.RequestLatency
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.lang.ref.WeakReference
import okhttp3.Response
import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.math.roundToLong

/**
 * One turn owns at most a bounded set of actual model HTTP attempts. Providers
 * use a fresh child before serializing every body (including usage retry);
 * only callStart registers an attempt, never a local validation/dispatch pause.
 * Bare listeners are retained for direct tests/legacy callers.
 */
class RequestTrace private constructor(
    private val parent: RequestTrace?,
    private val kind: LatencyAttemptKind,
    val startNanos: Long,
) {
    constructor() : this(null, LatencyAttemptKind.INITIAL, System.nanoTime())
    constructor(actionNanos: Long) : this(null, LatencyAttemptKind.INITIAL, actionNanos)

    private val lock = Any()
    private val attempts = ArrayList<RequestTrace>()
    private var omittedAttempts = 0
    private var nextKind = LatencyAttemptKind.INITIAL
    private var firstCall: WeakReference<Call>? = null
    private var calledAt: Long? = null
    private var serializedAt: Long? = null
    private var enqueuedAt: Long? = null
    @Volatile private var firstDataAt: Long? = null
    @Volatile private var firstReasoningAt: Long? = null
    @Volatile private var firstAnswerAt: Long? = null
    private var statusCode: Int? = null
    private var preparedAt: Long? = null
    private var readyAt: Long? = null
    private var extraQueueMs: Long? = null
    private var requestPrepareMs: Long? = null
    private var fitMs: Long? = null
    private var reasoningBindMs: Long? = null
    private var reasoningDrawMs: Long? = null
    private var answerBindMs: Long? = null
    private var answerDrawMs: Long? = null

    private var dnsStartedAt = UNSET_NANOS
    private var dnsDoneMs: Long? = null
    private var connectStartedAt = UNSET_NANOS
    private var connectDoneMs: Long? = null
    private var tlsStartedAt = UNSET_NANOS
    private var tlsDoneMs: Long? = null
    private var bodyStartedAt = UNSET_NANOS
    private var bodyDoneMs: Long? = null
    private var responseHeadersDoneMs: Long? = null
    private var responseCaptured = false
    private var responseIdPrefix: String? = null
    private var upstreamMs: Long? = null
    private var bodyResponseIdPrefix: String? = null

    data class Snapshot(
        val dnsMs: Long? = null,
        val connectMs: Long? = null,
        val tlsMs: Long? = null,
        val requestBodyMs: Long? = null,
        val responseHeadersMs: Long? = null,
        val responseIdPrefix: String? = null,
        val upstreamMs: Long? = null,
        val firstDataMs: Long? = null,
        val firstReasoningMs: Long? = null,
        val firstAnswerMs: Long? = null,
    )

    fun forAttempt(compatibilityRetry: Boolean = false): RequestTrace {
        val next = if (compatibilityRetry) LatencyAttemptKind.USAGE_COMPATIBILITY else synchronized(lock) {
            if (attempts.isNotEmpty() && nextKind == LatencyAttemptKind.INITIAL)
                LatencyAttemptKind.MODEL_CONTINUATION else nextKind
        }
        return RequestTrace(this, next, System.nanoTime())
    }

    fun nextAttempt(kind: LatencyAttemptKind) { synchronized(lock) { nextKind = kind } }

    private fun registerAttempt(child: RequestTrace) = synchronized(lock) {
        if (attempts.size < RequestLatency.MAX_ATTEMPTS) attempts.add(child) else omittedAttempts++
    }

    fun noteSerialized() { synchronized(lock) { serializedAt = System.nanoTime() } }
    fun noteEnqueue() { synchronized(lock) { enqueuedAt = System.nanoTime() } }
    fun noteData() {
        if (firstDataAt == null) synchronized(lock) { if (firstDataAt == null) firstDataAt = System.nanoTime() }
    }
    fun noteEvent(event: ChatEvent) {
        // The vast majority of token callbacks need no monitor or clock read.
        when (event) {
            is ChatEvent.ReasoningDelta -> if (event.text.isNotEmpty() && firstReasoningAt == null) synchronized(lock) {
                if (firstReasoningAt == null) firstReasoningAt = System.nanoTime()
            }
            is ChatEvent.TextDelta -> if (event.text.isNotEmpty() && firstAnswerAt == null) synchronized(lock) {
                if (firstAnswerAt == null) firstAnswerAt = System.nanoTime()
            }
            else -> Unit
        }
    }

    fun markPrepared() { synchronized(lock) { if (preparedAt == null) preparedAt = System.nanoTime() } }
    fun markReady() { synchronized(lock) { if (readyAt == null) readyAt = System.nanoTime() } }
    fun addQueueWait(nanos: Long) { synchronized(lock) {
        extraQueueMs = (extraQueueMs ?: 0L) + nanos.coerceAtLeast(0L) / 1_000_000L
    } }
    fun recordRequestPrepare(nanos: Long) { synchronized(lock) { requestPrepareMs = nanos.coerceAtLeast(0L) / 1_000_000L } }
    fun addFit(nanos: Long) { synchronized(lock) {
        fitMs = (fitMs ?: 0L) + nanos.coerceAtLeast(0L) / 1_000_000L
    } }

    private fun firstEvent(answer: Boolean): Long? = synchronized(lock) {
        if (answer) firstAnswerAt else firstReasoningAt
    }
    private fun turnEvent(children: List<RequestTrace>, answer: Boolean): Long? =
        children.firstNotNullOfOrNull { it.firstEvent(answer) } ?: firstEvent(answer)

    fun notePresentation(answer: Boolean, drawn: Boolean) {
        val now = System.nanoTime()
        val children = synchronized(lock) { attempts.toList() }
        val first = turnEvent(children, answer) ?: return
        val elapsed = between(first, now) ?: return
        synchronized(lock) {
            if (answer) {
                if (drawn) { if (answerDrawMs == null) answerDrawMs = elapsed }
                else if (answerBindMs == null) answerBindMs = elapsed
            } else {
                if (drawn) { if (reasoningDrawMs == null) reasoningDrawMs = elapsed }
                else if (reasoningBindMs == null) reasoningBindMs = elapsed
            }
        }
    }

    data class Report(val legacy: Snapshot, val details: RequestLatency)

    /** Use the same frozen list for both the single-value compatibility view
     * and detailed timings, even when a retry is beginning concurrently. */
    fun diagnostics(): RequestLatency = report().details

    fun report(): Report {
        val children: List<RequestTrace>
        val local = synchronized(lock) {
            children = attempts.toList()
            val queue = between(preparedAt, readyAt)
            RequestLatency(
                prepareMs = between(startNanos, preparedAt),
                queueMs = if (queue == null && extraQueueMs == null) null else (queue ?: 0L) + (extraQueueMs ?: 0L),
                requestPrepareMs = requestPrepareMs, fitMs = fitMs,
                reasoningBindMs = reasoningBindMs, reasoningDrawMs = reasoningDrawMs,
                answerBindMs = answerBindMs, answerDrawMs = answerDrawMs,
                omittedAttempts = omittedAttempts,
            )
        }
        val observed = children.map { it.observeAttempt(startNanos) }
        val details = local.copy(
            turnFirstReasoningMs = between(startNanos,
                observed.firstNotNullOfOrNull { it.firstReasoningAt } ?: firstEvent(false)),
            turnFirstAnswerMs = between(startNanos,
                observed.firstNotNullOfOrNull { it.firstAnswerAt } ?: firstEvent(true)),
            attempts = observed.map { it.attempt },
        )
        val legacy = if (local.omittedAttempts > 0) Snapshot()
            else observed.lastOrNull()?.legacy ?: ownSnapshot()
        return Report(legacy, details)
    }

    private data class ObservedAttempt(
        val attempt: LatencyAttempt,
        val legacy: Snapshot,
        val firstReasoningAt: Long?,
        val firstAnswerAt: Long?,
    )

    private fun observeAttempt(turnStartedAt: Long): ObservedAttempt = synchronized(lock) {
        ObservedAttempt(attemptSnapshot(turnStartedAt), ownSnapshot(), firstReasoningAt, firstAnswerAt)
    }

    private fun attemptSnapshot(turnStartedAt: Long): LatencyAttempt = synchronized(lock) {
        LatencyAttempt(kind = kind, callAtMs = between(turnStartedAt, calledAt),
            serializeMs = between(startNanos, serializedAt),
            enqueueAfterSerializeMs = between(serializedAt, enqueuedAt),
            dnsMs = dnsDoneMs, connectMs = connectDoneMs, tlsMs = tlsDoneMs,
            requestBodyMs = bodyDoneMs, responseHeadersMs = responseHeadersDoneMs,
            firstDataMs = between(calledAt, firstDataAt), firstReasoningMs = between(calledAt, firstReasoningAt),
            firstAnswerMs = between(calledAt, firstAnswerAt), statusCode = statusCode)
    }

    private fun between(from: Long?, to: Long?): Long? =
        if (from == null || to == null || to < from) null else (to - from) / 1_000_000L

    fun listener(): EventListener = object : EventListener() {
        override fun callStart(call: Call) {
            val first = synchronized(lock) {
                if (calledAt != null) false else {
                    firstCall = WeakReference(call)
                    calledAt = System.nanoTime()
                    true
                }
            }
            if (first) parent?.registerAttempt(this@RequestTrace)
        }

        override fun dnsStart(call: Call, domainName: String) {
            synchronized(lock) {
                if (!isFirst(call) || dnsStartedAt != UNSET_NANOS) return
                dnsStartedAt = System.nanoTime()
            }
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) {
            synchronized(lock) {
                if (!isFirst(call) || dnsStartedAt == UNSET_NANOS || dnsDoneMs != null) return
                dnsDoneMs = elapsedSince(dnsStartedAt)
            }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            synchronized(lock) {
                if (!isFirst(call) || connectStartedAt != UNSET_NANOS) return
                connectStartedAt = System.nanoTime()
            }
        }

        override fun secureConnectStart(call: Call) {
            synchronized(lock) {
                if (!isFirst(call)) return
                tlsStartedAt = System.nanoTime()
                // TCP connect ends where the TLS handshake begins.
                if (connectDoneMs == null && connectStartedAt != UNSET_NANOS) {
                    connectDoneMs = elapsedSince(connectStartedAt)
                }
            }
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            synchronized(lock) {
                if (!isFirst(call) || tlsStartedAt == UNSET_NANOS || tlsDoneMs != null) return
                tlsDoneMs = elapsedSince(tlsStartedAt)
            }
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
        ) {
            synchronized(lock) {
                if (!isFirst(call) || connectStartedAt == UNSET_NANOS) return
                if (connectDoneMs == null) connectDoneMs = elapsedSince(connectStartedAt)
            }
        }

        override fun requestBodyStart(call: Call) {
            synchronized(lock) {
                if (!isFirst(call) || bodyStartedAt != UNSET_NANOS) return
                bodyStartedAt = System.nanoTime()
            }
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            synchronized(lock) {
                if (!isFirst(call) || bodyStartedAt == UNSET_NANOS || bodyDoneMs != null) return
                bodyDoneMs = elapsedSince(bodyStartedAt)
            }
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            synchronized(lock) {
                if (!isFirst(call) || response.code in 100..199) return
                if (responseHeadersDoneMs == null) responseHeadersDoneMs = between(calledAt, System.nanoTime())
                statusCode = response.code
                captureResponseLocked(response)
            }
        }
    }

    /**
     * Captures headers from the first HTTP response seen for this request. Later responses
     * (for example a retry) are ignored; a second call with an already-captured response
     * is a no-op.
     */
    fun noteResponse(response: Response?) {
        synchronized(lock) {
            captureResponseLocked(response)
        }
    }

    /**
     * Captures the response/request id parsed from a stream event when no response header
     * supplied one. Only the first nonblank id is kept.
     */
    fun noteResponseId(rawId: String?) {
        val cleaned = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            if (responseIdPrefix != null || bodyResponseIdPrefix != null) return
            bodyResponseIdPrefix = cleaned.take(RESPONSE_ID_PREFIX_LENGTH)
        }
    }

    /** The legacy single-value panel consistently uses the last actual model attempt;
     * direct single-call listeners retain their original first-call behavior. */
    fun snapshot(): Snapshot {
        val latest = synchronized(lock) {
            if (omittedAttempts > 0) return Snapshot()
            attempts.lastOrNull()
        }
        return latest?.ownSnapshot() ?: ownSnapshot()
    }

    private fun ownSnapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            dnsMs = dnsDoneMs,
            connectMs = connectDoneMs,
            tlsMs = tlsDoneMs,
            requestBodyMs = bodyDoneMs,
            responseHeadersMs = responseHeadersDoneMs,
            responseIdPrefix = responseIdPrefix ?: bodyResponseIdPrefix,
            upstreamMs = upstreamMs,
            firstDataMs = between(calledAt, firstDataAt),
            firstReasoningMs = between(calledAt, firstReasoningAt),
            firstAnswerMs = between(calledAt, firstAnswerAt),
        )
    }

    private fun captureResponseLocked(response: Response?) {
        if (response == null || responseCaptured) return
        responseCaptured = true
        responseIdPrefix = responseIdPrefixFrom(response)
        upstreamMs = upstreamMsFrom(response)
    }

    private fun responseIdPrefixFrom(response: Response): String? {
        for (name in RESPONSE_ID_HEADERS) {
            val value = response.header(name)?.trim()
            if (!value.isNullOrEmpty()) return value.take(RESPONSE_ID_PREFIX_LENGTH)
        }
        return null
    }

    private fun upstreamMsFrom(response: Response): Long? {
        var max: Long? = null
        for (header in response.headers("Server-Timing")) {
            for (match in SERVER_TIMING_DUR.findAll(header)) {
                val value = match.groupValues[1].toDoubleOrNull()
                    ?.roundToLong()
                    ?.coerceAtLeast(0L)
                    ?: continue
                val current = max
                if (current == null || value > current) max = value
            }
        }
        max?.let { return it }
        for (name in UPSTREAM_MS_HEADERS) {
            val raw = response.header(name) ?: continue
            parseHeaderMs(raw)?.let { return it }
        }
        return null
    }

    private fun parseHeaderMs(raw: String): Long? {
        val trimmed = raw.trim()
        trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        val match = NUMBER.find(trimmed) ?: return null
        return match.groupValues[1].toDoubleOrNull()
            ?.roundToLong()
            ?.coerceAtLeast(0L)
    }

    private fun isFirst(call: Call): Boolean = firstCall?.get() === call

    private fun elapsedSince(nanos: Long): Long =
        ((System.nanoTime() - nanos) / 1_000_000L).coerceAtLeast(0L)

    private companion object {
        const val UNSET_NANOS = -1L
        const val RESPONSE_ID_PREFIX_LENGTH = 8
        val RESPONSE_ID_HEADERS = listOf(
            "x-request-id",
            "request-id",
            "openai-request-id",
            "x-amzn-requestid",
        )
        val UPSTREAM_MS_HEADERS = listOf(
            "x-envoy-upstream-service-time",
            "openai-processing-ms",
            "x-processing-ms",
        )
        val SERVER_TIMING_DUR = Regex(
            pattern = """dur\s*=\s*([0-9]+(?:\.[0-9]+)?)""",
            option = RegexOption.IGNORE_CASE,
        )
        val NUMBER = Regex("""[0-9]+(?:\.[0-9]+)?""")
    }
}

/** Attaches [trace] (when present) to a derived OkHttp client without touching [this]. */
fun OkHttpClient.withRequestTrace(trace: RequestTrace?): OkHttpClient =
    if (trace == null) this else newBuilder().eventListener(trace.listener()).build()
