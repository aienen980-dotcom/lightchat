package com.lightchat.app.network.search

import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** The aggregate content opt-in replaces a Wikipedia search with one query
 * that also returns bounded, plain-text introductions. No result URL is read.
 * SearchClient applies the user's page budget before exposing article text. */
internal object WikiSearch {
    private const val MAX_PAGES = 10
    private const val MAX_INTRO = 1100
    private val site = Regex("""(?i)(?:^|\s)site[:=](\S+)""")
    private val highlight = Regex("""(?i)</?span[^>]{0,150}>""")
    private val terms = Regex("""[a-zA-Z0-9]+(?:\.[0-9]+)*|[\u3400-\u9fff]+""")

    private fun edition(query: String, filters: SearchFilters): String? {
        val sites = site.findAll(query).map { it.groupValues[1].lowercase(Locale.ROOT) }.toSet() +
            listOfNotNull(filters.site)
        val lang = filters.language ?: when {
            "zh.wikipedia.org" in sites -> "zh"
            "en.wikipedia.org" in sites -> "en"
            query.any { it in '\u3400'..'\u9fff' } -> "zh"
            else -> "en"
        }
        return lang.takeIf {
            it in setOf("en", "zh") && sites.all { host -> host == "wikipedia.org" || host == "$lang.wikipedia.org" }
        }
    }

    fun supports(query: String, filters: SearchFilters): Boolean =
        edition(query, filters) != null && site.replace(query, " ").isNotBlank()

    fun step(query: String, limit: Int, filters: SearchFilters, onCandidates: (Int) -> Unit): FreeSearch.Step {
        val lang = requireNotNull(edition(query, filters))
        val subject = site.replace(query, " ").trim()
        require(subject.isNotEmpty())
        val origin = if (lang == "zh") "https://zh.wikipedia.org" else "https://en.wikipedia.org"
        val url = "$origin/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("generator", "search")
            .addQueryParameter("gsrnamespace", "0")
            .addQueryParameter("gsrsearch", subject)
            .addQueryParameter("gsrprop", "snippet|timestamp")
            .addQueryParameter("gsrlimit", MAX_PAGES.toString())
            .addQueryParameter("prop", "extracts")
            .addQueryParameter("exintro", "1")
            .addQueryParameter("explaintext", "1")
            .addQueryParameter("exchars", MAX_INTRO.toString())
            .addQueryParameter("exlimit", MAX_PAGES.toString())
            .addQueryParameter("format", "json")
            .addQueryParameter("formatversion", "2")
            .apply { if (lang == "zh") addQueryParameter("variant", "zh-hans") }
            .build()
        val request = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "LightChat/0.4.13 (Android; com.lightchat.app; public search)")
            .header("Accept", "application/json")
            .apply { if (lang == "zh") header("Accept-Language", "zh-hans") }
            .get().build()
        return FreeSearch.Step(request) { raw ->
            val pages = pages(raw)
            onCandidates(pages.size)
            // The pages array is ordered by page ID. Recover generator rank first.
            val rows = pages.take(MAX_PAGES).filterIsInstance<JsonObject>()
                .sortedBy { it.number("index") ?: Int.MAX_VALUE }
                .mapNotNull { page ->
                    if (page.number("ns") != 0 || (page.number("pageid") ?: 0) <= 0 ||
                        "missing" in page || "invalid" in page
                    ) return@mapNotNull null
                    val key = page.str("title")?.takeIf {
                        it.isNotBlank() && it.length <= 256 && it != "." && it != ".." && it.none(Char::isISOControl)
                    } ?: return@mapNotNull null
                    val url = "$origin/wiki/".toHttpUrl().newBuilder().addPathSegment(key.replace(' ', '_')).build()
                    val link = SearchEvidence.publicUrl(url.toString()) ?: return@mapNotNull null
                    val title = SearchRelevance.text(key).take(160)
                    val matched = SearchRelevance.text(page.str("snippet").orEmpty().take(4096).replace(highlight, ""))
                    val intro = SearchRelevance.text(page.str("extract").orEmpty().take(2048))
                        .takeIf { it.length >= 20 && SearchRelevance.usable(title, it) }
                        ?.let { SearchEvidence.excerpt(it, subject, MAX_INTRO) }
                    val snippet = snippet(title, matched, intro, subject)
                    if (title.isBlank() || !SearchRelevance.usable(title, snippet)) return@mapNotNull null
                    SearchResult(title, link, snippet, language = lang,
                        updatedAt = SearchFilters.publication(page.str("timestamp")), sourceExcerpt = intro)
                        .takeIf { filters.allows(it) }
                }
            SearchRelevance.rank(subject, rows, limit, strict = true, preserveOrder = true)
        }
    }

    // Preserve a matched passage when the lead omits a requested detail.
    // Otherwise prefer the longer lead to avoid cutting off short definitions.
    private fun snippet(title: String, matched: String, intro: String?, query: String): String {
        val passage = SearchEvidence.excerpt(matched, query, 500)
        val lead = intro?.let { SearchEvidence.excerpt(it, query, 500) } ?: return passage
        if (passage.length < 12 || title.contains(passage, ignoreCase = true)) return lead
        val details = terms.findAll(query).map { it.value }.filter { it.length > 1 }.take(28)
        val matchOnly = details.any {
            !title.contains(it, true) && passage.contains(it, true) && !lead.contains(it, true)
        }
        return if (matchOnly) passage else lead
    }

    private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.intOrNull

    private fun pages(raw: String): JsonArray {
        val data = Json.parseToJsonElement(raw) as? JsonObject ?: invalid()
        if ("error" in data || "errors" in data) {
            val code = (data["error"] as? JsonObject)?.str("code")
            if (code == "ratelimited") throw SearchException("Wikipedia rate limit reached.", SearchErrorKind.RATE_LIMITED)
            invalid()
        }
        // MediaWiki omits the query object on a successful search with zero hits.
        if ("query" !in data && (data["batchcomplete"] as? JsonPrimitive)?.booleanOrNull == true) {
            return JsonArray(emptyList())
        }
        return (data["query"] as? JsonObject)?.get("pages") as? JsonArray ?: invalid()
    }

    private fun invalid(): Nothing =
        throw SearchException("Wikipedia returned unreadable data.", SearchErrorKind.BAD_RESPONSE)
}
