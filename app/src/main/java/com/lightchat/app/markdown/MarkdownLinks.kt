package com.lightchat.app.markdown

import java.util.Locale

/**
 * Validation and normalization of links found in Markdown. Pure JVM code (no
 * `android.net.Uri`) so it can be unit tested.
 *
 * Only absolute `http://` and `https://` URLs with a plausible host (and an
 * optional numeric port) are accepted. Everything else — `javascript:`,
 * `data:`, `file:`, `mailto:`, relative references, credentials in the
 * authority, whitespace or control characters — is rejected.
 */
object MarkdownLinks {

    private const val MAX_URL_LENGTH = 2048

    /**
     * Returns a normalized URL safe to hand to the system browser, or `null`
     * when [raw] is not an acceptable http(s) URL. The scheme is lowercased;
     * the rest of the URL is returned verbatim.
     */
    fun normalizeHttpUrl(raw: String?): String? {
        if (raw == null) return null
        var value = raw.trim()
        if (value.length > MAX_URL_LENGTH) return null
        if (value.startsWith("<") && value.endsWith(">") && value.length > 2) {
            value = value.substring(1, value.length - 1).trim()
        }
        if (value.isEmpty()) return null
        for (ch in value) {
            if (ch.isWhitespace() || ch.isISOControl()) return null
        }

        val lower = value.lowercase(Locale.ROOT)
        val scheme: String
        val rest: String
        when {
            lower.startsWith("https://") -> {
                scheme = "https"
                rest = value.substring(8)
            }
            lower.startsWith("http://") -> {
                scheme = "http"
                rest = value.substring(7)
            }
            else -> return null
        }

        var authorityEnd = rest.length
        for (index in rest.indices) {
            val ch = rest[index]
            if (ch == '/' || ch == '?' || ch == '#') {
                authorityEnd = index
                break
            }
        }
        val authority = rest.substring(0, authorityEnd)
        if (authority.isEmpty()) return null
        if (authority.any { it == '@' || it == '\\' }) return null

        val host: String
        val port: String?
        if (authority.startsWith("[")) {
            // IPv6 literal: [::1] or [::1]:8080
            val closing = authority.indexOf(']')
            if (closing <= 1) return null
            host = authority.substring(1, closing)
            val remainder = authority.substring(closing + 1)
            when {
                remainder.isEmpty() -> port = null
                remainder.startsWith(":") -> port = remainder.substring(1)
                else -> return null
            }
            if (host.any { it == '[' || it == ']' || it == '@' || it.isWhitespace() }) return null
            if (host.none { it.isLetterOrDigit() }) return null
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon >= 0) {
                host = authority.substring(0, colon)
                port = authority.substring(colon + 1)
            } else {
                host = authority
                port = null
            }
            if (host.isEmpty()) return null
            if (host.any { it == ':' || it == '[' || it == ']' || it == '\\' }) return null
            if (host.none { it.isLetterOrDigit() }) return null
        }

        if (port != null) {
            if (port.isEmpty() || port.length > 5) return null
            if (port.any { it !in '0'..'9' }) return null
            val number = port.toIntOrNull() ?: return null
            if (number !in 1..65535) return null
        }

        return "$scheme://$rest"
    }
}
