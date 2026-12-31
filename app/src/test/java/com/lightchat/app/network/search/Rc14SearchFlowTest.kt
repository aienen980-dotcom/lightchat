package com.lightchat.app.network.search

import com.lightchat.app.model.*
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Rc14SearchFlowTest {
    private val grant = SearchSettings(SearchAdapter.AGGREGATE, SearchAdapter.AGGREGATE.defaultEndpoint,
        maxResults = 30, aggregate = AggregateOptions(pages = true))
    private val sent = CopyOnWriteArrayList<Request>()
    private fun client(response: (Request) -> Pair<Int,String>): SearchClient =
        SearchClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent.add(request)
            val (code, text) = response(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
                .code(code).body(text.toResponseBody()).build()
        }.build())
    private val wiki = """{"query":{"pages":[{"ns":0,"pageid":11,"index":1,"title":"Vela","snippet":"Vela summary for a public article",
        "timestamp":"2026-10-12T09:00:00Z","extract":"Vela is a public sample entry for comparing ordinary document searches."}]}}"""
    private val emptyWeb = """{"query":"Vela","results":[]}"""

    @Test fun shorteningPreservesEntityAndExcludesOperatorsAndSecrets() {
        assertEquals("Sky 14 Lite",QueryVariants.shorter("请问Sky 14 Lite 屏幕尺寸是多少？"))
        assertEquals("Alba 2.3.4",QueryVariants.shorter("Alba 2.3.4 release notes"))
        assertEquals("2023年花展",QueryVariants.shorter("请问2023年花展得主是谁？"))
        for (q in listOf("Sky 14", "site:a.example.org Sky 14 屏幕尺寸", "https://www.example.org/a",
            "\"Luna 2.1\" release date", "几点开门", "abc@example.org release date")) {
            assertNull(q,QueryVariants.shorter(q))
        }
        assertNull(QueryVariants.webRetry("site:a.example.org sample site:b.example.org"))
    }

    @Test fun alternateOriginCannotBypassTheSiteOrNumericConstraint() {
        val original = "Alba 2.3.4 site:docs.example.org"
        val plan = FreeSearch.aggregate(original,SearchFilters()) {}
        val step = plan.single().retry!!
        assertEquals("api.mwmbl.org",step.request.url.host)
        assertEquals("Alba 2.3.4",step.request.url.queryParameter("q"))
        val result = step.decode("""{"query":"Alba 2.3.4","results":[
            {"title":"Alba 2.3.4","content":"Alba 2.3.4 memo for developers.","url":"https://docs.example.org.invalid/1"},
            {"title":"Alba 2.3.3","content":"Alba 2.3.3 news for developers.","url":"https://docs.example.org/2"},
            {"title":"Alba 2.3.4","content":"Alba 2.3.4 update for developers.","url":"https://docs.example.org/3"}]}""")
        assertEquals(listOf("https://docs.example.org/3"),result.map { it.url })
    }

    @Test fun failureIsNotAnEmptyIndexAndMustNotStartARepeat() = runBlocking {
        val service = client { 429 to "" }
        try {
            service.searchWithQuery(grant,null,"Vela release date",filters=SearchFilters(site="docs.example.org"))
            fail()
        } catch (e: SearchException) {
            assertEquals(SearchErrorKind.RATE_LIMITED,e.kind)
        }
        assertEquals(1,sent.size)
    }

    @Test fun searchUsesArticleApiOnlyWithBothGrants() = runBlocking {
        val service = client {
            when {
                it.url.host == "api.mwmbl.org" -> 200 to emptyWeb
                it.url.encodedPath == "/w/api.php" -> 200 to wiki
                else -> 200 to """{"pages":[{"title":"Vela","key":"Vela","excerpt":"Vela public index summary."}]}"""
            }
        }
        val active = service.searchWithQuery(grant,null,"Vela",filters=SearchFilters(readPages=1))
        assertEquals(0,active.pagesAttempted)
        assertTrue(active.results.single().bodyExcerpt!!.contains("public sample"))
        assertEquals("2026-10-12T09:00:00Z",active.results.single().updatedAt)
        assertNull(active.results.single().publishedAt)
        assertNull(active.results.single().sourceExcerpt)
        assertEquals(2,sent.size)
        sent.clear()
        for (settings in listOf(grant,grant.copy(aggregate=AggregateOptions()))) {
            val f = SearchFilters(readPages=if (settings.aggregate.pages) 0 else 2)
            val off = service.searchWithQuery(settings,null,"Vela",filters=f)
            assertNull(off.results.single().bodyExcerpt)
            assertNull(off.results.single().sourceExcerpt)
        }
        assertTrue(sent.none { it.url.encodedPath == "/w/api.php" })
    }

    @Test fun unableToConnectDirectlyLeavesRoomForAnExistingArticle() = runBlocking {
        val data = listOf(
            SearchResult("Vela","https://www.example.org/a","A page with no article supplied."),
            SearchResult("Vela","https://en.wikipedia.org/wiki/Vela","Vela encyclopedia result.",
                sourceExcerpt="Vela article from the source."),
            SearchResult("Vela","https://en.wikipedia.org/wiki/Vela_2","Vela related encyclopedia result.",
                sourceExcerpt="Vela second article text."))
        val result = client { error("No network") }.enrichPages(SearchResponse(data,"Vela"),"Vela",1,1000,
            null,null,load={ _,_->error("No direct requests allowed") },direct={ false })
        assertEquals(listOf(null,"Vela article from the source.",null),result.results.map { it.bodyExcerpt })
        assertTrue(result.results.all { it.sourceExcerpt == null })
        assertEquals(0,result.pagesAttempted)
        assertTrue(result.pageNotes.containsAll(listOf("proxy","source_article")))
    }

    @Test fun onlyAnExplicitPublicationDateCanSatisfyTimeRange() = runBlocking {
        val service = client {
            if (it.url.host=="api.mwmbl.org") 200 to """{"query":"Vela","results":[
                {"title":"Vela news","url":"https://example.org/item","content":"Vela launched its product in 2026.","published_date":"2025-08-01"}]}"""
            else if (it.url.encodedPath == "/w/api.php") 200 to wiki
            else 200 to """{"pages":[]}"""
        }
        val dates = SearchFilters(after=LocalDate.parse("2025-01-01"),readPages=1)
        val response = service.searchWithQuery(grant,null,"Vela",filters=dates)
        assertEquals("2025-08-01",response.results.single().publishedAt)
        assertTrue("publication_unknown" in response.pageNotes)
        val off = service.searchWithQuery(grant.copy(aggregate=AggregateOptions()),null,"Vela",
            filters=dates.copy(after=LocalDate.parse("2025-08-01")))
        assertTrue(off.results.isEmpty())
    }

    @Test fun localityAndNumbersMatterForSourceDeduplication() {
        fun key(path: String) = SearchEvidence.identity("https://support.example.org/$path")
        assertEquals(key("en-ca/125678"),key("125678"))
        assertNotEquals(key("de/2026"),key("2026"))
        assertNotEquals(key("en-ca/125679"),key("125678"))
        assertNotEquals(key("en-ca/125679/part"),key("125679/part"))
        assertNotEquals(key("en-ca/article"),key("article"))
    }

    @Test fun fallbackDoesNotExpandTheConfiguredScope() {
        val plans = FreeSearch.aggregate("Vela 12 Lite 屏幕尺寸", SearchFilters(), articles=true) {}
        val wiki = plans.single { it.name=="Wikipedia" }
        assertEquals("zh.wikipedia.org",wiki.step.request.url.host)
        assertEquals("en.wikipedia.org",wiki.retry!!.request.url.host)
        assertEquals("Vela 12 Lite",wiki.retry.alternateQuery)
        assertEquals("zh.wikipedia.org",wiki.summaryFallback!!.request.url.host)
        val fixed = FreeSearch.aggregate("Vela 12 Lite 屏幕尺寸", SearchFilters(language="zh"), articles=true) {}
        assertEquals("zh.wikipedia.org",fixed.single { it.name=="Wikipedia" }.retry!!.request.url.host)
        val site = FreeSearch.aggregate("Vela site:docs.example.org", SearchFilters(), articles=true) {}
        assertEquals(listOf("Mwmbl"),site.map { it.name })
    }

    @Test fun slowArticleIsCancelledBeforeSummaryFallback() = runBlocking {
        val wiki = FreeSearch.aggregate("Vela", SearchFilters(), articles=true) {}.single { it.name=="Wikipedia" }
        var cancelled=false
        val fallback = AggregateSearch.run(listOf(wiki),"Vela",5,SearchFilters(),5000,{1}) { step ->
            if (step === wiki.step) {
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled=true }
            }
            assertTrue(cancelled)
            assertSame(wiki.summaryFallback,step)
            listOf(SearchResult("Vela","https://en.wikipedia.org/wiki/Vela","A short index summary."))
        }
        assertEquals(listOf("article_timeout_summary_fallback"),fallback.pageNotes)
        assertNull(fallback.results.single().bodyExcerpt)
    }

    @Test fun unrelatedPercentagesDoNotOutrankTheNamedInstitution() {
        val wrong = SearchResult("南岸中央银行","https://south.example.org","南岸存款利率为3.0%，年利率以存款期限为准。")
        val match = SearchResult("北城中央银行","https://north.example.org","北城发布了最新的存款利率调整公告。")
        val rows = AggregateSearch.fuse(listOf(listOf(wrong,match)),2,"北城央行 最新 存款利率")
        assertEquals(match,rows.first())
    }

    @Test fun aLetterSuffixCannotBorrowTheProductInAComparison() {
        val alternate = SearchResult("Iris 16s","https://example.org/phone","A newer version of the Iris 16 Pro.")
        assertTrue(SearchRelevance.rank("Iris 16 Pro screen size", listOf(alternate),5,true).isEmpty())
    }

    @Test fun largeBatchKeepsContextForFirstThreeExcerpts() {
        val evidence = "Evidence ".repeat(50)+"final detail"
        val rows = (1..30).map { SearchResult("Vela $it","https://example.org/$it","Summary $it",
            bodyExcerpt=if (it<=3) evidence else null) }
        val prompt=SearchPrompt.toolResult("Vela",rows,source="aggregate",limit=30,
            registry=SearchSources.CitationRegistry(),pageNotes=listOf("page_prefix"))
        assertEquals(3,Regex("final detail").findAll(prompt).count())
        assertTrue(prompt.contains("opening portion"))
    }
}
