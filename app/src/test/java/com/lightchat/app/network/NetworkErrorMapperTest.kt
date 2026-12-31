package com.lightchat.app.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class NetworkErrorMapperTest {

    private val key = "sk-test-secret-123456"

    @Test
    fun httpStatusesMapToExpectedKindsAndRetryability() {
        val cases = listOf(
            401 to ChatErrorKind.AUTH,
            403 to ChatErrorKind.FORBIDDEN,
            404 to ChatErrorKind.NOT_FOUND,
            429 to ChatErrorKind.RATE_LIMIT,
            500 to ChatErrorKind.SERVER,
            503 to ChatErrorKind.SERVER,
            400 to ChatErrorKind.INVALID_REQUEST,
        )
        for ((status, kind) in cases) {
            val failure = NetworkErrorMapper.mapHttp(
                status,
                """{"error":{"message":"failure $status"}}""",
                listOf(key),
            )
            assertEquals("status $status kind", kind, failure.kind)
            assertEquals("status $status code", status, failure.httpCode)
            assertEquals("failure $status", failure.detail)
            assertEquals(
                "status $status retryable",
                kind == ChatErrorKind.RATE_LIMIT || kind == ChatErrorKind.SERVER,
                failure.retryable,
            )
        }
    }

    @Test
    fun contextLengthRejectionsAreClassified() {
        val contextFailure = NetworkErrorMapper.mapHttp(
            400,
            """{"error":{"message":"This model's maximum context length is 8192 tokens","code":"context_length_exceeded"}}""",
            emptyList(),
        )
        assertEquals(ChatErrorKind.CONTEXT_LENGTH, contextFailure.kind)
        assertFalse(contextFailure.retryable)

        assertEquals(
            ChatErrorKind.CONTEXT_LENGTH,
            NetworkErrorMapper.mapHttp(413, "prompt is too long", emptyList()).kind,
        )
        assertEquals(
            ChatErrorKind.CONTEXT_LENGTH,
            NetworkErrorMapper.mapHttp(422, "too many tokens", emptyList()).kind,
        )
        assertEquals(
            ChatErrorKind.INVALID_REQUEST,
            NetworkErrorMapper.mapHttp(422, "unprocessable", emptyList()).kind,
        )
    }

    @Test
    fun serverDetailsAreRedactedAndBounded() {
        val body = """{"error":{"message":"Incorrect API key provided: $key (Bearer leaked-token-abc). ${"x".repeat(3000)}"}}"""
        val failure = NetworkErrorMapper.mapHttp(401, body, listOf(key))
        val detail = failure.detail.orEmpty()
        assertFalse(detail.contains(key))
        assertFalse(detail.contains("leaked-token-abc"))
        assertTrue(detail.contains("[redacted]"))
        assertTrue(detail.length <= NetworkErrorMapper.DETAIL_MAX_CHARS + 1)
        assertTrue(detail.endsWith("…"))
        assertFalse(failure.message.orEmpty().contains(key))
    }

    @Test
    fun controlCharactersAndWhitespaceAreCollapsed() {
        assertEquals(
            "line1 line2 line3 line4",
            NetworkErrorMapper.sanitizeDetail("line1\nline2\t\u0000line3  \r\n  line4", emptyList()),
        )
        assertNull(NetworkErrorMapper.sanitizeDetail("   \n\t ", emptyList()))
        assertNull(NetworkErrorMapper.sanitizeDetail(null, emptyList()))
    }

    @Test
    fun shortSecretsAreIgnoredButApiKeyPrefixesAreAlwaysRedacted() {
        assertEquals("code is ab", NetworkErrorMapper.sanitizeDetail("code is ab", listOf("a")))
        assertEquals("oops [redacted]", NetworkErrorMapper.sanitizeDetail("oops sk-abcd1234", emptyList()))
    }

    @Test
    fun plainTextAndJsonErrorBodiesAreExtracted() {
        assertEquals("Bad Gateway", NetworkErrorMapper.extractErrorMessage("Bad Gateway"))
        assertEquals("boom", NetworkErrorMapper.extractErrorMessage("""{"error":"boom"}"""))
        assertEquals("bad field", NetworkErrorMapper.extractErrorMessage("""{"detail":"bad field"}"""))
        assertEquals("top", NetworkErrorMapper.extractErrorMessage("""{"message":"top"}"""))
        assertEquals(
            "insufficient_quota",
            NetworkErrorMapper.extractErrorMessage("""{"error":{"code":"insufficient_quota"}}"""),
        )
        assertEquals(
            "insufficient_quota",
            NetworkErrorMapper.mapHttp(429, """{"error":{"code":"insufficient_quota"}}""", emptyList()).detail,
        )
        assertNull(NetworkErrorMapper.extractErrorMessage("   "))
        assertNull(NetworkErrorMapper.extractErrorMessage(null))

        val fallback = NetworkErrorMapper.mapHttp(503, "  ", emptyList())
        assertEquals(ChatErrorKind.SERVER, fallback.kind)
        assertTrue(fallback.detail.orEmpty().isNotBlank())
    }

    @Test
    fun timeoutsMapToTimeoutAndAreRetryable() {
        val socket = NetworkErrorMapper.mapThrowable(SocketTimeoutException("read timed out"), listOf(key))
        assertEquals(ChatErrorKind.TIMEOUT, socket.kind)
        assertTrue(socket.retryable)

        // Whole-call timeout from OkHttp's RealCall.
        val call = NetworkErrorMapper.mapThrowable(InterruptedIOException("timeout"), emptyList())
        assertEquals(ChatErrorKind.TIMEOUT, call.kind)
        assertTrue(call.retryable)

        val http408 = NetworkErrorMapper.mapHttp(408, "timeout", emptyList())
        assertEquals(ChatErrorKind.TIMEOUT, http408.kind)
        assertTrue(http408.retryable)
    }

    @Test
    fun transportFailuresMapToNetworkAndNeverLeakSecrets() {
        val unknownHost = NetworkErrorMapper.mapThrowable(UnknownHostException("api.example.com $key"), listOf(key))
        assertEquals(ChatErrorKind.NETWORK, unknownHost.kind)
        assertTrue(unknownHost.retryable)
        assertFalse(unknownHost.message.orEmpty().contains(key))

        val ssl = NetworkErrorMapper.mapThrowable(SSLHandshakeException("handshake failed with $key"), listOf(key))
        assertEquals(ChatErrorKind.NETWORK, ssl.kind)
        assertFalse(ssl.retryable)
        assertFalse(ssl.detail.orEmpty().contains(key))

        val sslGeneric = NetworkErrorMapper.mapThrowable(SSLException("bad record"), emptyList())
        assertEquals(ChatErrorKind.NETWORK, sslGeneric.kind)
        assertFalse(sslGeneric.retryable)

        val io = NetworkErrorMapper.mapThrowable(IOException("connection reset"), emptyList())
        assertEquals(ChatErrorKind.NETWORK, io.kind)
        assertTrue(io.retryable)

        val other = NetworkErrorMapper.mapThrowable(IllegalStateException("unexpected"), emptyList())
        assertEquals(ChatErrorKind.UNKNOWN, other.kind)
        assertFalse(other.retryable)
    }

    @Test
    fun streamErrorObjectsAreClassifiedAndSanitized() {
        fun error(json: String): ChatEvent.Error {
            val parsed = NetworkErrorMapper.streamErrorFrom(Json.parseToJsonElement(json) as JsonObject, listOf(key))
            assertNotNull(parsed)
            return parsed!!
        }

        val auth = error(
            """{"error":{"message":"Incorrect API key provided: $key","type":"authentication_error","code":"invalid_api_key"}}"""
        )
        assertEquals(ChatErrorKind.AUTH, auth.kind)
        assertFalse(auth.retryable)
        assertFalse(auth.detail.orEmpty().contains(key))
        assertTrue(auth.detail.orEmpty().contains("[redacted]"))

        val rate = error("""{"error":{"message":"Rate limit reached","type":"rate_limit_error"}}""")
        assertEquals(ChatErrorKind.RATE_LIMIT, rate.kind)
        assertTrue(rate.retryable)

        val quota = error("""{"error":{"message":"You exceeded your current quota","type":"insufficient_quota"}}""")
        assertEquals(ChatErrorKind.RATE_LIMIT, quota.kind)
        assertFalse(quota.retryable)

        val context = error(
            """{"error":{"message":"This model's maximum context length is 8192 tokens","code":"context_length_exceeded"}}"""
        )
        assertEquals(ChatErrorKind.CONTEXT_LENGTH, context.kind)
        assertFalse(context.retryable)

        val server = error("""{"error":{"message":"The server had an error","type":"server_error"}}""")
        assertEquals(ChatErrorKind.SERVER, server.kind)
        assertTrue(server.retryable)

        val model = error("""{"error":{"message":"No such model","code":"model_not_found"}}""")
        assertEquals(ChatErrorKind.NOT_FOUND, model.kind)
        assertFalse(model.retryable)

        val plain = error("""{"error":"something broke"}""")
        assertEquals(ChatErrorKind.UNKNOWN, plain.kind)
        assertEquals("something broke", plain.detail)
        assertFalse(plain.retryable)

        assertNull(
            NetworkErrorMapper.streamErrorFrom(
                Json.parseToJsonElement("""{"choices":[]}""") as JsonObject,
                emptyList(),
            )
        )
        assertNull(
            NetworkErrorMapper.streamErrorFrom(
                Json.parseToJsonElement("""{"error":null}""") as JsonObject,
                emptyList(),
            )
        )
    }
}
