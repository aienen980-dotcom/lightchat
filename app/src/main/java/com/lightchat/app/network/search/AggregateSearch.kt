package com.lightchat.app.network.search

import com.lightchat.app.model.SearchChannel
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import java.util.Locale

/** A fixed set of plans created locally, never by the model. Rank after merging,
 * not in arrival order. A failed or slow lane can't discard a completed sibling. */
internal object AggregateSearch {
    data class Lane(
        val name: String, val step: FreeSearch.Step, val retry: FreeSearch.Step? = null,
        val summaryFallback: FreeSearch.Step? = null,
    )
    private class Batch(
        val lane: Lane,
        val rows: List<SearchResult> = emptyList(),
        val error: SearchErrorKind? = null,
        val alternate: String? = null,
        val summaryOnly: Boolean = false,
        val cutoff: Boolean = false,
        val httpCode: Int? = null,
    ) {
        fun report() = SearchChannel(lane.name, rows.size, error, cutoff, httpCode)
    }

    // A deliberate body request can wait a little longer for generated
    // article text. Leave time for the lighter listing and never extend
    // the configured per-search deadline.
    internal fun articleBudget(filters: SearchFilters, budget: Long): Long {
        val requested = filters.readPages?.let { it > 0 } ?: filters.needContent
        val target = if (requested) 3600L else 2200L
        return minOf(target, (budget - 1100L).coerceAtLeast(1L))
    }

    suspend fun run(
        lanes: List<Lane>, query: String, limit: Int, filters: SearchFilters, budget: Long,
        count: () -> Int, fetch: suspend (FreeSearch.Step) -> List<SearchResult>,
    ): SearchResponse = coroutineScope {
        val started = System.nanoTime()
        val articleMs = articleBudget(filters, budget)
        val pending = lanes.associateWith { lane ->
            async {
                try {
                    // A slow article generator must not cost us the regular
                    // index. Cancel its call before starting the lighter GET.
                    // Never retry 429, authentication failures or user cancellation.
                    val fallback = lane.summaryFallback
                    val first = if (fallback != null) withTimeoutOrNull(articleMs) { fetch(lane.step) }
                        else fetch(lane.step)
                    val allowed = first.orEmpty().filter { filters.allows(it) }
                    when {
                        first == null && fallback != null -> {
                            val rows = fetch(fallback).filter { filters.allows(it) }
                            Batch(lane, rows, error = SearchErrorKind.TIMEOUT.takeIf { rows.isEmpty() }, summaryOnly = true)
                        }
                        allowed.isEmpty() && lane.retry != null -> {
                            val rows = fetch(lane.retry).filter { filters.allows(it) }
                            Batch(lane, rows, alternate = lane.retry.alternateQuery?.takeIf { rows.isNotEmpty() })
                        }
                        else -> Batch(lane, allowed)
                    }
                } catch (e: SearchException) {
                    Batch(lane, error = e.kind, httpCode = e.httpCode)
                }
            }
        }.toMutableMap()
        val finished = mutableMapOf<Lane, Batch>()
        var gotRows = false
        var until = budget
        fun elapsed() = (System.nanoTime() - started) / 1_000_000L
        try {
            while (pending.isNotEmpty()) {
                // Community or secondary indexes may beat the matching official
                // release feed. Keep the latter alive within the shared budget.
                val grace = when {
                    pending.keys.any { it.name == "GenshinNews" } -> 6500L
                    pending.keys.any { it.summaryFallback != null } && finished.values.none { batch ->
                        batch.rows.any { it.sourceExcerpt != null }
                    } -> articleMs + 1600L
                    else -> 0L
                }
                val deadline = maxOf(until, minOf(budget, grace))
                val next = withTimeoutOrNull(deadline - elapsed()) {
                    select<Batch> { pending.values.forEach { it.onAwait { result -> result } } }
                } ?: break
                finished[next.lane] = next
                pending.remove(next.lane)
                if (next.rows.any { !filters.deferUnknownDates || it.publishedAt != null }) {
                    gotRows = true
                    // Leave a grace period for other indexes. An empty response
                    // alone never shortens the deadline for useful evidence.
                    until = minOf(until, elapsed() + if (next.rows.size >= limit) 900L else 2200L)
                }
            }
        } finally {
            pending.values.forEach { it.cancel() }
        }
        val batches = lanes.map { finished[it] ?: Batch(it, error = SearchErrorKind.TIMEOUT, cutoff = gotRows) }
        val channels = batches.map { it.report() }
        if (batches.none { it.rows.isNotEmpty() }) {
            val errors = batches.mapNotNull { it.error }
            if (errors.isNotEmpty()) {
                val kind = errors.firstOrNull { it == SearchErrorKind.RATE_LIMITED } ?: errors.first()
                throw SearchException("No usable hits and some sources unavailable.", kind, channels)
            }
        }
        val hits = fuse(batches.map { it.rows }, if (filters.deferUnknownDates) 200 else limit, query)
        val merged = if (filters.deferUnknownDates) hits.sortedBy { it.publishedAt == null }.take(limit) else hits
        val candidateCount = count().coerceAtLeast(batches.sumOf { it.rows.size })
        val alternate = batches.firstNotNullOfOrNull { it.alternate }
        val notes = if (batches.any { it.summaryOnly }) listOf("article_timeout_summary_fallback") else emptyList()
        SearchResponse(merged, alternate ?: query, candidateCount, channels, pageNotes = notes)
    }

    // Reciprocal rank fusion with a small reward for discovery in multiple
    // indexes. One page seen in three indexes is still only one citation.
    internal fun fuse(groups: List<List<SearchResult>>, limit: Int, query: String = ""): List<SearchResult> {
        val boost = SearchRelevance.boost(query)
        class Hit(var row: SearchResult, var score: Double, var indexes: Int)
        val pool = linkedMapOf<String, Hit>()
        for (rows in groups) {
            val seen = hashSetOf<String>()
            rows.forEachIndexed { rank, row ->
                val url = SearchEvidence.publicUrl(row.url) ?: return@forEachIndexed
                val key = SearchEvidence.identity(url).substringAfter("://").removePrefix("www.")
                if (!seen.add(key)) return@forEachIndexed
                val domain = SearchSources.domainOf(url)
                val factor = when (SearchEvidence.kind(domain)) {
                    SearchEvidence.Kind.PUBLISHER -> 1.22
                    SearchEvidence.Kind.AGGREGATOR -> 0.94
                    else -> 1.0
                }
                val weight = factor * boost(row) / (8.0 + rank)
                val old = pool[key]
                if (old == null) pool[key] = Hit(row.copy(url = url), weight, 1)
                else {
                    old.score = maxOf(old.score, weight)
                    old.indexes++
                    if (!old.row.url.startsWith("https:") && url.startsWith("https:") ||
                        old.row.url == url && (old.row.sourceExcerpt == null && row.sourceExcerpt != null ||
                            old.row.sourceExcerpt == null && old.row.publishedAt == null &&
                            (row.publishedAt != null || row.snippet.length > old.row.snippet.length))
                    ) old.row = row.copy(url = url)
                }
            }
        }
        val ranked = pool.values.sortedByDescending { it.score * (1 + minOf(2, it.indexes - 1) * 0.18) }
            .map { it.row }.distinctBy { it.snippet.trim().lowercase(Locale.ROOT).ifEmpty { it.url } }
        // Let other domains through before filling remaining slots.
        val hosts = mutableMapOf<String, Int>()
        val deferred = mutableListOf<SearchResult>()
        val first = ranked.filter { row ->
            val host = SearchSources.domainOf(row.url).removePrefix("www.")
            val n = hosts.getOrDefault(host, 0) + 1
            hosts[host] = n
            if (n > 2) deferred.add(row)
            n <= 2
        }
        return (first + deferred).take(limit)
    }
}
