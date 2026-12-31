package com.lightchat.app.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLException

/**
 * Translates transport failures, HTTP responses and SSE error objects into [ChatErrorKind].
 * Server-provided details are redacted (API key / bearer tokens) and truncated before they can
 * reach a [ChatEvent.Error], a [ModelClientException] or the UI.
 */
internal object NetworkErrorMapper {
    const val MAX_ERROR_BODY_BYTES: Long = 16_384L
    const val DETAIL_MAX_CHARS: Int = 800
    private const val REDACTED = "[redacted]"

    private val BEARER_PATTERN = Regex("(?i)\\bBearer\\s+\\S+")
    private val API_KEY_PREFIX_PATTERN = Regex("\\bsk-[A-Za-z0-9_\\-]{4,}")
    private val CONTROL_CHARS_PATTERN = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val WHITESPACE_PATTERN = Regex("\\s+")

    private val CONTEXT_LENGTH_PHRASES = listOf(
        "context_length_exceeded",
        "maximum context length",
        "context length",
        "context window",
        "too many tokens",
        "token limit",
        "maximum number of tokens",
        "prompt is too long",
        "input is too long",
        "reduce the length of the messages",
    )

    fun mapThrowable(error: Throwable, secrets: List<String>): ModelClientException {
        val kind: ChatErrorKind
        val fallback: String
        when (error) {
            is SocketTimeoutException -> {
                kind = ChatErrorKind.TIMEOUT
                fallback = "The request timed out"
            }
            is InterruptedIOException -> {
                // OkHttp reports its whole-call timeout as InterruptedIOException("timeout").
                kind = ChatErrorKind.TIMEOUT
                fallback = "The request timed out"
            }
            is SSLException -> {
                kind = ChatErrorKind.NETWORK
                fallback = "The secure connection could not be established"
            }
            is UnknownHostException, is UnresolvedAddressException -> {
                kind = ChatErrorKind.NETWORK
                fallback = "Could not resolve the server host"
            }
            is ConnectException, is NoRouteToHostException -> {
                kind = ChatErrorKind.NETWORK
                fallback = "Could not connect to the server"
            }
            is IOException -> {
                kind = ChatErrorKind.NETWORK
                fallback = "Network connection failed"
            }
            else -> {
                kind = ChatErrorKind.UNKNOWN
                fallback = "Unexpected network error"
            }
        }
        val detail = sanitizeDetail(error.message?.takeIf { it.isNotBlank() } ?: fallback, secrets) ?: fallback
        return ModelClientException(
            kind = kind,
            detail = detail,
            retryable = kind == ChatErrorKind.TIMEOUT || (kind == ChatErrorKind.NETWORK && error !is SSLException),
            cause = error,
        )
    }

    fun mapHttp(status: Int, body: String?, secrets: List<String>): ModelClientException {
        val kind = kindForStatus(status, body)
        val fallback = defaultHttpDetail(status)
        val detail = sanitizeDetail(extractErrorMessage(body) ?: fallback, secrets) ?: fallback
        return ModelClientException(
            kind = kind,
            httpCode = status,
            detail = detail,
            retryable = kind == ChatErrorKind.RATE_LIMIT ||
                kind == ChatErrorKind.SERVER ||
                kind == ChatErrorKind.TIMEOUT,
        )
    }

    /**
     * Returns a terminal error event when an SSE data object (or a non-streaming JSON body)
     * carries an `error` member; returns null otherwise.
     */
    fun streamErrorFrom(root: JsonObject, secrets: List<String>): ChatEvent.Error? {
        val errorElement = root["error"] ?: return null
        if (errorElement is JsonNull) return null
        val errorObject = errorElement as? JsonObject
        val rawMessage = when (errorElement) {
            is JsonObject -> errorElement.jsonStringOrNull("message")
                ?: errorElement.jsonStringOrNull("code")
                ?: errorElement.jsonStringOrNull("type")
            is JsonPrimitive -> errorElement.contentOrNull
            else -> null
        } ?: "The server returned an error"
        val code = errorObject?.jsonStringOrNull("code")
        val type = errorObject?.jsonStringOrNull("type")
        val kind = kindForStreamError(code, type, rawMessage)
        val quotaExhausted = (code ?: "").contains("insufficient_quota", ignoreCase = true) ||
            (type ?: "").contains("insufficient_quota", ignoreCase = true) ||
            rawMessage.contains("quota", ignoreCase = true)
        val retryable = when (kind) {
            ChatErrorKind.RATE_LIMIT -> !quotaExhausted
            ChatErrorKind.SERVER, ChatErrorKind.TIMEOUT -> true
            else -> false
        }
        return ChatEvent.Error(
            kind = kind,
            detail = sanitizeDetail(rawMessage, secrets) ?: "The server returned an error",
            retryable = retryable,
        )
    }

    fun kindForStreamError(code: String?, type: String?, message: String): ChatErrorKind {
        val haystack = listOfNotNull(code, type, message).joinToString(" ").lowercase()
        return when {
            isContextLengthMessage(haystack) -> ChatErrorKind.CONTEXT_LENGTH
            "invalid_api_key" in haystack ||
                "incorrect api key" in haystack ||
                "unauthorized" in haystack ||
                "authentication" in haystack ||
                "api key not valid" in haystack -> ChatErrorKind.AUTH
            "permission" in haystack || "forbidden" in haystack -> ChatErrorKind.FORBIDDEN
            "model_not_found" in haystack || "model not found" in haystack -> ChatErrorKind.NOT_FOUND
            "rate_limit" in haystack ||
                "rate limit" in haystack ||
                "insufficient_quota" in haystack ||
                "quota" in haystack -> ChatErrorKind.RATE_LIMIT
            "server_error" in haystack ||
                "internal_error" in haystack ||
                "internal server error" in haystack ||
                "overloaded" in haystack -> ChatErrorKind.SERVER
            "invalid_request" in haystack ||
                "invalid request" in haystack ||
                "bad request" in haystack -> ChatErrorKind.INVALID_REQUEST
            else -> ChatErrorKind.UNKNOWN
        }
    }

    fun kindForStatus(status: Int, body: String?): ChatErrorKind = when {
        status == 400 || status == 413 || status == 422 ->
            if (body != null && isContextLengthMessage(body.lowercase())) {
                ChatErrorKind.CONTEXT_LENGTH
            } else {
                ChatErrorKind.INVALID_REQUEST
            }
        status == 401 -> ChatErrorKind.AUTH
        status == 403 -> ChatErrorKind.FORBIDDEN
        status == 404 -> ChatErrorKind.NOT_FOUND
        status == 408 -> ChatErrorKind.TIMEOUT
        status == 429 -> ChatErrorKind.RATE_LIMIT
        status in 500..599 -> ChatErrorKind.SERVER
        status in 400..499 -> ChatErrorKind.INVALID_REQUEST
        else -> ChatErrorKind.UNKNOWN
    }

    fun extractErrorMessage(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val trimmed = body.trim()
        val root = try {
            Json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            null
        }
        val rootObject = root as? JsonObject
        val errorElement = rootObject?.get("error")
        val fromError = when (errorElement) {
            is JsonObject -> errorElement.jsonStringOrNull("message")
                ?: errorElement.jsonStringOrNull("code")
                ?: errorElement.jsonStringOrNull("type")
            is JsonPrimitive -> errorElement.contentOrNull
            else -> null
        }
        if (!fromError.isNullOrBlank()) return fromError.trim()
        val fromRoot = rootObject?.let { root ->
            root.jsonStringOrNull("message") ?: root.jsonStringOrNull("detail")
        }
        if (!fromRoot.isNullOrBlank()) return fromRoot.trim()
        return trimmed
    }

    fun sanitizeDetail(raw: String?, secrets: List<String>): String? {
        if (raw == null) return null
        var text = CONTROL_CHARS_PATTERN.replace(raw, " ")
        for (secret in secrets) {
            if (secret.length >= 2) {
                text = text.replace(secret, REDACTED)
            }
        }
        text = BEARER_PATTERN.replace(text, "Bearer $REDACTED")
        text = API_KEY_PREFIX_PATTERN.replace(text, REDACTED)
        text = WHITESPACE_PATTERN.replace(text, " ").trim()
        if (text.isEmpty()) return null
        if (text.length > DETAIL_MAX_CHARS) {
            text = text.take(DETAIL_MAX_CHARS).trimEnd() + "…"
        }
        return text
    }

    fun isContextLengthMessage(lowercaseText: String): Boolean =
        CONTEXT_LENGTH_PHRASES.any { it in lowercaseText }

    private fun defaultHttpDetail(status: Int): String = when (status) {
        400, 413, 422 -> "The request was rejected"
        401 -> "Authentication failed"
        403 -> "Access is forbidden"
        404 -> "The requested resource was not found"
        408 -> "The request timed out"
        429 -> "Rate limit exceeded"
        in 500..599 -> "The server failed to complete the request"
        else -> "The request failed with HTTP $status"
    }
}

internal fun JsonObject.jsonStringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
