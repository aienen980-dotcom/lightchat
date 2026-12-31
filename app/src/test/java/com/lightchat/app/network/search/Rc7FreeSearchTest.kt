package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.DispatchPermit
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Synthetic protocol fixtures. All network operations terminate on loopback.
 * End-to-end public endpoint observations are recorded separately. */
class Rc7FreeSearchTest {
    private val free = SearchSettings(SearchAdapter.FREE, SearchAdapter.FREE.defaultEndpoint, timeoutSeconds = 5)
    private val only = free.copy(adapter = SearchAdapter.MWMBL)
    private val server = MockWebServer().also { it.start() }
    private val sent = CopyOnWriteArrayList<Request>()
    private val times = CopyOnWriteArrayList<Long>()
    private var afterFirst: (() -> Unit)? = null
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        times += System.nanoTime()
        sent += request
        val response = chain.proceed(request.newBuilder().url(server.url("/test")).build())
        if (sent.size == 1) afterFirst?.invoke()
        response
    }.build()
    private val client = SearchClient(http)

    @After fun close() {
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun respond(text: String, status: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(status).setBody(text))
    }

    private fun results(q: String, rows: String = "") =
        """{"query":"$q","results":[$rows],"images":[{"url":"http://never.test/"}]}"""
    private val good = """{"title":"Python 3.13 changes","content":"A detailed <i>Python</i> overview for version 3.13","url":"https://docs.python.org/whatsnew#intro"}"""
    private val wiki = """{"pages":[{"key":"地球","title":"地球","excerpt":"地球<span class=\"searchmatch\">自</span><span class=\"searchmatch\">转</span>周期的测量方法与研究进展。"}]}"""

    @Test fun noKeyNoExtraFieldsAndRankingBeforeTruncation() = runBlocking {
        val q = "Python 3.13 release notes"
        val rows = listOf(
            """{"title":"CMake 3.13 release notes","content":"New features and corrected issues.","url":"https://cmake.test/"}""",
            """{"title":"Python 13.13 release notes","content":"Other versions without the right number.","url":"https://wrong.test/"}""",
            """{"title":"Python 3.13 release notes","content":"Home","url":"https://empty.test/"}""",
            good, good,
        )
        respond(results(q, rows.joinToString(",")))
        val result = client.search(only.copy(maxResults = 1), "old-key", q).single()
        val req = sent.single()
        assertEquals("api.mwmbl.org", req.url.host)
        assertEquals("/api/v2/search/", req.url.encodedPath)
        assertEquals(setOf("q"), req.url.queryParameterNames)
        assertEquals(q, req.url.queryParameter("q"))
        assertNull(req.header("Authorization"))
        assertNull(req.header("X-API-Key"))
        assertTrue(req.isHttps)
        assertTrue(req.cacheControl.noCache)
        assertEquals("https://docs.python.org/whatsnew", result.url)
        assertFalse(result.snippet.contains("<"))
    }

    @Test fun noSilentExpansionInSingleServiceMode() = runBlocking {
        val q = "原神 7.3 卡池"
        respond(results(q))
        assertTrue(client.search(only, null, q).isEmpty())
        assertEquals("api.mwmbl.org", sent.single().url.host)
    }

    @Test fun emptyWebCanUseWikipediaAndCleanSplitChineseMarkup() = runBlocking {
        val q = "地球 自转周期"
        respond(results(q))
        respond(wiki)
        val row = client.search(free, null, q).single()
        assertEquals(listOf("api.mwmbl.org", "zh.wikipedia.org"), sent.map { it.url.host })
        assertEquals(q, sent.last().url.queryParameter("q"))
        assertTrue(row.snippet.contains("自转周期"))
        assertTrue(row.url.startsWith("https://zh.wikipedia.org/wiki/"))
    }

    @Test fun noFallbackNeededAfterEvidenceAndNeverFollowResultLinks() = runBlocking {
        respond(results("Python 3.13", "$good,$good"))
        assertEquals(1, client.search(free, null, "Python 3.13").size)
        assertEquals(1, sent.size)
    }

    @Test fun rejectHomepagePromotionAndStaleResponse() {
        val q = "2026 世界杯 冠军"
        val row = """{"title":"世界杯 - 2026世界杯客户端下载","content":"2026世界杯客户端下载","url":"https://spam.test/"}"""
        val step = FreeSearch.plan(SearchAdapter.FREE, q, 5).first()
        assertTrue(step.decode(results(q, row)).isEmpty())
        assertEquals(SearchErrorKind.BAD_RESPONSE, assertThrows(SearchException::class.java) {
            step.decode(results("wrong query", good))
        }.kind)
    }

    @Test fun siteRestrictionsNeverRoutedToSpecialistsOrOtherDomains() = runBlocking {
        val q = "site:example.org Python 3.13 release notes"
        respond(results(q, good))
        assertTrue(client.search(free, null, q).isEmpty())
        assertEquals("api.mwmbl.org", sent.single().url.host)
    }

    @Test fun gameWikiLooksUpVersionOnlyAndNeverInventsMissingWishes() = runBlocking {
        val row = """{"title":"原神5.2版本前瞻直播总结","revisions":[{"slots":{"main":{"*":"===卡池顺序===\n====活动祈愿====\n*第一期卡池：角色祈愿1池子UP角色{{图标|甲}}\n*第二期卡池：角色祈愿2池子UP角色{{图标|乙}}\n==武器==\n*其他卡池"}}}]}"""
        respond("""{"ok":true,"updated":1,"games":[]}""")
        respond("""{"query":{"pages":{"20":$row}}}""")
        val q = "原神 5.2 卡池 额外词语"
        val result = client.search(free, null, q).single()
        assertEquals(2, sent.size)
        val req = sent.last()
        assertEquals("wiki.biligame.com", req.url.host)
        assertEquals("原神5.2版本前瞻直播总结", req.url.queryParameter("titles"))
        assertFalse(req.url.toString().contains("q="))
        assertTrue(result.title.contains("社区"))
        assertTrue(result.snippet.contains("甲") && result.snippet.contains("乙"))
        assertFalse(result.snippet.contains("==") || result.snippet.contains("其他"))
        assertTrue(FreeSearch.plan(SearchAdapter.FREE, q, 5).last()
            .decode("""{"query":{"pages":{"-1":{"missing":""}}}}""").isEmpty())
    }

    @Test fun bannerSnapshotFiltersGamesVersionsAndNeverSendsTerms() = runBlocking {
        val now = Instant.now().epochSecond
        val sample = """{"ok":true,"updated":$now,"games":[{"id":"genshin","name":"原神","ok":true,
            "cur_ver_name":"6.2","cur_ver":{"first":{"ver":"6.2","start":$now,"end":${now+3600},"chars":[{"n":"甲","r":5}]},
            "second":{"ver":"6.3","start":$now,"end":${now+7200},"chars":[{"n":"乙","r":5}]}},
            "next_ver_name":"6.3","next_ver":{"first":{"start":$now,"end":${now+7200},"chars":[{"n":"丙","r":5}]}}}]}"""
        respond(sample)
        val row = client.search(free, null, "原神 6.2 卡池").single()
        assertEquals("cdn.jsdelivr.net", sent.single().url.host)
        assertNull(sent.single().url.query)
        assertTrue(row.snippet.contains("甲"))
        assertFalse(row.snippet.contains("乙") || row.snippet.contains("丙"))
        assertTrue(FreeSearch.plan(SearchAdapter.FREE, "原神 7.0 卡池", 1).first().decode(sample).isEmpty())
        assertTrue(FreeSearch.plan(SearchAdapter.FREE, "绝区零 6.2 卡池", 1).first().decode(sample).isEmpty())
        assertTrue(FreeSearch.plan(SearchAdapter.FREE, "原神 6.2 武器卡池", 1).first().isMwmbl)
    }

    @Test fun specialistFailureFallsBackOnlyToWeb() = runBlocking {
        val q = "Python 3.13 发布说明"
        respond("unavailable", 503)
        respond(results(q, good))
        val row = client.search(free, null, q).single()
        assertEquals("https://docs.python.org/3.13/whatsnew/3.13.html", sent.first().url.toString())
        assertEquals("api.mwmbl.org", sent.last().url.host)
        assertEquals(2, sent.size)
        assertEquals("Python 3.13 changes", row.title)
    }

    @Test fun pythonExtractRequiresRealHeadingAndMatchingVersion() {
        val step = FreeSearch.plan(SearchAdapter.FREE, "Python 3.12 新特性", 2).first()
        val page = """<h1>What’s New In Python 3.12</h1><section id="summary-release-highlights"><h2>Highlights</h2><p>Test for <b>language changes</b> and updates.</p><section>other"""
        assertTrue(step.decode(page).single().snippet.contains("language changes"))
        assertTrue(step.decode(page.replace("3.12", "3.13")).isEmpty())
        assertTrue(step.decode("<h1>Access denied</h1>").isEmpty())
    }

    @Test fun quoteRequiresFreshTradeAndSupportedPair() {
        val step = FreeSearch.plan(SearchAdapter.FREE, "以太坊 当前价格", 5).single()
        assertEquals("https://api.exchange.coinbase.com/products/ETH-USD/ticker", step.request.url.toString())
        val row = step.decode("""{"price":"12.3","time":"${Instant.now()}"}""").single()
        assertTrue(row.snippet.contains("12.3 USD"))
        assertThrows(SearchException::class.java) {
            step.decode("""{"price":"12.3","time":"2000-01-01T00:00:00Z"}""")
        }
        for (q in listOf("比特币 人民币价格", "bitcoin price 2022", "ethereum price prediction", "BTC ETH price")) {
            assertTrue(FreeSearch.plan(SearchAdapter.FREE, q, 5).first().isMwmbl)
        }
    }

    @Test fun privateInputAndMalformedSettingsCauseNoNetwork() = runBlocking {
        assertTrue(client.search(free, null, "person@example.com").isEmpty())
        assertTrue(client.search(free, null, "13912345678").isEmpty())
        assertFalse(free.copy(allowInsecureHttp = true).isConfigured)
        assertFalse(free.copy(endpoint = "https://other.test/").isConfigured)
        assertFalse(free.copy(hasApiKey = true).isConfigured)
        assertTrue(sent.isEmpty())
    }

    @Test fun fallbackRechecksRevocationAtDispatch() {
        val grant = DispatchPermit()
        afterFirst = { grant.revoke() }
        respond(results("地球"))
        respond(wiki)
        assertThrows(CancellationException::class.java) {
            runBlocking { client.search(free, null, "地球", DispatchPermit(), grant) }
        }
        assertEquals(1, sent.size)
    }

    @Test fun bothModesShareTheSameAnonymousRateGate() = runBlocking {
        respond(results("Python 3.13", good))
        respond(results("Python 3.13", good))
        val a = async { client.search(free, null, "Python 3.13") }
        val b = async { client.search(only, null, "Python 3.13") }
        assertEquals(1, a.await().size)
        assertEquals(1, b.await().size)
        assertEquals(2, sent.size)
        assertTrue(times.last() - times.first() >= 950_000_000L)
    }

    @Test fun encyclopediaPreservesPrimaryTopicAndFiltersWrongYear() {
        val step = FreeSearch.plan(SearchAdapter.FREE, "2026 比赛 冠军", 5).last()
        val rows = step.decode("""{"pages":[
            {"title":"2025年比赛","key":"old","excerpt":"本次比赛冠军及其他若干背景资料。"},
            {"title":"2026年比赛","key":"a","excerpt":"本次比赛的城市、场馆及其他背景资料。"},
            {"title":"2026年青少年比赛","key":"b","excerpt":"青少年比赛的冠军及其他若干背景资料。"}]}""")
        assertEquals(listOf("2026年比赛", "2026年青少年比赛"), rows.map { it.title })
    }

    @Test fun acronymTriesExactThenSpacedOnlyAfterTagPage() = runBlocking {
        val tag = """{"title":"Gptastra","url":"https://dev.to/t/gptastra","content":"Gptastra content on DEV Community"}"""
        val page = """{"title":"GPT Astra article","url":"https://example.test/post","content":"A GPT Astra description from a test article."}"""
        respond(results("GPTAstra", tag))
        respond(results("GPT Astra", page))
        val response = client.searchWithQuery(free, null, "GPTAstra")
        assertEquals(listOf("GPTAstra", "GPT Astra"), sent.map { it.url.queryParameter("q") })
        assertTrue(sent.all { it.url.host == "api.mwmbl.org" })
        assertEquals("GPT Astra", response.executedQuery)
        assertEquals("https://example.test/post", response.results.single().url)
    }

    @Test fun compactProductKeepsExactResultsWithoutUsingMoreQuota() = runBlocking {
        respond(results("ABCProduct", """{"title":"ABCProduct","url":"https://example.test/page","content":"Release documentation and instructions for ABCProduct"}"""))
        val response = client.searchWithQuery(only, null, "ABCProduct")
        assertEquals("ABCProduct", response.executedQuery)
        assertEquals(1, response.results.size)
        assertEquals(1, sent.size)
        for (q in listOf("\"GPTAstra\"", "site:example.test GPTAstra", "GPT", "GPT Astra", "Phone12")) {
            assertEquals(1, FreeSearch.plan(SearchAdapter.MWMBL, q, 5).size)
        }
    }

    @Test fun acronymNeverRetriesRejectionsOrRateLimits() {
        respond("limited", 429)
        val err = assertThrows(SearchException::class.java) {
            runBlocking { client.search(free, null, "GPTAstra") }
        }
        assertEquals(SearchErrorKind.RATE_LIMITED, err.kind)
        assertEquals(1, sent.size)
    }

    @Test fun acronymRechecksPermissionBeforeSecondRequest() {
        val token = DispatchPermit()
        afterFirst = { token.revoke() }
        respond(results("GPTAstra"))
        assertThrows(CancellationException::class.java) {
            runBlocking { client.search(only, null, "GPTAstra", DispatchPermit(), token) }
        }
        assertEquals(1, sent.size)
    }

    @Test fun localFailuresAreSpecificAndNeverExposeRawPatternOrQuery() {
        for (failure in listOf(ExceptionInInitializerError("private-fixture"),
            NoClassDefFoundError("private-fixture"),
            java.util.regex.PatternSyntaxException("private-fixture", "private-fixture", 1))) {
            val e = assertThrows(SearchException::class.java) {
                withSearchCompatibilityGuard { throw failure }
            }
            assertEquals(SearchErrorKind.LOCAL_COMPATIBILITY, e.kind)
            assertFalse(e.message.orEmpty().contains("private-fixture"))
            assertNull(e.cause)
        }
        assertThrows(CancellationException::class.java) {
            withSearchCompatibilityGuard { throw CancellationException() }
        }
        assertThrows(AssertionError::class.java) {
            withSearchCompatibilityGuard { throw AssertionError() }
        }
    }

    @Test fun redirectsAreRefusedAndErrorsDoNotBecomeEmptyEvidence() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/redirect")))
        val err = assertThrows(SearchException::class.java) {
            runBlocking { client.search(only, null, "topic") }
        }
        assertEquals(SearchErrorKind.BAD_RESPONSE, err.kind)
        assertEquals(1, server.requestCount)
    }
}
