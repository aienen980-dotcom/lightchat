package com.lightchat.app.network.search

import com.lightchat.app.model.*
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.ui.chat.SearchRoundAuthorization
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class Rc13EvidenceTest {
    private val grant = SearchSettings(SearchAdapter.AGGREGATE,SearchAdapter.AGGREGATE.defaultEndpoint,
        maxResults=30, aggregate=AggregateOptions(pages=true))
    private val row = SearchResult("原神7.3 更新说明","https://ys.mihoyo.com/main/news/detail/1","原神版本变更摘要",
        publishedAt="2026-12-16",sourceExcerpt="原文片段，与摘要不同。")
    private val data = SearchResult("社区数据","https://cdn.jsdelivr.net/data.json","时间来自结构化字段。",
        updatedAt="2026-12-14T00:00:00Z")
    private val client = SearchClient(OkHttpClient())
    private val verify = SearchFilters(needContent=true, readPages=1)

    @Test fun onePageRequestCanUseRealSourceTextWithoutInventingASecondHttpRequest() = runBlocking {
        val response = client.enrichPages(SearchResponse(listOf(data,row),"原神7.3"),"原神7.3",1,
            3000,null,null,load = { _,_-> error("No extra page request allowed") })
        assertEquals(0,response.pagesAttempted)
        assertNull(response.results.first().bodyExcerpt)
        assertNull(response.results.last().sourceExcerpt)
        assertEquals(row.sourceExcerpt,response.results.last().bodyExcerpt)
        val prompt = SearchPrompt.toolResult("原神7.3",response.results, source="aggregate",
            registry=SearchSources.CitationRegistry(),pageNotes=response.pageNotes)
        assertTrue(prompt.contains("page_attempts: 0  body_excerpts: 1"))
        assertTrue(prompt.contains("source_article_excerpts: 1"))
        assertTrue(prompt.contains("published: unknown  updated: 2026-12-14"))
        assertTrue(prompt.contains("Body excerpt: 原文片段"))
    }

    @Test fun aggregateRespectsPermissionEvenWhenSourceContainsFullText() = runBlocking {
        val publicNews = """{"retcode":0,"data":{"list":[{"sTitle":"7.3版本更新说明","iInfoId":"101",
            "dtStartTime":"2026-12-16 14:30:00","sIntro":"演示摘要","sContent":"<p>Fixture for a longer original report that includes the start and end.</p>"}]}}"""
        val search = SearchClient(OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).code(200).protocol(Protocol.HTTP_1_1).message("ok")
                .body(publicNews.toResponseBody()).build()
        }.build())
        val f = verify.copy(site="ys.mihoyo.com")
        val reply = search.searchWithQuery(grant.copy(aggregate=AggregateOptions()),null,"原神7.3",filters=f)
        assertEquals(listOf("disabled"),reply.pageNotes)
        assertNull(reply.results.single().bodyExcerpt)
        assertNull(reply.results.single().sourceExcerpt)
        assertFalse(reply.results.single().snippet.contains("Fixture"))
        val enabled = search.searchWithQuery(grant,null,"原神7.3",filters=f)
        assertTrue(enabled.results.single().bodyExcerpt!!.contains("Fixture"))
        assertNull(enabled.results.single().sourceExcerpt)
        assertEquals("2026-12-16",enabled.results.single().publishedAt)
    }

    @Test fun publisherCanFinishAfterTheOrdinaryFastCutoff() = runBlocking {
        val official = GenshinNews.lane("原神7.3", SearchFilters()) {}!!
        val other = FreeSearch.aggregate("原神7.3",SearchFilters()) {}.first()
        val response = AggregateSearch.run(listOf(official,other),"原神7.3",1,SearchFilters(),3000,{2}) {
            if (it === official.step) { delay(1150);listOf(row) } else listOf(data)
        }
        assertEquals(row.url,response.results.single().url)
    }

    @Test fun staleAndUndatedPagesNeverPassOnlyBecauseTheyWereUpdated() = runBlocking {
        val f = verify.copy(after=LocalDate.parse("2026-12-15"))
        val initial = f.copy(deferUnknownDates=true)
        val noDate = row.copy(sourceExcerpt=null,publishedAt=null,updatedAt="2026-12-23")
        assertTrue(initial.allows(noDate))
        assertFalse(initial.allows(noDate.copy(publishedAt="2026-12-15")))
        val base=SearchResponse(listOf(noDate),"原神")
        val verified=client.enrichPages(base,"原神",1,500,null,null,
            load={_,_->PublicPages.Extraction("原神新闻原文","2026-12-16")},direct={true})
        assertEquals("2026-12-16",client.finishEvidence(verified,f,1).results.single().publishedAt)
        val unverified = client.finishEvidence(base,f,1)
        assertTrue(unverified.results.isEmpty())
        assertTrue("date_unverified_or_outside_range" in unverified.pageNotes)
    }

    @Test fun proxyAndIneligiblePageAreDistinguished() = runBlocking {
        val res=client.enrichPages(SearchResponse(listOf(data,row.copy(sourceExcerpt=null)),"原神"),
            "原神",1,500,null,null,load={_,_->error("proxy bypass")},direct={false})
        assertEquals(setOf("structured_only","proxy"),res.pageNotes.toSet())
        assertEquals(0,res.pagesAttempted)
    }

    @Test fun sourceIdCannotAddressAnEarlierTurnOrArbitraryUrl() = runBlocking {
        fun parse(value: String) = SearchRoundAuthorization.parse(WireToolCall("id","web_search",
            """{"query":"原神","read_source":$value}"""))
        for (value in listOf("0","-1","1.5","1000000","\"https://example.org\"","1,\"read_pages\":2")) assertNull(parse(value))
        val registry=SearchSources.CitationRegistry()
        val old=registry.register("https://old.example.org/story")!!
        val id=registry.register(row.url)!!
        val permit=DispatchPermit().apply { admit { Unit } }
        val here=listOf(row.copy(sourceExcerpt=null,bodyExcerpt="previously verified"))
        suspend fun read(n:Int, settings:SearchSettings) = client.readCitation(settings,"原神",parse(n.toString())!!.filters,
            here,registry,null,permit)
        assertEquals(listOf("unknown_citation"),read(old,grant).pageNotes)
        assertEquals(listOf("disabled"),read(id,grant.copy(aggregate=AggregateOptions())).pageNotes)
        assertEquals("previously verified",read(id,grant).results.single().bodyExcerpt)
    }

    @Test fun inlineSitePreservesDomainRestrictions() {
        val wire = SearchFilters().wireQuery("原神7.3 site=hoyolab.com",SearchAdapter.AGGREGATE)
        assertEquals("原神7.3 site:hoyolab.com",wire)
        assertNull(GenshinNews.lane(wire, SearchFilters()) {})
        assertEquals(listOf("Mwmbl"),FreeSearch.aggregate(wire,SearchFilters()) {}.map { it.name })
    }

    @Test fun boundedRetryOnlyForTransientPublicFeedErrors() = runBlocking {
        suspend fun probe(code: Int, retryAfter: Boolean, expected: Int) {
            val feeds = java.util.concurrent.atomic.AtomicInteger()
            val indexes = java.util.concurrent.atomic.AtomicInteger()
            val c = SearchClient(OkHttpClient.Builder().addInterceptor { chain ->
                val isFeed = chain.request().url.host == "act-api-takumi-static.mihoyo.com"
                if (isFeed) feeds.incrementAndGet() else indexes.incrementAndGet()
                Response.Builder().request(chain.request()).code(code).protocol(Protocol.HTTP_1_1)
                    .message("synthetic").apply { if (retryAfter) header("Retry-After","30") }
                    .body("".toResponseBody()).build()
            }.build())
            try {
                c.searchWithQuery(grant,null,"原神7.3",filters=SearchFilters(site="ys.mihoyo.com"))
                fail("should report both failures")
            } catch (e: SearchException) {
                assertEquals(code,e.channels.single { it.name=="GenshinNews" }.httpCode)
                assertTrue(e.channels.all { it.wire().contains("http_$code") })
            }
            assertEquals(expected,feeds.get())
            assertEquals(1,indexes.get())
        }
        probe(503,false,2)
        probe(503,true,1)
        probe(429,false,1)
        probe(567,false,1)
    }
}
