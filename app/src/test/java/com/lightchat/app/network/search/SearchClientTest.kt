package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import com.lightchat.app.model.SearchSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SearchClientTest {

    private lateinit var server: MockWebServer
    private lateinit var baseClient: OkHttpClient
    private lateinit var client: SearchClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseClient = OkHttpClient()
        client = SearchClient(baseClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
        baseClient.dispatcher.executorService.shutdown()
        baseClient.connectionPool.evictAll()
    }

    private fun settings(
        adapter: SearchAdapter = SearchAdapter.SEARXNG,
        endpoint: String = server.url("/search").toString(),
        hasApiKey: Boolean = true,
        endpointValid: Boolean = true,
        allowInsecureHttp: Boolean = true,
        maxResults: Int = 5,
        timeoutSeconds: Int = 10,
    ): SearchSettings = SearchSettings(
        adapter = adapter,
        endpoint = endpoint,
        hasApiKey = hasApiKey,
        endpointValid = endpointValid,
        allowInsecureHttp = allowInsecureHttp,
        maxResults = maxResults,
        timeoutSeconds = timeoutSeconds,
    )

    private fun search(
        settings: SearchSettings,
        apiKey: String? = "test-search-key-123",
        query: String = "kotlin",
    ): List<SearchResult> = runBlocking {
        withTimeout(15_000) { client.search(settings, apiKey, query) }
    }

    private fun expectSearchError(
        settings: SearchSettings,
        apiKey: String? = "test-search-key-123",
        query: String = "kotlin",
    ): SearchException {
        try {
            search(settings, apiKey, query)
        } catch (error: SearchException) {
            return error
        }
        throw AssertionError("Expected SearchException")
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            ?: throw AssertionError("Expected an HTTP request")

    private fun jsonResponse(body: String, status: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

    private fun jsonBody(recorded: RecordedRequest): JsonObject =
        Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject

    private fun queryParameter(recorded: RecordedRequest, name: String): String? {
        val url = "http://localhost${recorded.path}".toHttpUrl()
        return url.queryParameter(name)
    }

    @Test
    fun tavilyUsesPostAndSendsKeyInHeaderAndBody() {
        server.enqueue(
            jsonResponse(
                """{"results":[{"title":"Kotlin","url":"https://kotlinlang.org/docs","content":"<p>Docs &amp; guide</p>"}]}"""
            )
        )

        val results = search(settings(adapter = SearchAdapter.TAVILY), "tvly-secret-1", "kotlin coroutines")

        assertEquals(
            listOf(SearchResult("Kotlin", "https://kotlinlang.org/docs", "Docs & guide")),
            results,
        )
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/search", recorded.path)
        assertEquals("Bearer tvly-secret-1", recorded.getHeader("Authorization"))
        assertEquals("LightChat-Android", recorded.getHeader("User-Agent"))
        assertEquals("application/json", recorded.getHeader("Accept"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))

        val payload = jsonBody(recorded)
        assertEquals("tvly-secret-1", payload.getValue("api_key").jsonPrimitive.content)
        assertEquals("kotlin coroutines", payload.getValue("query").jsonPrimitive.content)
        assertEquals("5", payload.getValue("max_results").jsonPrimitive.content)
        assertEquals("basic", payload.getValue("search_depth").jsonPrimitive.content)
    }

    @Test
    fun braveUsesGetWithSubscriptionTokenAndEncodedQueryParameters() {
        val query = "kotlin 协程 & c++"
        server.enqueue(
            jsonResponse("""{"web":{"results":[{"title":"A","url":"https://example.com/a","description":"desc"}]}}""")
        )

        val results = search(settings(adapter = SearchAdapter.BRAVE, maxResults = 7), "brave-secret-2", query)

        assertEquals(
            listOf(SearchResult("A", "https://example.com/a", "desc")),
            results,
        )
        val recorded = takeRequest()
        val path = recorded.path.orEmpty()
        assertEquals("GET", recorded.method)
        assertEquals(0L, recorded.body.size)
        assertTrue(path.startsWith("/search?"))
        assertEquals("brave-secret-2", recorded.getHeader("X-Subscription-Token"))
        assertNull(recorded.getHeader("Authorization"))
        assertEquals(query, queryParameter(recorded, "q"))
        assertEquals("7", queryParameter(recorded, "count"))
        assertFalse("Query must be URL-encoded: $path", path.contains(" "))
        assertFalse("Query must be URL-encoded: $path", path.contains("c++"))
    }

    @Test
    fun deepSeekUsesBearerAndCountAndReadsSummary() {
        server.enqueue(
            jsonResponse(
                """{"results":[{"title":"DeepSeek result","url":"https://example.com/ds","snippet":"short","summary":"long\nsummary","content":""}]}"""
            )
        )

        val results = search(
            settings(adapter = SearchAdapter.DEEPSEEK, maxResults = 3),
            "ds-secret",
            "deepseek release",
        )

        assertEquals(
            listOf(SearchResult("DeepSeek result", "https://example.com/ds", "long summary")),
            results,
        )
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("Authorization", "Bearer ds-secret", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-apikey"))
        val payload = jsonBody(recorded)
        assertEquals(setOf("query", "count"), payload.keys)
        assertEquals("deepseek release", payload.getValue("query").jsonPrimitive.content)
        assertEquals("3", payload.getValue("count").jsonPrimitive.content)
    }

    @Test
    fun exaRequestsBoundedTextAndParsesEvidence() {
        server.enqueue(jsonResponse("""{"results":[{"title":"Docs","url":"https://example.org/doc","text":"A grounded paragraph"}]}"""))
        val results = search(settings(adapter = SearchAdapter.EXA, maxResults = 3), query = "public query")
        assertEquals("A grounded paragraph", results.single().snippet)
        val req = takeRequest()
        assertEquals("POST", req.method)
        assertEquals("test-search-key-123", req.getHeader("x-api-key"))
        assertNull(req.getHeader("Authorization"))
        val body = jsonBody(req)
        assertEquals("public query",body["query"]!!.jsonPrimitive.content)
        assertEquals("3",body["numResults"]!!.jsonPrimitive.content)
        assertTrue(body["contents"].toString().contains("\"maxCharacters\":1200"))
    }

    @Test
    fun bingRssUsesGetWithoutApiKeyAndParsesItems() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/rss+xml; charset=utf-8")
                .setBody(
                    """<?xml version="1.0" encoding="utf-8"?>
                    <rss version="2.0"><channel><title>Bing</title>
                    <item><title>Bing result &amp; more</title>
                    <link>https://example.com/bing?a=1&amp;b=2</link>
                    <description><![CDATA[<p>grounded <b>passage</b></p>]]></description></item>
                    <item><title>Duplicate</title><link>https://example.com/bing?a=1&amp;b=2</link>
                    <description>ignored</description></item>
                    </channel></rss>"""
                )
        )

        val results = search(
            settings(
                adapter = SearchAdapter.BING,
                endpoint = server.url("/search").toString(),
                hasApiKey = false,
                maxResults = 4,
            ),
            apiKey = null,
            query = "bing rss",
        )

        assertEquals(
            listOf(SearchResult("Bing result & more", "https://example.com/bing?a=1&b=2", "grounded passage")),
            results,
        )
        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals(0L, recorded.body.size)
        assertNull(recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("x-apikey"))
        assertTrue(recorded.path.orEmpty().startsWith("/search?"))
        assertEquals("rss", queryParameter(recorded, "format"))
        assertEquals("12", queryParameter(recorded, "count"))
        assertTrue(recorded.getHeader("Cache-Control").orEmpty().contains("no-cache"))
        assertEquals("bing rss", queryParameter(recorded, "q"))
    }

    @Test
    fun searxngUsesGetWithoutKeyAndRequestsJsonFormat() {
        server.enqueue(
            jsonResponse("""{"results":[{"title":"R","url":"https://example.com/r","content":"c"}]}""")
        )

        val results = search(settings(adapter = SearchAdapter.SEARXNG), apiKey = null, query = "kotlin docs")

        assertEquals(listOf(SearchResult("R", "https://example.com/r", "c")), results)
        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals(0L, recorded.body.size)
        assertTrue(recorded.path.orEmpty().startsWith("/search?"))
        assertNull(recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("X-Subscription-Token"))
        assertEquals("kotlin docs", queryParameter(recorded, "q"))
        assertEquals("json", queryParameter(recorded, "format"))
    }

    @Test
    fun searxngSendsBearerOnlyWhenAKeyIsProvided() {
        server.enqueue(jsonResponse("""{"results":[]}"""))

        assertEquals(
            emptyList<SearchResult>(),
            search(settings(adapter = SearchAdapter.SEARXNG), apiKey = "searx-key", query = "kotlin"),
        )
        val recorded = takeRequest()
        assertEquals("Bearer searx-key", recorded.getHeader("Authorization"))
    }

    @Test
    fun customJsonPostsQueryAndMaxResultsWithOptionalBearer() {
        server.enqueue(
            jsonResponse("""{"items":[{"title":"I","url":"https://example.com/i","snippet":"s"}]}""")
        )

        val results = search(
            settings(adapter = SearchAdapter.CUSTOM_JSON, maxResults = 3),
            "custom-key-3",
            "my query",
        )

        assertEquals(listOf(SearchResult("I", "https://example.com/i", "s")), results)
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/search", recorded.path)
        assertEquals("Bearer custom-key-3", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))

        val payload = jsonBody(recorded)
        assertEquals(setOf("query", "max_results"), payload.keys)
        assertEquals("my query", payload.getValue("query").jsonPrimitive.content)
        assertEquals("3", payload.getValue("max_results").jsonPrimitive.content)
    }

    @Test
    fun customJsonOmitsAuthorizationWithoutKey() {
        server.enqueue(jsonResponse("""{"results":[]}"""))

        val results = search(settings(adapter = SearchAdapter.CUSTOM_JSON), apiKey = null, query = "my query")

        assertEquals(emptyList<SearchResult>(), results)
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertNull(recorded.getHeader("Authorization"))
        assertEquals(setOf("query", "max_results"), jsonBody(recorded).keys)
    }

    @Test
    fun httpFailuresMapToExpectedErrorKindsWithoutLeakingTheKey() {
        val cases = listOf(
            401 to SearchErrorKind.UNAUTHORIZED,
            403 to SearchErrorKind.UNAUTHORIZED,
            402 to SearchErrorKind.INSUFFICIENT_BALANCE,
            429 to SearchErrorKind.RATE_LIMITED,
            400 to SearchErrorKind.BAD_RESPONSE,
            404 to SearchErrorKind.BAD_RESPONSE,
            500 to SearchErrorKind.BAD_RESPONSE,
            503 to SearchErrorKind.BAD_RESPONSE,
        )
        for ((status, kind) in cases) {
            server.enqueue(jsonResponse("""{"error":"secret-key-should-not-leak"}""", status))

            val failure = expectSearchError(settings(adapter = SearchAdapter.SEARXNG), "search-key-abc", "kotlin")

            assertEquals("HTTP $status kind", kind, failure.kind)
            assertFalse(
                "HTTP $status leaked body into message",
                failure.message.orEmpty().contains("secret-key-should-not-leak"),
            )
            assertFalse(
                "HTTP $status leaked key into message",
                failure.message.orEmpty().contains("search-key-abc"),
            )
            takeRequest()
        }
    }

    @Test
    fun redirectsAreNotFollowedSoCredentialsCannotBeForwarded() {
        val target = MockWebServer()
        target.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", target.url("/stolen").toString())
                    .setBody("redirect"),
            )

            val failure = expectSearchError(settings(adapter = SearchAdapter.TAVILY), "tvly-secret")

            assertEquals(SearchErrorKind.BAD_RESPONSE, failure.kind)
            assertEquals("Search service returned HTTP 302.", failure.message)
            takeRequest()
            assertEquals(0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    @Test
    fun responseLargerThanOneMegabyteIsRejectedAsTooLargeBeforeParsing() {
        server.enqueue(jsonResponse("x".repeat(1_000_001)))

        val failure = expectSearchError(settings())

        assertEquals(SearchErrorKind.RESPONSE_TOO_LARGE, failure.kind)
        assertEquals("Search response was too large.", failure.message)
        takeRequest()
    }

    @Test
    fun responseAtOneMegabyteIsAccepted() {
        val prefix = """{"results":[]}"""
        val body = prefix + " ".repeat(1_000_000 - prefix.length)
        assertEquals(1_000_000, body.length)
        server.enqueue(jsonResponse(body))

        assertEquals(emptyList<SearchResult>(), search(settings()))
        takeRequest()
    }

    @Test
    fun malformedOrUnexpectedBodiesAreBadResponseWithoutLeakingContent() {
        val cases = listOf(
            "not json" to "unreadable",
            "[]" to "unreadable",
            "{}" to "no result list",
            """{"results":"not-an-array"}""" to "no result list",
            """{"error":"sensitive-backend-detail"}""" to "could not complete",
            """{"message":"sensitive-backend-detail"}""" to "could not complete",
        )
        for ((body, messagePart) in cases) {
            server.enqueue(jsonResponse(body))

            val failure = expectSearchError(settings())

            assertEquals("Body: $body", SearchErrorKind.BAD_RESPONSE, failure.kind)
            assertTrue(
                "Body: $body message: ${failure.message}",
                failure.message.orEmpty().contains(messagePart),
            )
            assertFalse(
                "Body: $body leaked backend detail",
                failure.message.orEmpty().contains("sensitive-backend-detail"),
            )
            takeRequest()
        }
    }

    @Test
    fun htmlTagsEntitiesAndControlCharactersAreCleaned() {
        server.enqueue(
            jsonResponse(
                """{"results":[
                    {"title":"  <b>Hello</b> &amp; <i>World</i>\n ","url":"https://example.com/a","content":"<p>First</p>&nbsp;&nbsp;<b>Second</b> &lt;tag&gt; &quot;q&quot; &#39;s&#39;"},
                    {"title":"<script>alert(1)</script>","url":"https://example.com/b","content":"  \n\t "}
                ]}"""
            )
        )

        val results = search(settings())

        assertEquals(
            listOf(
                SearchResult("Hello & World", "https://example.com/a", "First Second <tag> \"q\" 's'"),
                SearchResult("alert(1)", "https://example.com/b", ""),
            ),
            results,
        )
        takeRequest()
    }

    @Test
    fun duplicateAndUnsafeUrlsAreDroppedAndFieldAliasesAreUsed() {
        server.enqueue(
            jsonResponse(
                """{"results":[
                    {"title":"One","url":"https://example.com/a#one","content":"first"},
                    {"title":"Two","url":"https://example.com/a#two","content":"dup"},
                    {"title":"Three","link":"https://example.com/b","description":"via link"},
                    {"title":"Four","href":"https://example.com/c","snippet":"via href"},
                    {"title":"Five","url":"ftp://example.com/file","content":"ftp"},
                    {"title":"Six","url":"https://user:pass@example.com/d","content":"creds"},
                    {"title":"Seven","url":"javascript:alert(1)","content":"js"},
                    {"name":"Eight","url":"https://example.com/e","text":"via name"},
                    "junk",
                    {"title":"NoUrl"},
                    {"title":123,"url":"https://example.com/f"},
                    {"title":"/bad","url":"https://example.com/g"}
                ]}"""
            )
        )

        val results = search(settings(maxResults = 5))

        assertEquals(
            listOf(
                SearchResult("One", "https://example.com/a", "first"),
                SearchResult("Three", "https://example.com/b", "via link"),
                SearchResult("Four", "https://example.com/c", "via href"),
                SearchResult("Eight", "https://example.com/e", "via name"),
                SearchResult("example.com", "https://example.com/f", ""),
            ),
            results,
        )
        takeRequest()
    }

    @Test
    fun alternativeResultContainerShapesAreSupported() {
        val shapes = listOf(
            """{"data":{"results":[{"title":"X","url":"https://example.com/x","content":"c"}]}}""",
            """{"data":{"web":{"results":[{"title":"X","url":"https://example.com/x","content":"c"}]}}}""",
            """{"items":[{"title":"X","url":"https://example.com/x","excerpt":"c"}]}""",
        )
        for (body in shapes) {
            server.enqueue(jsonResponse(body))

            assertEquals(
                listOf(SearchResult("X", "https://example.com/x", "c")),
                search(settings()),
            )
            takeRequest()
        }
    }

    @Test
    fun maxResultsIsClampedToOneThroughEight() {
        server.enqueue(jsonResponse("""{"results":[]}"""))
        search(settings(adapter = SearchAdapter.TAVILY, maxResults = 0), "tvly-key", "q1")
        assertEquals("1", jsonBody(takeRequest()).getValue("max_results").jsonPrimitive.content)

        server.enqueue(jsonResponse("""{"web":{"results":[]}}"""))
        search(settings(adapter = SearchAdapter.BRAVE, maxResults = 99), "brave-key", "q2")
        assertEquals("8", queryParameter(takeRequest(), "count"))
    }

    @Test
    fun blankQueryReturnsEmptyListWithoutNetworkCall() {
        assertEquals(emptyList<SearchResult>(), search(settings(), query = "   "))
        assertEquals(emptyList<SearchResult>(), search(settings(), query = ""))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun misconfiguredSettingsFailBeforeAnyNetworkCall() {
        val configurations = listOf(
            settings(adapter = SearchAdapter.TAVILY, hasApiKey = false),
            settings(adapter = SearchAdapter.TAVILY, endpoint = "   ", hasApiKey = true),
            settings(adapter = SearchAdapter.SEARXNG, endpointValid = false),
        )
        for (configuration in configurations) {
            assertEquals(
                SearchErrorKind.NOT_CONFIGURED,
                expectSearchError(configuration, apiKey = null).kind,
            )
        }

        // A missing or blank key argument also counts as not configured for key adapters.
        val requiredKey = settings(adapter = SearchAdapter.TAVILY, hasApiKey = true)
        assertEquals(SearchErrorKind.NOT_CONFIGURED, expectSearchError(requiredKey, apiKey = null).kind)
        assertEquals(SearchErrorKind.NOT_CONFIGURED, expectSearchError(requiredKey, apiKey = "   ").kind)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun unusableEndpointFailsWithInvalidEndpointBeforeNetworkCall() {
        val configurations = listOf(
            settings(adapter = SearchAdapter.SEARXNG, endpoint = "ftp://example.com/search"),
            settings(adapter = SearchAdapter.SEARXNG, endpoint = "https://user:pass@example.com/search"),
            settings(adapter = SearchAdapter.SEARXNG, endpoint = "http://example.com/search", allowInsecureHttp = false),
            settings(adapter = SearchAdapter.SEARXNG, endpoint = "https://example.com/search#frag"),
        )
        for (configuration in configurations) {
            val failure = expectSearchError(configuration, apiKey = null)
            assertEquals(SearchErrorKind.INVALID_ENDPOINT, failure.kind)
            assertEquals("Search endpoint is invalid.", failure.message)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun transportFailureMapsToNetworkError() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val failure = expectSearchError(settings())

        assertEquals(SearchErrorKind.NETWORK, failure.kind)
        assertEquals("Could not reach the search service.", failure.message)
    }

    @Test
    fun searchDoesNotMutateTheSharedHttpClient() {
        server.enqueue(jsonResponse("""{"results":[]}"""))

        search(settings(timeoutSeconds = 1))
        takeRequest()

        assertEquals(0, baseClient.callTimeoutMillis)
        assertTrue(baseClient.followRedirects)
        assertTrue(baseClient.followSslRedirects)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
    }

    @Test
    fun callTimeoutBeforeHeadersReturnsSearchTimeoutRatherThanHanging() {
        // No headers arrive so OkHttp's call timeout cancels the call itself.
        // The helper's independent 15s watchdog must not be the first error.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val failure = expectSearchError(settings(timeoutSeconds = 5))
        assertEquals(SearchErrorKind.TIMEOUT, failure.kind)
        takeRequest()
    }

    @Test
    fun coroutineCancellationCancelsCallWithoutMappingToSearchError() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val observingClient = baseClient.newBuilder()
            .eventListener(object : EventListener() {
                override fun requestHeadersEnd(call: Call, request: okhttp3.Request) {
                    started.complete(Unit)
                }
                override fun canceled(call: Call) {
                    cancelled.complete(Unit)
                }
            })
            .build()
        val result = async {
            SearchClient(observingClient).search(settings(timeoutSeconds = 60), null, "cancel me")
        }
        withTimeout(5_000) { started.await() }
        result.cancel()
        withTimeout(5_000) { cancelled.await() }
        try {
            result.await()
            throw AssertionError("Cancelled search must not return success")
        } catch (expected: CancellationException) {
            assertTrue(result.isCancelled)
        }
    }

    @Test
    fun socketTimeoutMapsToTimeoutError() {
        val failure = client.ioFailure(java.net.SocketTimeoutException("slow"), reading = false)

        assertEquals(SearchErrorKind.TIMEOUT, failure.kind)
        assertEquals("The search request timed out.", failure.message)
    }

    @Test
    fun interruptedIoDuringReadMapsToTimeoutError() {
        val failure = client.ioFailure(java.io.InterruptedIOException("read timeout"), reading = true)

        assertEquals(SearchErrorKind.TIMEOUT, failure.kind)
        assertEquals("Timed out while reading the search service response.", failure.message)
    }
}
