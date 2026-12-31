package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.DispatchOutcome
import com.lightchat.app.network.DispatchPausedException
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.dispatchIfAllowed
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class SearchResponse(
    val results: List<SearchResult>,
    val executedQuery: String,
    val candidateCount: Int? = null,
    val channels: List<com.lightchat.app.model.SearchChannel> = emptyList(),
    val pagesAttempted: Int = 0,
    val pageNotes: List<String> = emptyList(),
)

// Failed static initialization throws ExceptionInInitializerError on first
// access and NoClassDefFoundError on subsequent attempts in the same process.
// Neither is an Exception. Map these narrowly without swallowing cancellation,
// VM errors, or exposing raw patterns, terms and provider data in diagnostics.
internal inline fun <T> withSearchCompatibilityGuard(block: () -> T): T = try {
    block()
} catch (_: LinkageError) {
    throw SearchException("The local search component is unavailable.", SearchErrorKind.LOCAL_COMPATIBILITY)
} catch (_: java.util.regex.PatternSyntaxException) {
    throw SearchException("The local search parser is unavailable.", SearchErrorKind.LOCAL_COMPATIBILITY)
}

/**
 * Small, provider-specific search client. It only talks to the configured
 * service (a fixed set for the optional free mode), never logs credentials or response bodies, refuses
 * redirects so keys cannot be forwarded to another host, and bounds response
 * size before parsing.
 */
class SearchClient(
    private val httpClient: OkHttpClient,
) {
    // One SearchClient per app. Chat, comparison runs and the settings
    // preview share the same anonymous per-IP rate limit and cancellation.
    private val anonymousGate = Mutex()
    private var lastAnonymousStart: Long? = null

    private suspend fun awaitAnonymousSlot() = anonymousGate.withLock {
        val previous = lastAnonymousStart
        if (previous != null) {
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - previous)
            if (elapsed < 1050L) delay(1050L - elapsed)
        }
        lastAnonymousStart = System.nanoTime()
    }

    suspend fun search(
        settings: SearchSettings,
        apiKey: String?,
        query: String,
        dispatchPermit: DispatchPermit? = null,
        searchPermit: DispatchPermit? = null,
    ): List<SearchResult> = searchWithQuery(settings, apiKey, query, dispatchPermit, searchPermit).results

    internal suspend fun searchWithQuery(
        settings: SearchSettings,
        apiKey: String?,
        query: String,
        dispatchPermit: DispatchPermit? = null,
        searchPermit: DispatchPermit? = null,
        filters: SearchFilters = SearchFilters(),
    ): SearchResponse = withPermits(dispatchPermit, searchPermit) {
        require(filters.readSource == null)
        performSearch(settings, apiKey, query, dispatchPermit, searchPermit, filters)
    }

    private suspend fun withPermits(
        dispatchPermit: DispatchPermit?, searchPermit: DispatchPermit?, work: suspend () -> SearchResponse,
    ): SearchResponse = coroutineScope {
        // Use a child unique to this search, never the caller's job. This
        // includes waiting for the public rate gate and optional fallback.
        val child = coroutineContext.job
        try {
            dispatchPermit?.attachSearch(child)
            searchPermit?.attachSearch(child)
            work()
        } finally {
            searchPermit?.detachSearch(child)
            dispatchPermit?.detachSearch(child)
        }
    }

    private suspend fun performSearch(
        settings: SearchSettings,
        apiKey: String?,
        query: String,
        dispatchPermit: DispatchPermit?,
        searchPermit: DispatchPermit?,
        filters: SearchFilters,
    ): SearchResponse {
        if (query.isBlank() || TurnSearchPolicy.includesUrl(query)) return SearchResponse(emptyList(), "")
        if (!settings.isConfigured) {
            throw SearchException("Web search is not configured.", SearchErrorKind.NOT_CONFIGURED)
        }
        val key = apiKey?.takeIf { it.isNotBlank() }
        if (settings.adapter.requiresKey && key == null) {
            throw SearchException("Web search is not configured.", SearchErrorKind.NOT_CONFIGURED)
        }
        val timeout = settings.timeoutSeconds.coerceIn(5, 60) * 1000L
        val client = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(timeout, TimeUnit.MILLISECONDS)
            .build()
        val maxResults = minOf(settings.maxResults, filters.count ?: settings.adapter.resultLimit).coerceIn(1, settings.adapter.resultLimit)
        val wireQuery = filters.wireQuery(query.trim(), settings.adapter)
        if (settings.adapter == SearchAdapter.AGGREGATE) {
            if (!TurnSearchPolicy.permitsQuery(query, null, false)) return SearchResponse(emptyList(), query)
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                aggregate(client, settings, wireQuery, maxResults, filters, timeout, dispatchPermit, searchPermit)
            }
        }
        if (settings.adapter.fixedAnonymous) {
            var candidates: Int? = null
            val plan = withSearchCompatibilityGuard {
                if (!TurnSearchPolicy.permitsQuery(query, null, false)) return SearchResponse(emptyList(), query)
                FreeSearch.plan(settings.adapter, wireQuery, maxResults, filters) {
                    candidates = (candidates ?: 0) + it
                }
            }
            // Both attempts share the UI timeout. A failed first service
            // leaves time for one bounded alternative, never an open retry.
            return withTimeoutOrNull(timeout) {
                var failure: SearchException? = null
                var executed = wireQuery
                for ((index, step) in plan.withIndex()) {
                    if (step.alternateQuery != null) {
                        // No same-service retry after a timeout, rejection or
                        // rate limit. The alternate contains only original terms.
                        if (failure != null) break
                        executed = step.alternateQuery
                    }
                    try {
                        if (step.isMwmbl) awaitAnonymousSlot()
                        val budget = if (index < plan.lastIndex) timeout * 3 / 5 else timeout
                        val rows = fetch(client, step.request, budget, dispatchPermit, searchPermit) { text ->
                            withSearchCompatibilityGuard { step.decode(text) }
                        }
                        val allowed = rows.filter { filters.allows(it) }.take(maxResults)
                        if (allowed.isNotEmpty()) return@withTimeoutOrNull SearchResponse(allowed, executed, candidates)
                    } catch (e: SearchException) {
                        if (e.kind == SearchErrorKind.LOCAL_COMPATIBILITY) throw e
                        if (failure == null || e.kind == SearchErrorKind.RATE_LIMITED) failure = e
                    }
                }
                failure?.let { throw it }
                SearchResponse(emptyList(), executed, candidates)
            } ?: throw SearchException("The search request timed out.", SearchErrorKind.TIMEOUT)
        }
        val request = buildRequest(settings.copy(maxResults = maxResults), key, wireQuery, filters)
        var candidates = 0
        val rows = fetch(client, request, timeout, dispatchPermit, searchPermit) { text ->
            withSearchCompatibilityGuard {
                if (settings.adapter == SearchAdapter.BING) {
                    BingRss.parse(text, wireQuery, maxResults, filters) { candidates = it }
                } else {
                    parseResults(text, maxResults, settings.adapter, query, filters) { candidates = it }
                }
            }
        }
        return SearchResponse(rows, wireQuery, candidates)
    }

    private suspend fun aggregate(
        client: OkHttpClient, settings: SearchSettings, query: String, limit: Int,
        filters: SearchFilters, timeout: Long, owner: DispatchPermit?, permit: DispatchPermit?,
    ): SearchResponse {
        val started = System.nanoTime()
        val rawCount = java.util.concurrent.atomic.AtomicInteger()
        val count: (Int) -> Unit = { rawCount.addAndGet(it) }
        val options = settings.aggregate
        val requested = if (options.pages) filters.readPages ?: if (filters.needContent) 5 else 3 else 0
        val verifyDates = filters.after != null || filters.before != null
        val firstPass = filters.copy(deferUnknownDates = verifyDates)
        val review = CandidateReview(query, firstPass)
        val lanes = withSearchCompatibilityGuard {
            val general = FreeSearch.aggregate(query, firstPass, articles = requested > 0, review = review, onCount = count)
            listOfNotNull(GenshinNews.lane(query, firstPass, count)) + general
        }.toMutableList()
        val ticker = lanes.singleOrNull()?.name == "Coinbase"
        if (options.bing && !ticker) {
            val bing = SearchSettings(SearchAdapter.BING, SearchAdapter.BING.defaultEndpoint, maxResults = 30)
            val request = buildRequest(bing, null, query, filters)
            lanes += AggregateSearch.Lane("Bing", FreeSearch.Step(request) {
                BingRss.parse(it, query, 30, firstPass, review, count)
            })
        }
        val endpoint = options.searx?.let(SearchEndpoint::aggregateEndpoint)
        if (endpoint != null && !ticker) {
            val searx = SearchSettings(SearchAdapter.SEARXNG, endpoint)
            val request = buildRequest(searx, null, query, filters)
            lanes += AggregateSearch.Lane("SearXNG", FreeSearch.Step(request) {
                val hits = parseResults(it, 100, SearchAdapter.SEARXNG, query, firstPass, review, count)
                SearchRelevance.rank(query, hits, 30, strict = true)
            })
        }
        val budget = minOf(9500L, if (requested > 0) timeout * 2 / 3 else timeout)
        val results = AggregateSearch.run(lanes, query, if (verifyDates) 30 else limit, firstPass, budget, rawCount::get) { step ->
            if (step.isMwmbl) awaitAnonymousSlot()
            suspend fun attempt() = fetch(client, step.request, budget, owner, permit) { text ->
                withSearchCompatibilityGuard { step.decode(text) }
            }
            try {
                attempt()
            } catch (e: SearchException) {
                // Only these built-in anonymous read-only feeds can retry.
                // Respect explicit server backoff and the original deadline.
                val remaining = budget - (System.nanoTime() - started) / 1_000_000L
                if (step.request.url.host !in setOf("act-api-takumi-static.mihoyo.com",
                        "sg-public-api-static.hoyoverse.com", "wiki.biligame.com") ||
                    step.request.method != "GET" || e.httpCode !in setOf(502, 503, 504) ||
                    e.retryAfterPresent || remaining < 900L
                ) throw e
                delay(250)
                attempt()
            }
        }
        val remaining = timeout - (System.nanoTime() - started) / 1_000_000L
        val state = when {
            !options.pages -> "disabled"
            requested == 0 -> "snippets_requested"
            else -> "reading_enabled"
        }
        val read = !ticker && remaining > 0 && requested > 0
        val plan = review.plan(results, if (read) requested else 0)
        val notes = plan.pending.pageNotes + state
        val skip = when {
            plan.pending.results.isEmpty() -> "no_results"
            ticker -> "structured_only"
            requested == 0 -> state
            remaining <= 0 -> "budget_exhausted"
            else -> null
        }
        if (skip != null) return finishEvidence(results, filters, limit, (notes + skip).distinct())
        val enriched = enrichPages(plan.pending, query, requested, minOf(remaining, 4000L), owner, permit)
        val checked = plan.verify(enriched)
        return finishEvidence(checked, filters, limit, checked.pageNotes + state)
    }

    /** The model supplies a topic, never a destination. Recheck the raw
     * command and current provider grant before making a single anonymous GET.
     * Unlike a citation read, this can be the first admitted request. */
    internal suspend fun readUserPage(
        settings: SearchSettings, query: String, userText: String?, filters: SearchFilters,
        owner: DispatchPermit?, permit: DispatchPermit,
        direct: (Request) -> Boolean = PublicPages::directAllowed,
        load: suspend (Request, String) -> PublicPages.Extraction = { request, focus ->
            execute(PublicPages.client, request, 4000, owner, permit) { PublicPages.parse(it, focus) }
        },
    ): SearchResponse = withPermits(owner, permit) {
        val notes = mutableListOf("user_link")
        fun empty(reason: String, attempts: Int = 0) =
            SearchResponse(emptyList(), query, 0, pagesAttempted = attempts, pageNotes = notes + reason)
        if (settings.adapter != SearchAdapter.AGGREGATE || !settings.isConfigured) return@withPermits empty("unsupported_provider")
        if (!settings.aggregate.pages) return@withPermits empty("disabled")
        notes += "reading_enabled"
        val request = UserPage.requested(userText) ?: return@withPermits empty("link_unavailable")
        if (filters.site != null || filters.after != null || filters.before != null || filters.language != null ||
            filters.readSource != null || filters.readPages == 0 || !TurnSearchPolicy.permitsQuery(query, null, false) ||
            "://" in query) return@withPermits empty("link_unavailable")
        if (!direct(request)) return@withPermits empty("proxy")
        val topic = UserPage.topicAfterLink(userText.orEmpty(), request)
        val focus = if (query.equals("summary", true)) topic else query
        var attempts = 0
        val page = withTimeoutOrNull(4000) {
            pageSlots.withPermit {
                attempts++
                try {
                    load(request, focus)
                } catch (e: SearchException) {
                    PublicPages.Extraction(reason = e.kind.name.lowercase())
                }
            }
        } ?: return@withPermits empty("timeout", attempts)
        val body = page.excerpt ?: return@withPermits empty(page.reason ?: "link_unverified", attempts)
        val row = SearchResult(request.url.host, request.url.toString(), SearchEvidence.excerpt(body, focus, 500),
            publishedAt = page.publishedAt, bodyExcerpt = body)
        if (page.fromTable) notes += "table_row"
        SearchResponse(listOf(row), focus.ifBlank { query }, 1, pagesAttempted = attempts,
            pageNotes = (notes + (page.reason ?: "page_read")).distinct())
    }

    // Only previously returned rows in the same turn are eligible. A model
    // supplies a citation ID, never a target URL. Reuse the existing search
    // grant and active permission, including when the owner is stopped.
    internal suspend fun readCitation(
        settings: SearchSettings, query: String, filters: SearchFilters,
        previous: List<SearchResult>, registry: SearchSources.CitationRegistry,
        owner: DispatchPermit?, permit: DispatchPermit,
    ): SearchResponse = withPermits(owner, permit) {
        val row = previous.firstOrNull { filters.readSource != null && registry.idFor(it.url) == filters.readSource }
        val note = when {
            settings.adapter != SearchAdapter.AGGREGATE || !settings.isConfigured -> "unsupported_provider"
            !settings.aggregate.pages -> "disabled"
            row == null || !permit.hasAdmittedFirst -> "unknown_citation"
            !TurnSearchPolicy.permitsQuery(query, null, false) -> "query_withheld"
            !filters.copy(deferUnknownDates = true).allows(row) -> "filtered_citation"
            else -> null
        }
        val selected = SearchResponse(listOfNotNull(row), query, pageNotes = listOf("reading_enabled"))
        when {
            note != null -> SearchResponse(emptyList(), query, pageNotes = listOf(note))
            row?.bodyExcerpt != null -> finishEvidence(selected, filters, 1, listOf("existing_excerpt", "reading_enabled"))
            else -> finishEvidence(enrichPages(selected, query, 1, 4000, owner, permit), filters, 1)
        }
    }

    /** Never let a deferred date check leak undated rows into the final prompt.
     * Updated dates, event times and retrieval times cannot prove publication. */
    internal fun finishEvidence(
        response: SearchResponse, filters: SearchFilters, limit: Int,
        notes: List<String> = response.pageNotes,
    ): SearchResponse {
        val strict = filters.copy(deferUnknownDates = false)
        val final = response.results.filter { strict.allows(it) }
        val extra = if (final.size < response.results.size && (filters.after != null || filters.before != null)) {
            buildList {
                add("date_unverified_or_outside_range")
                if (response.results.any { it.publishedAt == null }) add("publication_unknown")
                if (response.results.any { it.publishedAt != null && !strict.allows(it) }) add("outside_range")
            }
        } else emptyList()
        return SearchResponse(final.take(limit).map { it.copy(sourceExcerpt = null) },
            response.executedQuery, response.candidateCount, response.channels, response.pagesAttempted, notes + extra)
    }

    private val pageSlots = Semaphore(3)

    internal suspend fun enrichPages(
        response: SearchResponse, query: String, requested: Int, budget: Long,
        owner: DispatchPermit?, permit: DispatchPermit?,
        load: suspend (Request, Long) -> PublicPages.Extraction = { request, remaining ->
            execute(PublicPages.client, request, remaining, owner, permit) { PublicPages.parse(it, query) }
        },
        direct: (Request) -> Boolean = PublicPages::directAllowed,
    ): SearchResponse = coroutineScope {
        val started = System.nanoTime()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val jobs = linkedMapOf<Int, Request>()
        val notes = response.pageNotes.toMutableList()
        val rows = response.results.map { it.copy(sourceExcerpt = null) }.toMutableList()
        var slots = requested.coerceIn(0, 5)
        for ((index, row) in response.results.withIndex()) {
            if (slots == 0) break
            val article = row.sourceExcerpt?.takeIf { it.isNotBlank() }
            if (article != null) {
                rows[index] = rows[index].copy(bodyExcerpt = SearchEvidence.excerpt(article, query, 700), excerptFromFeed = true)
                notes += "source_article"
                slots--
                continue
            }
            val request = PublicPages.request(row.url)
            if (request == null) {
                notes += if (SearchSources.domainOf(row.url) == "cdn.jsdelivr.net") "structured_only" else "ineligible_url"
                continue
            }
            // A blocked route never spends a page slot. A later index may
            // already have supplied text, including on proxied networks.
            if (!direct(request)) {
                notes += "proxy"
                continue
            }
            jobs[index] = request
            slots--
        }
        val updates = jobs.map { (index, request) ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                val remaining = budget - (System.nanoTime() - started) / 1_000_000L
                val parsed = withTimeoutOrNull(remaining) {
                    pageSlots.withPermit {
                        try {
                            attempts.incrementAndGet()
                            load(request, remaining)
                        } catch (e: SearchException) {
                            PublicPages.Extraction(reason = e.kind.name.lowercase())
                        }
                    }
                } ?: PublicPages.Extraction(reason = "timeout")
                index to parsed
            }
        }.awaitAll()
        for ((index, page) in updates) {
            val row = rows[index]
            rows[index] = row.copy(bodyExcerpt = page.excerpt, publishedAt = page.publishedAt ?: row.publishedAt)
            if (page.fromTable) notes += "table_row"
            notes += page.reason ?: "page_read"
        }
        SearchResponse(rows, response.executedQuery, response.candidateCount, response.channels, attempts.get(), notes.distinct())
    }

    private suspend fun fetch(
        client: OkHttpClient,
        request: Request,
        timeoutMs: Long,
        dispatchPermit: DispatchPermit?,
        searchPermit: DispatchPermit?,
        decode: (String) -> List<SearchResult>,
    ): List<SearchResult> = execute(client, request, timeoutMs, dispatchPermit, searchPermit) {
        decode(readResponse(it))
    }

    private suspend fun <T> execute(
        client: OkHttpClient,
        request: Request,
        timeoutMs: Long,
        dispatchPermit: DispatchPermit?,
        searchPermit: DispatchPermit?,
        parse: (Response) -> T,
    ): T {
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            val callback = object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    // OkHttp also cancels its own Call on callTimeout. An
                    // active coroutine still needs that failure (or it hangs).
                    // User cancellation is already handled by isActive and
                    // invokeOnCancellation above.
                    continuation.resumeWithException(ioFailure(e, reading = false))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { parse(it) }
                    }
                    if (!continuation.isActive) return
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { error ->
                            continuation.resumeWithException(
                                when (error) {
                                    is SearchException -> error
                                    is IOException -> ioFailure(error, reading = true)
                                    else -> SearchException(
                                        "Search service returned unreadable data.",
                                        SearchErrorKind.BAD_RESPONSE,
                                    )
                                },
                            )
                        },
                    )
                }
            }
            // Actual enqueue must hold both the run's permission and the
            // independently revocable search permission. A denied child must
            // not mark the parent admitted. Neither lock spans network I/O.
            var childDenial: DispatchOutcome<Unit>? = null
            val admission = dispatchIfAllowed(dispatchPermit) {
                val child = dispatchIfAllowed(searchPermit) {
                    if (!continuation.isActive) null else {
                        call.enqueue(callback)
                        Unit
                    }
                }
                if (child is DispatchOutcome.Opened) Unit else {
                    childDenial = child
                    null
                }
            }
            when (childDenial ?: admission) {
                is DispatchOutcome.Opened -> Unit
                DispatchOutcome.Paused -> if (continuation.isActive) {
                    continuation.cancel(DispatchPausedException())
                }
                else -> if (continuation.isActive) {
                    continuation.cancel(CancellationException("The request permission was revoked."))
                }
            }
        }
    }

    internal fun ioFailure(e: IOException, reading: Boolean): SearchException {
        val timedOut = e is SocketTimeoutException || e is InterruptedIOException
        return if (timedOut) {
            SearchException(
                if (reading) "Timed out while reading the search service response." else "The search request timed out.",
                SearchErrorKind.TIMEOUT,
            )
        } else {
            SearchException(
                if (reading) "Could not read the search service response." else "Could not reach the search service.",
                SearchErrorKind.NETWORK,
            )
        }
    }

    private fun readResponse(response: Response): String {
        if (!response.isSuccessful) {
            val kind = when (response.code) {
                401, 403 -> SearchErrorKind.UNAUTHORIZED
                402 -> SearchErrorKind.INSUFFICIENT_BALANCE
                429 -> SearchErrorKind.RATE_LIMITED
                else -> SearchErrorKind.BAD_RESPONSE
            }
            val message = when (kind) {
                SearchErrorKind.UNAUTHORIZED -> "Search service rejected the API key."
                SearchErrorKind.INSUFFICIENT_BALANCE ->
                    "Search service account has insufficient balance."
                SearchErrorKind.RATE_LIMITED -> "Search service rate limit reached."
                else -> "Search service returned HTTP ${response.code}."
            }
            throw SearchException(message, kind, httpCode = response.code,
                retryAfterPresent = response.header("Retry-After") != null)
        }
        return readBounded(response.body)
    }

    private fun buildRequest(settings: SearchSettings, key: String?, query: String, filters: SearchFilters): Request {
        val base = SearchEndpoint.validOrNull(settings.endpoint, settings.allowInsecureHttp)
            ?: throw SearchException("Search endpoint is invalid.", SearchErrorKind.INVALID_ENDPOINT)
        val max = settings.maxResults.coerceIn(1, settings.adapter.resultLimit)
        val builder = Request.Builder()
            .header("Accept", "application/json")
            .header("User-Agent", "LightChat-Android")
        return when (settings.adapter) {
            SearchAdapter.AGGREGATE, SearchAdapter.FREE, SearchAdapter.MWMBL -> error("Anonymous requests use the fixed route plan.")
            SearchAdapter.TAVILY -> {
                if (key != null) builder.header("Authorization", "Bearer $key")
                val payload = buildJsonObject {
                    if (key != null) put("api_key", key)
                    put("query", query)
                    put("max_results", max)
                    put("search_depth", "basic")
                }
                builder.url(base)
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            }

            SearchAdapter.BRAVE -> {
                if (key != null) builder.header("X-Subscription-Token", key)
                val url = base.newBuilder()
                    .setQueryParameter("q", query)
                    .setQueryParameter("count", max.toString())
                    .build()
                builder.url(url).get().build()
            }

            SearchAdapter.DEEPSEEK -> {
                if (key != null) builder.header("Authorization", "Bearer $key")
                val payload = buildJsonObject {
                    put("query", query)
                    put("count", max)
                    if (filters.needContent) put("need_content", true)
                }
                builder.url(base)
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            }

            SearchAdapter.EXA -> {
                if (key != null) builder.header("x-api-key", key)
                val payload = buildJsonObject {
                    put("query", query)
                    put("type", "auto")
                    put("numResults", max)
                    put("contents", buildJsonObject {
                        put("text", buildJsonObject { put("maxCharacters", 1200) })
                    })
                }
                builder.url(base).post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
            }
            SearchAdapter.BING -> {
                // Bing's public RSS results need no account or key; the paid
                // Web Search API this adapter used before was retired.
                builder.header("Accept", "application/rss+xml, application/xml, text/xml")
                builder.cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
                val han = filters.language == "zh" || (filters.language == null && query.any { it in '\u3400'..'\u9fff' })
                val language = if (han) "zh-hans" else filters.language
                if (han) builder.header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                else if (language != null) builder.header("Accept-Language", language)
                val url = base.newBuilder()
                    .setQueryParameter("q", query)
                    .setQueryParameter("format", "rss")
                    .setQueryParameter("count", (max * 3).coerceIn(10, if (max > 8) 48 else 24).toString())
                    .apply {
                        if (language != null && base.queryParameter("setlang") == null) setQueryParameter("setlang", language)
                    }
                    .build()
                builder.url(url).get().build()
            }

            SearchAdapter.SEARXNG -> {
                if (key != null) builder.header("Authorization", "Bearer $key")
                val url = base.newBuilder()
                    .setQueryParameter("q", query)
                    .setQueryParameter("format", "json")
                    .build()
                builder.url(url).get().build()
            }

            SearchAdapter.CUSTOM_JSON -> {
                if (key != null) builder.header("Authorization", "Bearer $key")
                val payload = buildJsonObject {
                    put("query", query)
                    put("max_results", max)
                }
                builder.url(base)
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            }
        }
    }

    private fun readBounded(body: ResponseBody): String {
        val source = body.source()
        source.request(MAX_RESPONSE_BYTES + 1L)
        if (source.buffer.size > MAX_RESPONSE_BYTES) {
            throw SearchException("Search response was too large.", SearchErrorKind.RESPONSE_TOO_LARGE)
        }
        return source.readUtf8()
    }

    private fun parseResults(
        bodyText: String, maxResults: Int, adapter: SearchAdapter, query: String,
        filters: SearchFilters, review: CandidateReview? = null, count: (Int) -> Unit,
    ): List<SearchResult> {
        val root = try {
            Json.parseToJsonElement(bodyText)
        } catch (_: Exception) {
            throw SearchException("Search service returned unreadable data.", SearchErrorKind.BAD_RESPONSE)
        }
        val obj = root as? JsonObject
            ?: throw SearchException("Search service returned unreadable data.", SearchErrorKind.BAD_RESPONSE)
        val error = obj["error"]
        if (error != null && error !is kotlinx.serialization.json.JsonNull &&
            error.toString() !in setOf("false", "0", "\"\"")) {
            val code = ((error as? JsonObject)?.get("code") ?: obj["code"]) as? JsonPrimitive
            val kind = when (code?.content?.lowercase()) {
                "429", "rate_limit_exceeded", "rate_limit" -> SearchErrorKind.RATE_LIMITED
                "401", "403", "invalid_api_key" -> SearchErrorKind.UNAUTHORIZED
                "402", "insufficient_balance" -> SearchErrorKind.INSUFFICIENT_BALANCE
                else -> SearchErrorKind.BAD_RESPONSE
            }
            throw SearchException("Search service could not complete the request.", kind)
        }
        val array = findResultsArray(obj)
        if (array == null) {
            val safeError = (obj["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: (obj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (!safeError.isNullOrBlank()) {
                throw SearchException("Search service could not complete the request.", SearchErrorKind.BAD_RESPONSE)
            }
            throw SearchException("Search service returned no result list.", SearchErrorKind.BAD_RESPONSE)
        }
        count(array.size)
        val deep = adapter == SearchAdapter.DEEPSEEK
        val parsed = mutableListOf<SearchResult>()
        for (element in array.take(100)) {
            val item = element as? JsonObject ?: continue
            val rawUrl = firstString(item, "url", "link", "href") ?: continue
            val cleanUrl = SearchEvidence.publicUrl(rawUrl) ?: continue
            val host = cleanUrl.toHttpUrlOrNull()?.host.orEmpty()
            val title = plainText(firstString(item, "title", "name") ?: host)
                .ifBlank { host }
                .take(160)
            if (title.isBlank()) continue
            val fields = when {
                deep && filters.needContent -> arrayOf("summary", "snippet", "description")
                deep -> arrayOf("summary", "snippet", "description", "content")
                else -> arrayOf("content", "summary", "description", "snippet", "text", "excerpt")
            }
            val summary = plainText(firstString(item, *fields).orEmpty().take(16_384))
            val snippet = if (deep) SearchEvidence.excerpt(summary, query, 850) else summary.take(500)
            val original = if (deep && filters.needContent) firstString(item, "content")?.let {
                SearchEvidence.excerpt(plainText(it.take(96_000)), query, 700)
            }?.takeIf { it.isNotBlank() } else null
            if (deep && snippet.isBlank() && original == null) continue
            val date = SearchFilters.publication(firstString(item, "date", "published_date", "publishedDate", "published_at", "publishedDateTime"))
            val language = firstString(item, "language", "lang")?.lowercase()
                ?.takeIf { it.matches(Regex("""[a-z]{2,3}(?:-[a-z]{2,8})?""")) }
            val score = if (deep) (item["rerank_score"] as? JsonPrimitive)?.content
                ?.toDoubleOrNull()?.takeIf { it in 0.0..3.0 } else null
            val authority = if (deep) (item["authority"] as? JsonPrimitive)?.content
                ?.toIntOrNull()?.takeIf { it in 0..4 } else null
            val row = SearchResult(title, cleanUrl, snippet, date, language, score, authority, original)
            review?.observe("SearXNG", row)
            if (filters.allows(row, providerLanguageFilter = deep)) parsed += row
        }
        return if (deep) SearchEvidence.top(parsed, query, maxResults) else SearchSources.dedupe(parsed).take(maxResults)
    }

    private fun findResultsArray(obj: JsonObject): JsonArray? {
        val candidates = buildList {
            (obj["results"] as? JsonArray)?.let(::add)
            val web = obj["web"] as? JsonObject
            (web?.get("results") as? JsonArray)?.let(::add)
            val data = obj["data"] as? JsonObject
            (data?.get("results") as? JsonArray)?.let(::add)
            val dataWeb = data?.get("web") as? JsonObject
            (dataWeb?.get("results") as? JsonArray)?.let(::add)
            (obj["webResults"] as? JsonArray)?.let(::add)
            (obj["items"] as? JsonArray)?.let(::add)
        }
        return candidates.firstOrNull { it.isNotEmpty() } ?: candidates.firstOrNull()
    }

    private fun firstString(obj: JsonObject, vararg names: String): String? {
        for (name in names) {
            val value = obj[name] as? JsonPrimitive ?: continue
            if (value.isString) {
                val text = value.content.trim()
                if (text.isNotEmpty()) return text
            }
        }
        return null
    }

    private fun plainText(value: String): String {
        val withoutTags = value.replace(Regex("<[^>]{0,200}>"), " ")
        val decoded = withoutTags
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
        return decoded
            .replace(Regex("""[\u0000-\u001F\u007F]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_RESPONSE_BYTES = 1_000_000L
    }
}
