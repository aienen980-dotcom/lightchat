package com.lightchat.app.network.search

import com.lightchat.app.model.*
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.ui.chat.SearchRoundAuthorization
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Rc15SearchReviewTest {
    private val client = SearchClient(OkHttpClient())
    private val grant = SearchSettings(SearchAdapter.AGGREGATE, SearchAdapter.AGGREGATE.defaultEndpoint,
        maxResults = 30, aggregate = AggregateOptions(pages = true))
    private val q = "Annual Mobility Index Atlas-6.3 Dawn"
    private val host = "reports.example.org"
    private val scope = SearchFilters(site = host)
    private val weak = SearchResult("Annual Mobility Index", "https://$host/ratings", "View")
    private val evidence = "Name: Atlas-6.3 Dawn | Mobility Index (pts): 78.6"
    private val body = PublicPages.Extraction(evidence, "2026-07-12", "table_row")

    private fun review(f: SearchFilters = scope, query: String = q, request: Int = 1,
        row: SearchResult = weak, channel: SearchChannel = SearchChannel("Mwmbl",0)): CandidateReview.Plan {
        val stage = CandidateReview(query, f)
        stage.observe("Mwmbl", row)
        return stage.plan(SearchResponse(emptyList(), query, 1, listOf(channel)), request)
    }

    @Test fun performsOnlyOneSafeSubjectRetryAndRetainsQualifiedName() {
        assertEquals("Atlas-6.3 Dawn",QueryVariants.webRetry("$q site:$host"))
        assertEquals("Python 3.14.0",QueryVariants.webRetry("Python release notes new changes 3.14.0"))
        assertEquals("SQLite 3.45.0",QueryVariants.webRetry("SQLite JSONB parse tree 3.45.0 site:sqlite.org"))
        assertNull(QueryVariants.versionRetry("Atlas 6.3 and 6.4 comparison"))
        assertNull(QueryVariants.versionRetry("Atlas 6.3 2026 price"))
        assertNull(QueryVariants.versionRetry("Atlas 6.3 \"Dawn\" score"))
        assertNull(QueryVariants.webRetry("Atlas 6.3 score site:a.org site:b.org"))
    }

    @Test fun rejectsOtherBrandsPatchesAndAdjacentScores() {
        val rows = listOf("Atlas-6.3.1 Dawn", "Atlas 6.3b Dawn", "Atlas-6.3 Dusk",
            "Atlas price 6.3 Dawn", "Other Atlas-5.2 Dawn rate 6.3", "Atlas-6.3 Dawn")
            .mapIndexed { i, name -> SearchResult(name, "https://$host/$i", "Annual Mobility Index details for model $i") }
        assertEquals(listOf(rows.last()), SearchRelevance.rank(q, rows, 10, true))
    }

    @Test fun compactAcronymCannotMatchDisconnectedFinancialTerms() {
        val match = weak.copy(title="ZZ 指数", snippet="本月公开发布的 ZZ 指数是衡量本地消费价格的指标。")
        val other = weak.copy(title="交易规则",snippet="ZZ 是合约代号，股票指数可用于参考。")
        assertEquals(listOf(match),SearchRelevance.rank("zz指数", listOf(other,match),5,true))
    }

    @Test fun indexShortSummaryIsReadBeforeBecomingACitation() = runBlocking {
        val stage = CandidateReview(q,scope)
        val lane = FreeSearch.aggregate("$q site:$host",scope,true,stage) {}.single()
        val rows = lane.step.decode("""{"query":"$q site:$host","results":[
            {"title":"Annual Mobility Index","url":"${weak.url}","content":""},
            {"title":"Annual Mobility Index","url":"https://reports.example.org.fake.org/ratings","content":"View"}
        ]}""")
        assertTrue(rows.isEmpty())
        val plan = stage.plan(SearchResponse(rows,q,2,listOf(SearchChannel("Mwmbl",0))),1)
        val read = client.enrichPages(plan.pending,q,1,1000,null,null,load={ req,_ ->
            assertEquals(weak.url,req.url.toString())
            assertNull(req.header("Cookie"))
            assertNull(req.header("Authorization"))
            body
        },direct={true})
        val result = plan.verify(read)
        assertEquals(evidence, result.results.single().bodyExcerpt)
        assertEquals(evidence, result.results.single().snippet)
        assertEquals(1,result.channels.single().kept)
        assertEquals(1,result.pagesAttempted)
        assertTrue("verified_candidate" in result.pageNotes)
        assertFalse("version_unverified" in result.pageNotes)
    }

    @Test fun unverifiedPageAndUnrelatedNumberNeverBecomeEvidence() = runBlocking {
        val plan = review()
        for (parsed in listOf(PublicPages.Extraction(reason="robots"),body.copy(excerpt="Annual Mobility Index Atlas-6.2 Dawn 6.3"),
            body.copy(excerpt="Annual Mobility Index Atlas-6.3.1 Dawn 98.3"))) {
            val read = client.enrichPages(plan.pending,q,1,1000,null,null,load={ _,_ -> parsed },direct={true})
            val result = plan.verify(read)
            assertTrue(result.results.isEmpty())
            assertEquals(1,result.pagesAttempted)
            assertTrue("candidate_unverified" in result.pageNotes)
        }
    }

    @Test fun filteredUrlsDoNotAuthorizeNetworkCalls() {
        for (url in listOf("https://$host.fake.org/data","https://10.0.0.1/data","https://$host/logout",
            "https://$host/login", "https://$host/a?api_key=x","http://$host/a")) {
            assertTrue(url,review(row=weak.copy(url=url)).pending.results.isEmpty())
        }
        assertTrue(review(request=0).pending.results.isEmpty())
        assertTrue(review(channel=SearchChannel("Mwmbl",0,SearchErrorKind.TIMEOUT,true)).pending.results.isEmpty())
        assertTrue(review(query="$q site:other.org").pending.results.isEmpty())
        assertTrue(review(f=scope.copy(language="zh")).pending.results.isEmpty())
    }

    @Test fun publicationAndQuotationAreStillRequiredAfterRecovery() = runBlocking {
        val dated = scope.copy(after=LocalDate.parse("2026-07-11"))
        val plan = review(f=dated)
        assertEquals(1,plan.pending.results.size)
        for (date in listOf(null,"2026-07-11","2026-07-10","2026-07-12")) {
            val rows=client.enrichPages(plan.pending,q,1,1000,null,null,
                load={_,_->body.copy(publishedAt=date)},direct={true})
            val final=plan.verify(rows)
            assertEquals(date=="2026-07-12",final.results.isNotEmpty())
            if (date==null) assertTrue("publication_unknown" in final.pageNotes)
        }
        assertTrue(review(f=dated,row=weak.copy(publishedAt="2026-07-11")).pending.results.isEmpty())
        val quoted=review(query="\"Annual Mobility Index\" Atlas 6.3 Dawn")
        assertTrue(quoted.verify(client.enrichPages(quoted.pending,q,1,1000,null,null,
            load={_,_->body},direct={true})).results.isEmpty())
    }

    @Test fun siteMismatchReportsRealSettingAndNeverOpensWrongHost() = runBlocking {
        for (on in listOf(true,false)) {
            var issued=0
            val service=SearchClient(OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                assertEquals("api.mwmbl.org",req.url.host)
                issued++
                val terms=req.url.queryParameter("q")
                val json="""{"query":"$terms","results":[{"title":"Atlas 6.3 Dawn","url":"https://wrong.example.org/report","content":"Annual Mobility Index scores"}]}"""
                Response.Builder().request(req).code(200).message("ok").protocol(Protocol.HTTP_1_1)
                    .body(json.toResponseBody()).build()
            }.build())
            val result=service.searchWithQuery(grant.copy(aggregate=AggregateOptions(pages=on)),null,q,
                filters=scope.copy(needContent=true,readPages=1))
            assertEquals(2,issued)
            assertTrue("site_no_match" in result.pageNotes)
            assertTrue((if(on) "reading_enabled" else "disabled") in result.pageNotes)
            assertEquals(0,result.pagesAttempted)
            assertTrue(result.results.isEmpty())
        }
    }

    @Test fun modelMaySupplyOnlyAnActionAndTopic() {
        fun parse(t:String) = SearchRoundAuthorization.parse(WireToolCall("i","web_search",t))
        assertTrue(parse("""{"query":"summary","read_link":true}""")!!.readLink)
        for (extra in listOf("\"read_source\":1","\"site\":\"example.org\"","\"read_link\":true",
            "\"read_pages\":0","\"need_content\":false","\"time_range\":\"year\"","\"count\":2")) {
            assertNull(parse("""{"query":"summary","read_link":true,$extra}"""))
        }
        assertNull(parse("""{"query":"https://example.org/r","read_link":true}"""))
        assertNull(parse("""{"query":"summary","read_link":"https://example.org/r"}"""))
    }

    @Test fun explicitPageDoesNotUseIndexAndMustHaveBody() = runBlocking {
        val command="请阅读 ${weak.url}/"
        for (ok in listOf(true,false)) {
            val reply=client.readUserPage(grant,"summary",command,SearchFilters(),null,DispatchPermit(),
                direct={true},load={req,focus->
                    assertEquals(weak.url+"/",req.url.toString())
                    assertEquals("",focus)
                    assertNull(req.header("Authorization"))
                    if(ok) body else PublicPages.Extraction(reason="redirect")
                })
            assertEquals(ok,reply.results.isNotEmpty())
            assertEquals(1,reply.pagesAttempted)
            assertTrue("user_link" in reply.pageNotes)
            if (!ok) assertTrue("redirect" in reply.pageNotes)
        }
    }

    @Test fun invalidLinkDisabledProviderAndProxyCannotFallThroughToGet() = runBlocking {
        suspend fun blocked(text:String?, settings: SearchSettings = grant, direct:Boolean = true) =
            client.readUserPage(settings,"summary",text,SearchFilters(),null,DispatchPermit(),
                direct={direct},load={_,_->error("Unexpected request")})
        val command="打开 ${weak.url}"
        assertTrue("disabled" in blocked(command,grant.copy(aggregate=AggregateOptions())).pageNotes)
        assertTrue("proxy" in blocked(command,direct=false).pageNotes)
        assertTrue("unsupported_provider" in blocked(command,grant.copy(adapter=SearchAdapter.MWMBL)).pageNotes)
        for (text in listOf(null,"aa指数","打开 https://127.0.0.1/a","不要打开 ${weak.url}")) {
            assertTrue("link_unavailable" in blocked(text).pageNotes)
        }
    }

    @Test fun pastedPathNeverBecomesAnIndexQueryAndExplicitTopicGoesOnlyToReader() = runBlocking {
        val offline = SearchClient(OkHttpClient.Builder().addInterceptor { error("Unexpected index request") }.build())
        for (q in listOf("Open https://example.org/story", "example.org/report/private-id", "//example.org/page")) {
            assertTrue(TurnSearchPolicy.includesUrl(q))
            assertTrue(offline.searchWithQuery(grant,null,q).results.isEmpty())
        }
        assertFalse(TurnSearchPolicy.includesUrl("Atlas 6.3 site:example.org"))
        val command = "打开 ${weak.url}，Atlas-6.3 Dawn Max"
        val result = offline.readUserPage(grant,"summary",command,SearchFilters(),null,DispatchPermit(),
            direct = { true }, load = { request, focus ->
                assertEquals(weak.url,request.url.toString())
                assertEquals("Atlas-6.3 Dawn Max",focus)
                PublicPages.Extraction("Name: Atlas-6.3 Dawn Max | Index: 80", reason="page_prefix", fromTable=true)
            })
        assertTrue(result.pageNotes.containsAll(listOf("user_link","table_row","page_prefix")))
        assertNull(UserPage.requested("Open ${weak.url} only if I confirm"))
        assertNull(UserPage.requested("打开 ${weak.url}，先等我确认"))
    }

    @Test fun publicArticleKeepsItsTrailingSlashFromRequestToCitation() {
        val url = "https://docs.example.org/report/"
        val row = weak.copy(url=url, bodyExcerpt=evidence)
        val registry = SearchSources.CitationRegistry()
        assertEquals(url,PublicPages.request(url)!!.url.toString())
        val kept = SearchSources.selectTurnResults(emptyList(), listOf(listOf(row,row.copy(url=url.dropLast(1)))))
        assertEquals(url,kept.single().url)
        assertTrue(SearchPrompt.toolResult("Atlas",kept,registry=registry).contains("URL: $url\n"))
        assertTrue(SearchSources.withEvidenceAppendix("Result [1]", kept,registry).contains("(<$url>)"))
        assertEquals(registry.idFor(url),registry.idFor(url.dropLast(1)))
    }

    @Test fun explicitReadingPreservesTheDeadlineAndListingFallback() {
        assertEquals(2200L,AggregateSearch.articleBudget(SearchFilters(),9500))
        assertEquals(3600L,AggregateSearch.articleBudget(SearchFilters(needContent=true),9500))
        assertEquals(3600L,AggregateSearch.articleBudget(SearchFilters(readPages=1),9500))
        assertEquals(2200L,AggregateSearch.articleBudget(SearchFilters(readPages=0),9500))
        assertEquals(2233L,AggregateSearch.articleBudget(SearchFilters(needContent=true),3333))
    }
}
