package com.lightchat.app.network.search

import com.lightchat.app.model.*
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class Rc9SearchTest {
    private val client = SearchClient(OkHttpClient())
    private fun MockWebServer.config(adapter: SearchAdapter = SearchAdapter.DEEPSEEK) =
        SearchSettings(adapter, url("/test").toString(), hasApiKey = adapter.requiresKey,
            allowInsecureHttp = true, maxResults = 30)

    @Test fun oneRequestThirtyRowsNoPageFetchAndRoundTrip() {
        MockWebServer().use { server ->
            server.start()
            val rows = (1..30).joinToString(",") {
                """{"title":"Python $it","url":"https://example.org/$it?utm_source=ad","summary":"Python article $it","rerank_score":2.2,"authority":2,"date":"2026-03-01T00:00:00+08:00"}"""
            }
            server.enqueue(MockResponse().setBody("""{"results":[$rows]}"""))
            val response = runBlocking { client.searchWithQuery(server.config(), "test", "Python") }
            val payload = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals(30, payload.getValue("count").jsonPrimitive.int)
            assertFalse("need_content" in payload)
            assertEquals(1, server.requestCount)
            assertEquals(30, response.candidateCount)
            val retained = SearchSources.selectTurnResults(emptyList(), listOf(response.results), 30)
            assertEquals(30, retained.size)
            assertEquals(2.2, retained.first().score)
            assertEquals(2, retained.first().authority)
            assertNull(retained.first().bodyExcerpt)
            val registry = SearchSources.CitationRegistry()
            val tool = SearchPrompt.toolResult("Python", retained, source = "deepseek", registry = registry, limit = 30)
            assertTrue(tool.contains("[30] Python 30"))
            assertTrue(tool.contains("published: 2026-03-01"))
            assertFalse(tool.contains("utm_source"))
            val report = SearchSources.Report(30, 0, 350)
            val text = SearchSources.withEvidenceAppendix("Result [30]", retained.reversed(), registry, report)
            val parsed = SearchSources.parse(text)
            assertEquals("Result [30]", parsed.body)
            assertEquals(report, parsed.report)
            assertEquals((1..30).toList(), parsed.sources.map { it.number })
            assertEquals("https://example.org/30", parsed.sources.last().url)
            assertEquals(2.2, parsed.sources.last().score)
            assertEquals(30, SearchSources.registryFromHistory(listOf(text)).idFor("https://example.org/30"))
        }
    }

    @Test fun filtersAndBodyAreOptInAndUnknownDatesAreNotInvented() {
        MockWebServer().use { server ->
            server.start()
            val body = "prefix ".repeat(400) + "Version 7.3 release details."
            server.enqueue(MockResponse().setBody("""{"results":[
                {"url":"https://example.org/1","title":"原神","date":"2026-02-03","lang":"zh-CN","summary":"短摘要","content":"$body"},
                {"url":"https://example.org/2","summary":"无日期"},
                {"url":"https://example.org.bad.net/3","date":"2026-02-03","summary":"错误域名"},
                {"url":"https://example.org/4","date":"2026-02-03","summary":"English","language":"en"},
                {"url":"https://example.org/5","date":"2026-03-01","summary":"截止日期"}
            ]}"""))
            val f = SearchFilters("example.org", "zh", LocalDate.parse("2026-02-01"), LocalDate.parse("2026-03-01"), 3, true)
            val r = runBlocking { client.searchWithQuery(server.config(), "test", "原神 7.3", filters = f) }
            val payload = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals(3, payload.getValue("count").jsonPrimitive.int)
            assertTrue(payload.getValue("need_content").jsonPrimitive.boolean)
            assertEquals("原神 7.3 site:example.org lang:zh after:2026-02-01 before:2026-03-01", payload.getValue("query").jsonPrimitive.content)
            assertEquals(5, r.candidateCount)
            val row = r.results.single()
            assertEquals("短摘要", row.snippet)
            assertTrue(row.bodyExcerpt!!.contains("7.3"))
        }
    }

    @Test fun distinguishZeroFilteredAndErrors() {
        MockWebServer().use { server ->
            server.start()
            fun search(json: String, code: Int = 200): SearchResponse {
                server.enqueue(MockResponse().setResponseCode(code).setBody(json))
                return runBlocking { client.searchWithQuery(server.config(), "test", "Python") }
            }
            assertEquals(0, search("""{"results":[]}""").candidateCount)
            val filtered = search("""{"results":[{"url":"javascript:bad"}]}""")
            assertEquals(1, filtered.candidateCount)
            assertTrue(filtered.results.isEmpty())
            for ((json, code, expected) in listOf(
                Triple("", 429, SearchErrorKind.RATE_LIMITED),
                Triple("""{"error":{"code":"rate_limit_exceeded"},"results":[]}""", 200, SearchErrorKind.RATE_LIMITED),
                Triple("not-json", 200, SearchErrorKind.BAD_RESPONSE),
            )) {
                assertEquals(expected, assertThrows(SearchException::class.java) { search(json, code) }.kind)
            }
        }
    }

    @Test fun bingDateFilterAndLanguageUseActualItem() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""<rss><channel>
                <item><link>https://docs.python.org/versions</link><title>Python release</title>
                <description>Python release notes and the installation instructions from maintainers.</description>
                <pubDate>Wed, 04 Mar 2026 02:00:00 GMT</pubDate></item>
                <item><link>https://docs.python.org/unknown</link><title>Python release</title>
                <description>Python notes with an unknown date.</description></item>
                </channel></rss>"""))
            val f = SearchFilters("python.org", "en", after = LocalDate.parse("2026-01-01"))
            val r = runBlocking { client.searchWithQuery(server.config(SearchAdapter.BING), null, "Python", filters = f) }
            assertEquals(2, r.candidateCount)
            val url = server.takeRequest().requestUrl!!
            assertEquals("Python site:python.org", url.queryParameter("q"))
            assertEquals("en", url.queryParameter("setlang"))
            assertTrue(r.results.single().publishedAt!!.startsWith("2026-03-04"))
        }
    }

    @Test fun mergeLocalesOnlyForSameArticleAndNeverOpenPrivateLinks() {
        val zh = SearchResult("公告", "https://example.org/zh-cn/news/detail/123?utm_source=abc", "公告正文")
        val en = SearchResult("News", "https://example.org/en/news/detail/123", "english text")
        val other = en.copy(url = en.url + "4")
        val retained = SearchSources.selectTurnResults(emptyList(), listOf(listOf(zh, other), listOf(en)), 30)
        assertEquals(listOf(zh.url.substringBefore("?"), other.url), retained.map { it.url })
        assertNotEquals(SearchSources.citationKey("https://example.org/zh/news"),
            SearchSources.citationKey("https://example.org/en/news"))
        for (link in listOf("file:///test", "javascript:bad", "http://127.0.0.1/", "http://intranet.local",
                "http://0x7f000001", "https://a:b@site.test", "https://docs.test/path?api_key=value")) {
            assertNull(link, SearchEvidence.publicUrl(link))
        }
    }

    @Test fun newBodyEnrichesAnExistingSourceWithoutLosingItsNumber() {
        val row = SearchResult("Details", "https://example.org/news/42", "Summary")
        val batch = row.copy(bodyExcerpt = "Verified detail")
        val updated = SearchSources.selectTurnResults(listOf(row), listOf(listOf(batch)), 1)
        assertEquals("Verified detail", updated.single().bodyExcerpt)
    }

    @Test fun compactThirtyKeepRecentVersionNearEndOfSnippet() {
        val items = (1..30).map { SearchResult("News $it", "https://example.org/item/$it",
            "Detailed text " + "a".repeat(680) + "Version 7.3 details for article $it.") }
        val tool = SearchPrompt.toolResult("原神 7.3", items, source = "deepseek", limit = 30)
        assertTrue(tool.substringAfter("[30] News 30").contains("7.3 details for article 30"))
        assertTrue(tool.length < 12000)
    }

    @Test fun distinguishSimilarOrganizationNames() {
        val pages = listOf("OpenAIRE", "OpenAIS", "OpenAI").map {
            SearchResult(it, "https://example.org/$it", "Published by $it in the latest proceedings.")
        }
        assertEquals("OpenAI", SearchRelevance.rank("OpenAI", pages, 30, strict = true).single().title)
    }

    @Test fun fairParallelAllocationAndSameNumberOnReload() {
        fun batch(name: String) = (1..30).map { SearchResult("$name $it","https://example.org/$name/($it)", "text") }
        val batches = listOf(batch("a"), batch("b"), batch("c"))
        val pool = SearchSources.selectTurnResults(emptyList(), batches, 30)
        assertEquals(listOf("a 1", "b 1", "c 1", "a 2"), pool.take(4).map { it.title })
        val registry = SearchSources.CitationRegistry()
        pool.forEach { registry.register(it.url, it.title) }
        val saved = SearchSources.withEvidenceAppendix("Answer [3]", pool, registry)
        val restored = SearchSources.registryFromHistory(listOf(saved))
        pool.forEachIndexed { i, row -> assertEquals(i + 1, restored.idFor(row.url)) }
    }
}
