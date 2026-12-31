package com.lightchat.app.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Base-URL policy for OpenAI-compatible endpoints.
 *
 * - surrounding whitespace is trimmed and trailing slashes are removed;
 * - a pasted chat endpoint (`/chat/completions`) or models endpoint (`/models`) suffix is
 *   stripped before the requested endpoint path is appended, so `/v1`, a trailing slash and a
 *   pasted full endpoint all resolve to the same URL without duplicated slashes;
 * - userinfo (`user:pass@host`) is rejected;
 * - plain HTTP is accepted only when [parseBaseUrl]'s allowInsecureHttp flag is true.
 */
internal object EndpointUrl {
    const val MODELS_PATH = "/models"
    const val CHAT_COMPLETIONS_PATH = "/chat/completions"
    const val RESPONSES_PATH = "/responses"
    const val MESSAGES_PATH = "/messages"

    fun resolve(baseUrl: String, allowInsecureHttp: Boolean, endpointPath: String): HttpUrl {
        val endpoint = if (endpointPath.startsWith('/')) endpointPath else "/$endpointPath"
        val base = parseBaseUrl(baseUrl, allowInsecureHttp)
        var basePath = base.encodedPath.trimEnd('/')
        for (suffix in listOf(CHAT_COMPLETIONS_PATH, RESPONSES_PATH, MESSAGES_PATH, MODELS_PATH)) {
            if (basePath.endsWith(suffix)) {
                basePath = basePath.removeSuffix(suffix)
                break
            }
        }
        basePath = basePath.trimEnd('/')
        val path = basePath + endpoint
        return base.newBuilder()
            .encodedPath(if (path.isEmpty()) endpoint else path)
            .query(null)
            .fragment(null)
            .build()
    }

    fun parseBaseUrl(baseUrl: String, allowInsecureHttp: Boolean): HttpUrl {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) {
            throw invalid("Base URL must not be empty")
        }
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            throw invalid("Base URL must not contain whitespace or control characters")
        }
        val url = trimmed.toHttpUrlOrNull() ?: throw invalid("Base URL must be a valid http(s) URL")
        if (url.scheme != "https" && url.scheme != "http") {
            throw invalid("Base URL must use http or https")
        }
        if (url.scheme == "http" && !allowInsecureHttp) {
            throw invalid("Base URL must use HTTPS; enable insecure HTTP to allow http://")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw invalid("Base URL must not contain a username or password")
        }
        if (url.host.isEmpty()) {
            throw invalid("Base URL must include a host")
        }
        return url
    }

    private fun invalid(detail: String): ModelClientException =
        ModelClientException(kind = ChatErrorKind.INVALID_REQUEST, detail = detail, retryable = false)
}
