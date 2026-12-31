package com.lightchat.app.ui.chat

import com.lightchat.app.model.SearchResult
import com.lightchat.app.network.search.SearchEvidence
import com.lightchat.app.network.search.SearchSources

/** A fetched result may be formatted more than once before the next model
 * request is admitted. Neither formatting nor budgeting starts another search. */
internal class WebOutcome(
    val content: String,
    val results: List<SearchResult>,
    val format: ((List<SearchResult>, SearchSources.CitationRegistry) -> String)? = null,
)

/** One newly acquired batch. Only the current web replies may be shortened.
 * Prior tool exchanges, memory results, the assistant header and all call IDs
 * stay intact, even if web and memory calls are interleaved. */
internal class SearchReplyRound(
    private val calls: List<AuthorizedSearchCall>,
    private val outcomes: List<WebOutcome>,
    private val previous: List<SearchResult>,
    private val existing: SearchSources.CitationRegistry,
    private val sourceLimit: Int,
) {
    init { require(calls.size == outcomes.size) }

    var retained = previous
        private set
    var registry = existing
        private set

    fun initial(): List<String> {
        val total = outcomes.sumOf { it.results.size }
        // A wide search split across tools has the same context cost as one
        // large response. Do not give each small batch its own full budget.
        return render(if (total > 8 && outcomes.size > 1) 200 else null, sourceLimit)
    }

    private fun render(chars: Int?, perCall: Int): List<String> {
        val batches = outcomes.map { it.results.take(perCall) }
        retained = SearchSources.selectTurnResults(previous, batches, sourceLimit)
        registry = existing.fork()
        val keys = retained.mapTo(hashSetOf()) {
            registry.register(it.url, it.title)
            SearchSources.citationKey(it.url)
        }
        return outcomes.mapIndexed { i, outcome ->
            val format = outcome.format ?: return@mapIndexed outcome.content
            val query = calls[i].query
            val selected = batches[i].filter { SearchSources.citationKey(it.url) in keys }
            // Localizations of the same article share an ID, but each call
            // must carry its own filtered link, language, date and excerpt.
            val rows = if (chars == null) selected else selected.map { row ->
                row.copy(snippet = SearchEvidence.excerpt(row.snippet, query, chars),
                    bodyExcerpt = row.bodyExcerpt?.let { SearchEvidence.excerpt(it, query, chars) })
            }
            format(rows, registry)
        }
    }

    fun fit(envelope: RequestEnvelope): FitResult {
        var fit = FinalRequestBudget.fit(envelope)
        if (fit is FitResult.Accepted || outcomes.none { it.results.isNotEmpty() }) return fit
        // Rebuild only these unsent results. Exhaust snippet reductions before
        // dropping lower-ranked sources. Each attempt passes the real final gate.
        for ((chars, perCall) in listOf(128 to 30, 64 to 30, 64 to 8, 64 to 4, 48 to 1)) {
            val replies = render(chars, perCall)
            val byId = calls.indices.associate { calls[it].call.id to replies[it] }
            val revised = envelope.protectedToolTail.map { message ->
                val content = if (message.role == "tool" && message.toolName == SearchRoundAuthorization.TOOL_NAME)
                    byId[message.toolCallId] else null
                if (content == null) message else message.copy(content = content)
            }
            fit = FinalRequestBudget.fit(envelope.copy(protectedToolTail = revised))
            if (fit is FitResult.Accepted) return fit
        }
        return fit
    }
}
