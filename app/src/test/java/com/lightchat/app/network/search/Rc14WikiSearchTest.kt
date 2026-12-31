package com.lightchat.app.network.search

import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class Rc14WikiSearchTest {
    private val filters = SearchFilters(needContent = true, readPages = 1)
    private val sample = """{"batchcomplete":true,"query":{"pages":[
        {"ns":0,"pageid":1,"index":2,"title":"Solar energy",
         "snippet":"Solar energy can be stored as heat.",
         "extract":"Solar energy can be converted into electricity by means of photovoltaic cells."},
        {"ns":0,"pageid":42,"index":1,"title":"Solar power","timestamp":"2025-01-03T08:04:00Z",
         "snippet":"<span class=\"searchmatch\">Solar</span> power is obtained by",
         "extract":"Solar power is obtained by converting sunlight into electricity.",
         "fullurl":"https://example.org/other"}
    ]}}"""

    @Test fun contentRequestStaysOnTheSelectedEditionAndStripsSiteScope() {
        val request = WikiSearch.step("太阳能 site:en.wikipedia.org", 3, filters) {}.request
        assertEquals("en.wikipedia.org", request.url.host)
        assertEquals("/w/api.php", request.url.encodedPath)
        assertEquals("太阳能", request.url.queryParameter("gsrsearch"))
        assertEquals("extracts", request.url.queryParameter("prop"))
        assertEquals("1", request.url.queryParameter("exintro"))
        assertEquals("1", request.url.queryParameter("explaintext"))
        assertEquals("10", request.url.queryParameter("exlimit"))
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
        val zh = WikiSearch.step("Solar site=wikipedia.org", 3, filters.copy(language = "zh")) {}.request
        assertEquals("zh.wikipedia.org", zh.url.host)
        assertEquals("Solar", zh.url.queryParameter("gsrsearch"))
        assertEquals("zh-hans", zh.url.queryParameter("variant"))
        assertTrue(WikiSearch.supports("Solar", filters.copy(site = "zh.wikipedia.org")))
        assertFalse(WikiSearch.supports("Solar site:en.wikipedia.org", filters.copy(language = "zh")))
        assertFalse(WikiSearch.supports("Solar site:en.wikipedia.org", filters.copy(site = "zh.wikipedia.org")))
        assertFalse(WikiSearch.supports("Solar site:en.wikipedia.org.invalid", filters))
        assertFalse(WikiSearch.supports("Solar", filters.copy(language = "ja")))
        assertFalse(WikiSearch.supports("site:wikipedia.org", filters))
    }

    @Test fun oneResponseYieldsIntroductionsInSearchOrderWithoutChangingTheArticleBudget() = runBlocking {
        var candidates = -1
        val rows = WikiSearch.step("Solar", 10, filters) { candidates = it }.decode(sample)
        assertEquals(2, candidates)
        assertEquals(listOf("Solar power", "Solar energy"), rows.map { it.title })
        assertEquals("https://en.wikipedia.org/wiki/Solar_power", rows.first().url)
        assertTrue(rows.first().snippet.contains("sunlight into electricity"))
        assertTrue(rows.all { it.bodyExcerpt == null && it.sourceExcerpt != null })
        val response = SearchClient(OkHttpClient()).enrichPages(SearchResponse(rows, "Solar"), "Solar", 1,
            400, null, null, load = { _, _ -> error("No page request required") })
        assertEquals(0, response.pagesAttempted)
        assertEquals(rows.first().sourceExcerpt, response.results.first().bodyExcerpt)
        assertTrue(response.results.first().excerptFromFeed)
        assertNull(response.results.last().bodyExcerpt)
        assertTrue(response.results.all { it.sourceExcerpt == null })
    }

    @Test fun latestRevisionIsNeverTreatedAsPublication() {
        val date = filters.copy(after = LocalDate.parse("2024-02-20"))
        assertTrue(WikiSearch.step("Solar", 2, date) {}.decode(sample).isEmpty())
        val pending = WikiSearch.step("Solar", 2, date.copy(deferUnknownDates = true)) {}.decode(sample)
        assertEquals("2025-01-03T08:04:00Z", pending.first().updatedAt)
        assertNull(pending.first().publishedAt)
        assertFalse(date.allows(pending.first()))
    }

    @Test fun usefulMatchedPassageIsNotLostOrMisrepresentedAsArticleText() {
        val payload = """{"query":{"pages":[
            {"ns":0,"pageid":32,"index":1,"title":"地质年代",
             "snippet":"<span class=\"searchmatch\">地质</span><span class=\"searchmatch\">年代</span>研究在2020年发布了新的报告。",
             "extract":"地质年代记录了地球演变过程中的一系列重要历史事件。"},
            {"ns":0,"pageid":33,"index":2,"title":"地质年代研究",
             "snippet":"有关地质年代的报告在2020年首次公开出版。"},
            {"ns":1,"pageid":34,"title":"地质年代讨论","snippet":"2020年有关地质年代的讨论记录。"},
            {"ns":0,"pageid":35,"title":"..","snippet":"2020年有关地质年代的错误记录。"}
        ]}}"""
        val rows = WikiSearch.step("地质年代 2020", 3, filters) {}.decode(payload)
        assertEquals(2, rows.size)
        assertTrue(rows.first().snippet.contains("地质年代研究在2020年"))
        assertFalse(rows.first().sourceExcerpt!!.contains("2020"))
        assertNull(rows.last().sourceExcerpt)
        assertTrue(rows.all { it.language == "zh" })
    }

    @Test fun distinguishesEmptySearchFromApiErrors() {
        var count = -1
        val step = WikiSearch.step("Solar", 30, filters) { count = it }
        assertTrue(step.decode("""{"batchcomplete":true}""").isEmpty())
        assertEquals(0, count)
        for ((payload, kind) in listOf(
            """{"query":{}}""" to SearchErrorKind.BAD_RESPONSE,
            """{"batchcomplete":true,"error":{"code":"ratelimited"}}""" to SearchErrorKind.RATE_LIMITED,
            """{"error":{"code":"badrequest"}}""" to SearchErrorKind.BAD_RESPONSE,
        )) {
            try {
                step.decode(payload)
                fail("Expected a typed API failure")
            } catch (e: SearchException) {
                assertEquals(kind, e.kind)
            }
        }
    }
}
