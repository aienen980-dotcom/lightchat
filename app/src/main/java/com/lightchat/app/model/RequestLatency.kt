package com.lightchat.app.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
enum class LatencyAttemptKind { INITIAL, MODEL_CONTINUATION, SEARCH_FOLLOWUP, TOOL_FALLBACK, USAGE_COMPATIBILITY }

/** Numeric timings only. No URL, request/response body, model prompt or credential. All
 * response/event times are relative to this actual OkHttp Call's callStart, not the turn. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LatencyAttempt(
    val kind: LatencyAttemptKind,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val callAtMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val serializeMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val enqueueAfterSerializeMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val dnsMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val connectMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val tlsMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requestBodyMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val responseHeadersMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val firstDataMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val firstReasoningMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val firstAnswerMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val statusCode: Int? = null,
) {
    internal fun valid(): Boolean = callAtMs != null && listOfNotNull(callAtMs, serializeMs, enqueueAfterSerializeMs,
        dnsMs, connectMs, tlsMs, requestBodyMs, responseHeadersMs, firstDataMs,
        firstReasoningMs, firstAnswerMs).none { it < 0L } &&
        (statusCode == null || statusCode in 100..599) &&
        ordered(responseHeadersMs, firstDataMs) && ordered(firstDataMs, firstReasoningMs) &&
        ordered(firstDataMs, firstAnswerMs)

    private fun ordered(earlier: Long?, later: Long?): Boolean =
        earlier == null || later == null || earlier <= later
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RequestLatency(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val prepareMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val queueMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requestPrepareMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fitMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val turnFirstReasoningMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val turnFirstAnswerMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val reasoningBindMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val reasoningDrawMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val answerBindMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val answerDrawMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val attempts: List<LatencyAttempt> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val omittedAttempts: Int = 0,
) {
    fun hasMeasurement(): Boolean = prepareMs != null || queueMs != null || requestPrepareMs != null ||
        fitMs != null || turnFirstReasoningMs != null || turnFirstAnswerMs != null ||
        reasoningBindMs != null || reasoningDrawMs != null || answerBindMs != null ||
        answerDrawMs != null || attempts.isNotEmpty() || omittedAttempts > 0

    fun valid(): Boolean = hasMeasurement() && attempts.size <= MAX_ATTEMPTS && omittedAttempts >= 0 &&
        attempts.all { it.valid() } && listOfNotNull(prepareMs, queueMs, requestPrepareMs,
            fitMs, turnFirstReasoningMs, turnFirstAnswerMs, reasoningBindMs, reasoningDrawMs,
            answerBindMs, answerDrawMs).none { it < 0L }

    companion object { const val MAX_ATTEMPTS = 12 }
}
