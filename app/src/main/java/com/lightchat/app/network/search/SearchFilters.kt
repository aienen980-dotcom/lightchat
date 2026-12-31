package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchResult
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A site is a filter on existing search results, never a network destination. */
internal data class SearchFilters(
    val site: String? = null,
    val language: String? = null,
    val after: LocalDate? = null,
    val before: LocalDate? = null,
    val count: Int? = null,
    val needContent: Boolean = false,
    val readPages: Int? = null,
    val readSource: Int? = null,
    // Internal first pass only. All final results must pass the strict filter.
    val deferUnknownDates: Boolean = false,
) {
    fun wireQuery(query: String, adapter: SearchAdapter) = buildString {
        val text = if (adapter == SearchAdapter.AGGREGATE)
            inlineSite.replace(query) { it.groupValues[1] + "site:" + it.groupValues[2] } else query
        append(text)
        if (site != null && (adapter == SearchAdapter.DEEPSEEK || adapter == SearchAdapter.BING ||
                adapter.fixedAnonymous) && !text.contains("site:$site", true)) append(" site:$site")
        if (adapter == SearchAdapter.DEEPSEEK) {
            language?.let { append(" lang:$it") }
            after?.let { append(" after:$it") }
            before?.let { append(" before:$it") }
        }
    }

    fun allows(row: SearchResult, providerLanguageFilter: Boolean = false): Boolean {
        if (site != null) {
            val host = SearchSources.domainOf(row.url)
            if (host != site && !host.endsWith(".$site")) return false
        }
        if (language != null) {
            val reported = row.language?.lowercase(Locale.ROOT)?.substringBefore('-')
            if (reported != null && reported != language) return false
            if (reported == null && !providerLanguageFilter && inferLanguage(row) != language) return false
        }
        if (after != null || before != null) {
            val date = row.publishedAt?.take(10)?.let(::day) ?: return deferUnknownDates
            if (after != null && !date.isAfter(after) || before != null && !date.isBefore(before)) return false
        }
        return true
    }

    fun info() = listOfNotNull(
        site?.let { "site=$it" }, language?.let { "language=$it" },
        after?.let { "after=$it" }, before?.let { "before=$it" },
        readPages?.let { "read_pages=$it" }, readSource?.let { "read_source=$it" },
        count?.let { "count=$it" }, if (needContent) "need_content=true" else null,
    ).joinToString(" ")

    companion object {
        private val inlineSite = Regex("""(?i)(^|\s)site=([a-z0-9.-]+)(?=\s|$)""")
        val languages = setOf("zh", "en", "ja", "ko")
        private val domain = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")

        fun validSite(value: String) = value.length <= 253 && domain.matches(value) &&
            !value.endsWith(".local") && !value.endsWith(".internal") && !value.endsWith(".localhost")

        fun day(text: String): LocalDate? = if (text.length == 10)
            runCatching { LocalDate.parse(text) }.getOrNull() else null

        fun publication(raw: String?): String? {
            val text = raw?.trim()?.takeIf { it.length in 10..64 } ?: return null
            day(text)?.let { return it.toString() }
            val stamp = runCatching { OffsetDateTime.parse(text) }.getOrNull()
                ?: runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toOffsetDateTime() }.getOrNull()
            return stamp?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }

        // RSS typically lacks a per-item language. A conservative script
        // heuristic is only used for local filtering, never reported as metadata.
        private fun inferLanguage(row: SearchResult): String? {
            val text = row.title + " " + row.snippet
            return when {
                text.any { it in '\u3040'..'\u30ff' } -> "ja"
                text.any { it in '\uac00'..'\ud7a3' } -> "ko"
                text.count { it in '\u3400'..'\u9fff' } >= 2 -> "zh"
                text.count { it in 'A'..'Z' || it in 'a'..'z' } >= 4 -> "en"
                else -> null
            }
        }
    }
}
