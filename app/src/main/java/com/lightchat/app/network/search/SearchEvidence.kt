package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Public evidence is never fetched by this layer. Keep the original page
 * language in the openable URL and merge locales only for a stable article ID. */
internal object SearchEvidence {
    private val versionToken = Regex("""\d+(?:\.\d+)+""")
    private val locale = Regex("""(?i)(?:zh|en|ja|ko|de|es|fr|id|it|pt|ru|vi|th)(?:[-_][a-z]{2,4})?""")
    private val article = Regex("""(?i)/(?:article|articles|news|post|posts|notice|notices|announcement|detail)/""")
    private val tracking = setOf("gclid", "fbclid", "msclkid", "spm", "ref_src")
    private val sensitive = Regex("""(?i)(?:^|[-_.])(?:token|secret|passwd|password|auth|authorization|signature|sig|api_?key|credential|session|jwt|access_token|key)(?:$|[-_.])""")
    private val bareIp = Regex("""(?i)(?:0x[0-9a-f]+|[0-9]+)(?:\.(?:0x[0-9a-f]+|[0-9]+))*""")

    internal fun hasCredentialParameter(name: String): Boolean = sensitive.containsMatchIn(name)

    fun publicUrl(raw: String): String? {
        val url = SearchSources.destinationUrl(raw)?.toHttpUrlOrNull() ?: return null
        val host = url.host.trimEnd('.')
        if ('.' !in host || ':' in host || bareIp.matches(host) || host.endsWith(".local") ||
            host.endsWith(".internal") || host.endsWith(".localhost") || host.endsWith(".lan") ||
            url.port != (if (url.isHttps) 443 else 80)
        ) return null
        val builder = url.newBuilder()
        for (param in url.queryParameterNames) {
            val name = param.lowercase(Locale.ROOT)
            if (hasCredentialParameter(name)) return null
            if (name.startsWith("utm_") || name in tracking) builder.removeAllQueryParameters(param)
        }
        return SearchSources.destinationUrl(builder.build().toString())
    }

    fun identity(canonical: String): String {
        val url = canonical.toHttpUrlOrNull() ?: return canonical
        val builder = url.newBuilder()
        val segments = url.pathSegments
        // Some support sites put a stable numeric document ID immediately
        // after the locale. Do not merge ordinary year paths, slugs or hosts.
        val numericDocument = segments.size == 2 && segments[0].matches(locale) &&
            segments[1].length in 5..20 && segments[1].all { it in '0'..'9' }
        val stableId = numericDocument || (article.containsMatchIn(url.encodedPath) &&
            segments.any { s -> s.isNotEmpty() && s.all(Char::isDigit) }) ||
            listOf("article_id", "news_id", "post_id", "id").any {
                url.queryParameter(it)?.let { value -> value.isNotBlank() && value.all(Char::isDigit) } == true
            }
        if (stableId && segments.firstOrNull()?.matches(locale) == true) builder.removePathSegment(0)
        for (param in url.queryParameterNames) {
            val name = param.lowercase(Locale.ROOT)
            if (name.startsWith("utm_") || name in tracking || stableId && name in setOf("lang", "language", "locale") &&
                url.queryParameter(param)?.matches(locale) == true) builder.removeAllQueryParameters(param)
        }
        return (SearchSources.canonicalUrl(builder.build().toString()) ?: canonical)
            .replace("(", "%28").replace(")", "%29")
    }

    enum class Kind { PUBLISHER, COMMUNITY, AGGREGATOR, WEB }
    fun kind(domain: String): Kind {
        fun matches(vararg domains: String) = domains.any { domain == it || domain.endsWith(".$it") }
        return when {
            matches("wikipedia.org", "wiki.biligame.com", "hoyolab.com", "reddit.com", "dev.to", "fandom.com") -> Kind.COMMUNITY
            matches("news.google.com", "news.qq.com", "news.yahoo.com", "cdn.jsdelivr.net", "toutiao.com") -> Kind.AGGREGATOR
            matches("genshin.hoyoverse.com", "ys.mihoyo.com", "developer.android.com",
                "docs.python.org", "www.python.org", "api-docs.deepseek.com", "api.exchange.coinbase.com") -> Kind.PUBLISHER
            else -> Kind.WEB
        }
    }

    /** Extract a bounded window, centered on a version or other significant
     * term when possible. Never concatenate disjoint passages as one quote. */
    fun excerpt(text: String, query: String, limit: Int): String {
        if (text.length <= limit) return text
        val version = versionToken.find(query)?.value
        val terms = query.split(' ', '"').filter { it.length >= 2 && ':' !in it }.sortedByDescending { it.length }
        val hit = (listOfNotNull(version) + terms).firstNotNullOfOrNull { word ->
            text.indexOf(word, ignoreCase = true).takeIf { it >= 0 }
        } ?: 0
        var start = (hit - limit / 3).coerceIn(0, text.length - limit + 2)
        if (text[start].isLowSurrogate()) start++
        var end = (start + limit - 2).coerceAtMost(text.length)
        if (text[end - 1].isHighSurrogate()) end--
        return (if (start > 0) "…" else "") + text.substring(start, end) + if (end < text.length) "…" else ""
    }

    fun top(results: List<SearchResult>, query: String, limit: Int): List<SearchResult> {
        val han = query.any { it in '\u3400'..'\u9fff' }
        fun rank(row: SearchResult): Double {
            val text = row.title + " " + row.snippet
            val sameLanguage = han == text.any { it in '\u3400'..'\u9fff' }
            val bonus = when (kind(SearchSources.domainOf(row.url))) {
                Kind.PUBLISHER -> 0.24
                Kind.AGGREGATOR -> -0.15
                else -> 0.0
            }
            return (row.score ?: 0.0) + bonus + (if (sameLanguage) 0.20 else 0.0) +
                (row.authority ?: 0) * 0.03
        }
        val ordered = results.map { it to rank(it) }.sortedByDescending { it.second }
        return SearchSources.dedupe(ordered.map { it.first }).take(limit)
    }
}
