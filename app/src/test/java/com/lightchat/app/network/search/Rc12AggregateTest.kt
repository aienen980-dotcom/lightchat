package com.lightchat.app.network.search

import com.lightchat.app.model.*
import com.lightchat.app.network.DispatchPermit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList

class Rc12AggregateTest {
    private val settings = SearchSettings(SearchAdapter.AGGREGATE, SearchAdapter.AGGREGATE.defaultEndpoint,
        maxResults = 30, timeoutSeconds = 5)
    private val web = """{"query":"LightChat","results":[{"title":"LightChat","url":"https://example.org/project?utm_source=test","content":"LightChat is a lightweight conversational tool."}]}"""
    private val wiki = """{"pages":[{"key":"LightChat","title":"LightChat","excerpt":"LightChat encyclopedia and project history."}]}"""
    private val sent = CopyOnWriteArrayList<Request>()
    private fun client(reply: (Request) -> Pair<Int, String>): SearchClient =
        SearchClient(OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            sent += r
            val (status, body) = reply(r)
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(body.toResponseBody()).build()
        }.build())

    @Test fun independentRequestsOverlapAndHonorGrants() = runBlocking {
        val entered = CountDownLatch(4)
        val service = client {
            entered.countDown()
            if (!entered.await(3, TimeUnit.SECONDS)) throw java.io.IOException("serial dispatch")
            when (it.url.host) {
                "api.mwmbl.org" -> 200 to web
                "en.wikipedia.org" -> 200 to wiki
                "www.bing.com" -> 429 to ""
                else -> 200 to web
            }
        }
        val options = AggregateOptions("https://search.example.org/search", bing = true)
        val reply = service.searchWithQuery(settings.copy(aggregate = options), "not-for-this-mode", "LightChat")
        assertEquals(4, sent.size)
        assertTrue(sent.all { it.isHttps && it.header("Authorization") == null && it.header("Cookie") == null })
        assertEquals(setOf("api.mwmbl.org","en.wikipedia.org","www.bing.com","search.example.org"), sent.map { it.url.host }.toSet())
        assertEquals(2, reply.results.size)
        assertEquals(3, reply.candidateCount)
        assertEquals(0, reply.pagesAttempted)
        assertEquals("https://example.org/project",reply.results.first().url)
        assertEquals(SearchErrorKind.RATE_LIMITED, reply.channels.single { it.name == "Bing" }.error)
        val tool = SearchPrompt.toolResult("LightChat",reply.results,source="aggregate",
            channels = reply.channels,registry = SearchSources.CitationRegistry())
        assertTrue(tool.contains("Bing=rate_limited"))
        assertTrue(tool.contains("[2] LightChat"))
        assertFalse(tool.contains("[3]"))
    }

    @Test fun longerThanGracePeriodDoesNotLoseSuccess() = runBlocking {
        val plans = FreeSearch.aggregate("OpenAI", SearchFilters()) {}
        val row = SearchResult("OpenAI","https://openai.com","News and releases from OpenAI")
        val reply = AggregateSearch.run(plans, "OpenAI", 1, SearchFilters(), 350, { 1 }) {
            if (it.isMwmbl) listOf(row) else awaitCancellation()
        }
        assertEquals(1,reply.results.size)
        assertTrue(reply.channels.single { it.name == "Wikipedia" }.cutoff)
    }

    @Test fun badResponseCannotBecomeZeroHits() = runBlocking {
        val service = client { if (it.url.host == "api.mwmbl.org") 200 to """{"query":"LightChat","results":[]}""" else 429 to "" }
        try {
            service.search(settings, null, "LightChat")
            fail()
        } catch (e: SearchException) {
            assertEquals(SearchErrorKind.RATE_LIMITED,e.kind)
            assertEquals(2,e.channels.size)
        }
        val zero = client { 200 to """{"query":"LightChat","results":[],"pages":[]}""" }
            .searchWithQuery(settings,null,"LightChat")
        assertEquals(0,zero.candidateCount)
        assertTrue(zero.channels.all { it.error == null })
    }

    @Test fun technicalQueriesAddGitHubWithCanonicalRepositoryUrlsOnly() = runBlocking {
        val reply = client {
            if (it.url.host == "api.github.com") 200 to """{"items":[
                {"full_name":"sample/Linux","html_url":"https://github.com/sample/Linux","description":"Linux project reference implementation."},
                {"full_name":"fake/Linux","html_url":"https://example.org","description":"Linux external mirror."}]}"""
            else 500 to ""
        }.searchWithQuery(settings, null, "Linux")
        assertEquals("https://github.com/sample/Linux",reply.results.single().url)
        assertEquals(3, sent.size)
    }

    @Test fun defaultSourcesDoNotAcquireExtraPermissions() = runBlocking {
        val response = client { if (it.url.host == "api.mwmbl.org") 200 to web else 200 to wiki }
            .searchWithQuery(settings, null, "LightChat", filters = SearchFilters(count=1, readPages=5))
        assertEquals(1,response.results.size)
        assertEquals(2,sent.size)
        assertEquals(0,response.pagesAttempted)
        val grant = settings.copy(aggregate = AggregateOptions(bing = true))
        sent.clear()
        client { 200 to "{}" }.searchWithQuery(grant, null, "api_key=sk-proj-123456789012345678901234567890")
        assertTrue(sent.isEmpty())
    }

    @Test fun servicePlansAreBoundedAndContextual() {
        fun names(q: String) = FreeSearch.aggregate(q,SearchFilters()) {}.map { it.name }.toSet()
        assertEquals(setOf("Gacha","BWIKI","Mwmbl"),names("原神 7.3 卡池"))
        assertEquals(setOf("Coinbase"),names("BTC USD price"))
        assertEquals(setOf("Mwmbl","Python"),names("Python 3.14 release notes"))
        assertEquals(setOf("Mwmbl"),names("Linux site:kernel.org"))
    }

    @Test fun rankingIsStableAndIndependentOfDuplicateIndexes() {
        val a = SearchResult("A","https://test.org/article/1","One")
        val b = SearchResult("B","https://test.org/article/2","Two")
        val groups = listOf(listOf(a,b,b),listOf(b.copy(url=b.url+"?utm_source=x")))
        val rows = AggregateSearch.fuse(groups, 30)
        assertEquals(listOf(b,a), rows)
        val many = List(50) { a.copy(url="https://sample.org/$it",snippet="Article $it") }
        assertEquals(30,AggregateSearch.fuse(listOf(many,many),30).size)
    }

    @Test fun closedPermitCannotStartAnySource() = runBlocking {
        val token = DispatchPermit().apply { revoke() }
        try {
            client { 200 to web }.search(settings,null,"LightChat",searchPermit = token)
            fail()
        } catch (_: CancellationException) { assertTrue(sent.isEmpty()) }
    }

    @Test fun readsOnlyTopEligiblePagesAndRetainsOrderEvenOnPartialFailure() = runBlocking {
        val inputs = List(10) { SearchResult("LightChat $it","https://example.org/$it","snippet $it") }
        val service = client { error("Unexpected search") }
        val source = SearchResponse(inputs,"LightChat")
        val seen = CopyOnWriteArrayList<String>()
        val answer = service.enrichPages(source,"LightChat",5,600,null,null,load = { r, _ ->
            val key = r.url.encodedPath
            seen += key
            when (key) {
                "/0" -> throw SearchException("offline",SearchErrorKind.NETWORK)
                "/1" -> awaitCancellation()
                else -> PublicPages.Extraction(excerpt = "Evidence for $key", publishedAt = null, reason = null)
            }
        },direct={ true })
        assertEquals(5,answer.pagesAttempted)
        assertEquals(setOf("/0","/1","/2","/3","/4"),seen.toSet())
        assertEquals(inputs.map { it.url },answer.results.map { it.url })
        assertEquals("Evidence for /4",answer.results[4].bodyExcerpt)
        assertEquals(3,answer.results.count { it.bodyExcerpt != null })
        assertEquals("snippet 0",answer.results[0].snippet)
        assertNull(answer.results[1].bodyExcerpt)
        val skip = service.enrichPages(source,"LightChat",3,200,null,null,
            load = { _,_-> error("Device proxy must not be bypassed") },direct={ false })
        assertEquals(0,skip.pagesAttempted)
    }
}
