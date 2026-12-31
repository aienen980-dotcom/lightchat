package com.lightchat.app.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlin.coroutines.EmptyCoroutineContext
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

/** Bounded pending events; the socket callback waits for a slow collector
 * rather than dropping real output or building an unbounded RAM queue. */
internal const val MODEL_STREAM_EVENT_BUFFER = 32

/**
 * Bounded lossless delivery from the actual socket callback. Ordinary
 * trySendBlocking uses an independent blocking coroutine when the queue is
 * full. Cancel that waiting send with the producer's real Job and an explicit
 * teardown signal, rather than waiting for a graceful channel close to drain.
 * Normal terminal close never clears already accepted queued events.
 */
internal class ModelStreamDelivery(private val producer: ProducerScope<ChatEvent>) {
    private val parentJob = producer.coroutineContext[Job]
    private val stopped = CompletableDeferred<Unit>()

    fun send(event: ChatEvent): Boolean {
        if (stopped.isCompleted || parentJob?.isActive == false) return false
        val fast = producer.trySend(event)
        if (fast.isSuccess) return true
        if (fast.isClosed) return false

        // This slow path is used by the network callback, never the
        // RequestStarted event inside owner/privacy admission locks.
        return try {
            runBlocking(parentJob ?: EmptyCoroutineContext) {
                select<Boolean> {
                    stopped.onAwait { false }
                    producer.channel.onSend(event) { true }
                }
            }
        } catch (_: CancellationException) {
            false
        } catch (_: ClosedSendChannelException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            if (stopped.isCompleted || parentJob?.isActive == false) false else throw failure
        }
    }

    fun stopWaiting() {
        stopped.complete(Unit)
    }
}

/** Safety bound on one raw UTF-8 SSE event (including its framing), not on
 * the model's total answer or token budget. */
internal const val MAX_MODEL_SSE_EVENT_BYTES = 512 * 1024
internal const val MODEL_STREAM_FRAME_LIMIT_DETAIL = "A streamed model event exceeded the safe receive limit."

private class ModelStreamFrameLimitException : IOException(MODEL_STREAM_FRAME_LIMIT_DETAIL)

internal fun isModelStreamFrameLimitFailure(failure: Throwable?): Boolean {
    var current = failure
    repeat(8) {
        if (current is ModelStreamFrameLimitException) return true
        current = current?.cause ?: return false
    }
    return false
}

internal fun modelStreamFrameLimitError(): ChatEvent.Error = ChatEvent.Error(
    kind = ChatErrorKind.UNKNOWN, detail = MODEL_STREAM_FRAME_LIMIT_DETAIL,
    retryable = false, interrupted = true,
)

/** EventSource can expose a stripped, unreadable successful SSE body in its
 * callbacks. The real source is owned by OkHttp; cleanup must never throw
 * from a callback or prevent the terminal event from reaching the collector. */
internal fun closeModelStreamFailureResponse(response: Response?) {
    runCatching { response?.close() }
}

/**
 * Limit raw SSE before OkHttp's EventSource accumulates and materializes a
 * giant multi-line event. Application interceptors see the decoded response
 * body (including transparent HTTP compression). Non-SSE JSON compatibility
 * fallback / HTTP errors are unchanged.
 */
internal object ModelStreamIngressInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body ?: return response
        val type = body.contentType()
        if (!response.isSuccessful || type?.type != "text" || type.subtype != "event-stream") return response
        return response.newBuilder().body(object : ResponseBody() {
            private val limitedSource = SseFrameLimitedSource(body.source()).buffer()
            override fun contentType(): MediaType? = body.contentType()
            override fun contentLength(): Long = body.contentLength()
            override fun source(): BufferedSource = limitedSource
        }).build()
    }
}

/**
 * Scan bounded reads without copying or reconstructing SSE lines. Support
 * LF, CRLF and CR across read boundaries. Blank lines reset the event
 * accumulator; comment-only keepalives outside a pending event cannot
 * accumulate indefinitely. All original bytes pass through unchanged.
 */
private class SseFrameLimitedSource(delegate: BufferedSource) : ForwardingSource(delegate) {
    private var eventBytes = 0
    private var lineHasBytes = false
    private var commentLine = false
    private var hasEventField = false
    private var previousCarriageReturn = false

    override fun read(sink: Buffer, byteCount: Long): Long {
        val before = sink.size
        val count = super.read(sink, minOf(byteCount, 8192L))
        if (count <= 0L) return count
        var offset = 0L
        while (offset < count) {
            inspect(sink[before + offset].toInt() and 0xff)
            offset++
        }
        return count
    }

    private fun countByte() {
        eventBytes++
        if (eventBytes > MAX_MODEL_SSE_EVENT_BYTES) throw ModelStreamFrameLimitException()
    }

    private fun inspect(byte: Int) {
        if (previousCarriageReturn) {
            previousCarriageReturn = false
            if (byte == 10) {
                // The LF is part of the preceding CRLF, not another empty
                // SSE line. Count it only if that event is still pending.
                if (eventBytes > 0) countByte()
                return
            }
        }
        countByte()
        if (byte == 10 || byte == 13) {
            if (!lineHasBytes) {
                eventBytes = 0
                hasEventField = false
            } else if (commentLine && !hasEventField) {
                eventBytes = 0
            }
            lineHasBytes = false
            commentLine = false
            previousCarriageReturn = (byte == 13)
        } else if (!lineHasBytes) {
            lineHasBytes = true
            commentLine = byte == 58 // ':'
            if (!commentLine) hasEventField = true
        }
    }
}
