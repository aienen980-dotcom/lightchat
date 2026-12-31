package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import java.util.Locale

/**
 * Per-call shortlist, never a citation cache. Observe only validated listings
 * from the enabled indexes. A weak description can lead to a public page, but
 * cannot on its own become evidence sent to the model.
 */
internal class CandidateReview(private val query: String, private val filters: SearchFilters) {
    private val sites = site.findAll(query).map { it.groupValues[1].lowercase(Locale.ROOT) }.toSet() +
        listOfNotNull(filters.site)
    private val subject = site.replace(query, " ").lowercase(Locale.ROOT)
    private val terms = token.findAll(subject).map { it.value }.filterNot { it in noise }
        .flatMap { if (it.first() in '\u3400'..'\u9fff' && it.length > 2) it.windowed(2).asSequence() else sequenceOf(it) }
        .distinct().take(18).toList()
    private val versions = decimal.findAll(subject).map { it.value }.toSet()
    private val binding = QueryVariants.versionBinding(query)
    private val eligible = filters.copy(deferUnknownDates = true)
    private val seen = mutableSetOf<String>()
    private val onSite = mutableSetOf<String>()
    private val wrongDate = mutableSetOf<String>()
    private val wrongLanguage = mutableSetOf<String>()
    private val matchesVersion = mutableSetOf<String>()
    private class Lead(val channel: String, val row: SearchResult, val weight: Int)
    private val pool = mutableListOf<Lead>()

    @Synchronized fun observe(channel: String, row: SearchResult) {
        seen += channel
        val host = SearchSources.domainOf(row.url)
        if (sites.any { it != host && !host.endsWith(".$it") }) return
        onSite += channel
        if (!eligible.copy(language = null).allows(row)) {
            wrongDate += channel
            return
        }
        if (!eligible.allows(row)) {
            wrongLanguage += channel
            return
        }
        val text = (row.title + " " + row.snippet).lowercase(Locale.ROOT)
        val strong = binding?.let { it.containsMatchIn(row.title) || it.containsMatchIn(row.snippet) }
            ?: (versions.isNotEmpty() && decimal.findAll(text).map { it.value }.toSet().containsAll(versions))
        if (strong) matchesVersion += channel
        if (terms.isEmpty() || boilerplate.containsMatchIn(row.title)) return
        val found = terms.filter { it in text }
        if (!strong && (found.size < minOf(2, terms.size) || terms.size == 1 && terms[0] !in row.title.lowercase(Locale.ROOT))) return
        // A conflicting release in a listing is a poor lead. Index or table
        // pages often contain no version until the actual rows are parsed.
        if (!strong && versions.isNotEmpty() && decimal.containsMatchIn(row.title)) return
        if (PublicPages.request(row.url) == null) return
        val weight = found.size + found.count { row.title.contains(it, true) } * 2 + (if (strong) 5 else 0)
        pool += Lead(channel, row, weight)
    }

    /** Never select a response that arrived after cancellation or cutoff. */
    @Synchronized fun plan(source: SearchResponse, requested: Int): Plan {
        val valid = source.channels.filter { it.error == null && !it.cutoff }.map { it.name }.toSet()
        val retry = QueryVariants.versionRetry(query)
        val shortened = retry != null && source.executedQuery == retry
        val notes = source.pageNotes.toMutableList()
        if (shortened) notes += "subject_only_retry"
        val current = source.results
        if (current.isEmpty() && seen.any { it in valid }) {
            when {
                sites.isNotEmpty() && onSite.none { it in valid } -> notes += "site_no_match"
                wrongDate.any { it in valid } && pool.none { it.channel in valid } ->
                    notes += listOf("outside_range", "date_unverified_or_outside_range")
                wrongLanguage.any { it in valid } && pool.none { it.channel in valid } -> notes += "language_unverified"
                versions.isNotEmpty() && matchesVersion.none { it in valid } -> notes += "version_unverified"
            }
        }
        val ids = current.map { SearchEvidence.identity(it.url) }.toSet()
        val leads = pool.asSequence().filter { it.channel in valid && SearchEvidence.identity(it.row.url) !in ids }
            .sortedWith(compareByDescending<Lead> { it.weight }.thenBy { it.channel })
            .distinctBy { SearchEvidence.identity(it.row.url) }.take(5).toList()
        if (current.isEmpty() && leads.isNotEmpty()) notes += "weak_candidates"
        val count = when {
            requested == 0 -> 0
            current.isEmpty() -> requested
            shortened -> 1
            else -> (requested - current.size).coerceAtLeast(0)
        }
        val selected = leads.take(count).associate { it.row.url to it.channel }
        val weak = leads.take(count).map { it.row }
        val rows = if (shortened) weak + current else current + weak
        return Plan(SearchResponse(rows, source.executedQuery, source.candidateCount, source.channels,
            pageNotes = notes), selected)
    }

    inner class Plan(val pending: SearchResponse, private val selected: Map<String, String>) {
        fun verify(read: SearchResponse): SearchResponse {
            if (selected.isEmpty()) return read
            val verified = mutableMapOf<String, Int>()
            val notes = read.pageNotes.toMutableList()
            val rows = read.results.mapNotNull { row ->
                val channel = selected[row.url] ?: return@mapNotNull row
                val body = row.bodyExcerpt ?: return@mapNotNull null
                // Never join the title or rejected snippet to a body to create
                // a quotation, a versioned name or a numerical match.
                val evidence = row.copy(title = "", snippet = body)
                if (SearchRelevance.rank(query, listOf(evidence), 1, strict = false).isEmpty()) return@mapNotNull null
                if (!filters.copy(deferUnknownDates = false).allows(evidence)) {
                    if (!filters.copy(language = null, deferUnknownDates = false).allows(evidence)) {
                        notes += "date_unverified_or_outside_range"
                        notes += if (row.publishedAt == null) "publication_unknown" else "outside_range"
                    } else notes += "language_unverified"
                    return@mapNotNull null
                }
                verified[channel] = (verified[channel] ?: 0) + 1
                row.copy(snippet = SearchEvidence.excerpt(body, query, 500))
            }
            if (verified.isNotEmpty()) {
                notes.remove("version_unverified")
                notes += "verified_candidate"
            } else notes += "candidate_unverified"
            val channels = read.channels.map { it.copy(kept = it.kept + (verified[it.name] ?: 0)) }
            return SearchResponse(rows, read.executedQuery, read.candidateCount, channels, read.pagesAttempted, notes.distinct())
        }
    }

    companion object {
        private val site = Regex("""(?i)(?:^|\s)site[:=]([a-z0-9.-]+)""")
        private val token = Regex("""[a-z]{2,}|[\u3400-\u9fff]{2,}""")
        private val decimal = Regex("""\d+(?:\.\d+)+""")
        private val noise = setOf("please","find","search","what","is","when","of","the","for","and","to","latest",
            "new","version","release","最新","搜索","查询","版本","是什么")
        private val boilerplate = Regex("""(?i)^(?:sign in|privacy policy|terms of (?:service|use)|log in|登录|用户协议|隐私政策)""")
    }
}
