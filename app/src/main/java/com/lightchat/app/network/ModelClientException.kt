package com.lightchat.app.network

/**
 * Network-layer failure. [detail] is always sanitized and bounded (never contains API keys);
 * [message] additionally carries the kind and HTTP status for logs / connection tests.
 */
class ModelClientException(
    val kind: ChatErrorKind,
    val httpCode: Int? = null,
    val detail: String? = null,
    val retryable: Boolean = false,
    cause: Throwable? = null,
) : Exception(formatModelClientMessage(kind, httpCode, detail), cause)

private fun formatModelClientMessage(kind: ChatErrorKind, httpCode: Int?, detail: String?): String =
    buildString {
        append(kind.name)
        if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
        if (!detail.isNullOrBlank()) append(": ").append(detail)
    }
