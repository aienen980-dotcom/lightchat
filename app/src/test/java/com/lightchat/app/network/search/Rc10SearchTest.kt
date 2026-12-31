package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchResult
import com.lightchat.app.model.SearchSettings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Provider fixtures only. Even requests for fixed anonymous hosts terminate on loopback. */
class Rc10SearchTest {
    private fun search(
        provider: SearchAdapter, query: String, response: String,
        filters: SearchFilters = SearchFilters(), limit: Int = 1,
    ): SearchResponse = MockWebServer().use { server ->
        server.start()
        server.enqueue(MockResponse().setBody(response))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url("/test")).build())
        }.build()
        try {
            val settings = SearchSettings(provider, provider.defaultEndpoint, hasApiKey = provider.requiresKey,
                maxResults = limit, timeoutSeconds = 5)
            runBlocking {
                SearchClient(http).searchWithQuery(settings, "fixture".takeIf { provider.requiresKey },
                    query, filters = filters)
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    private fun item(title: String, link: String, description: String) =
        "<item><title>$title</title><link>$link</link><description>$description</description></item>"

    private fun feed(vararg items: String) =
        "<rss><channel>" + items.joinToString("") + "</channel></rss>"

    @Test fun bingDoesNotConfuseTwoGamesSharingVersionAndTopic() {
        val rss = feed(
            item("崩坏 7.3 卡池", "https://other.test/news", "崩坏 7.3 卡池详细更新内容"),
            item("原神 7.3 卡池", "https://game.test/news", "原神本次祈愿安排"),
        )
        assertEquals(listOf("https://game.test/news"), BingRss.parse(rss, "原神 7.3 卡池", 30).map { it.url })
    }

    @Test fun bingYearIsAConstraintEvenWhenSeveralOtherTermsMatch() {
        val rss = feed(item("原神 2025 卡池", "https://old.test/news", "原神上年度卡池活动介绍"))
        assertTrue(BingRss.parse(rss, "原神 2026 卡池", 30).isEmpty())
    }

    @Test fun bingHonorsExactPhrase() {
        val rss = feed(item("Python tutorials", "https://other.test/news", "Python release dates and new notes"))
        assertTrue(BingRss.parse(rss, """Python "release notes"""", 30).isEmpty())
    }

    @Test fun deepSeekShortContentWithoutSummaryIsCountedOnceAsBody() {
        val text = "Unique original paragraph from the source."
        val response = search(SearchAdapter.DEEPSEEK, "Python",
            """{"results":[{"url":"https://example.org/doc","title":"Python","content":"$text","summary":"","snippet":""}]}""",
            filters = SearchFilters(needContent = true))
        assertEquals(text, response.results.single().bodyExcerpt)
        val prompt = SearchPrompt.toolResult("Python", response.results, source = "deepseek",
            registry = SearchSources.CitationRegistry())
        assertTrue(prompt.contains("Body excerpt: $text"))
        assertEquals(1, prompt.split(text).size - 1)
    }

    @Test fun deepSeekRejectsUnusableUrlBeforeTakingTopHit() {
        val response = search(SearchAdapter.DEEPSEEK, "Python", """{"results":[
            {"url":"https://example.org/doc?token=fixture","title":"Python","summary":"Top ranked private page","rerank_score":3},
            {"url":"https://example.org/public","title":"Python","summary":"Public document","rerank_score":2}
        ]}""")
        assertEquals(2, response.candidateCount)
        assertEquals("https://example.org/public", response.results.single().url)
    }

    @Test fun bingRejectsUnusableUrlBeforeTakingTopHit() {
        val response = search(SearchAdapter.BING, "Python", feed(
            item("Python", "https://example.org/doc?token=fixture", "Python notes for a private listing"),
            item("Python", "https://example.org/public", "Python public release notes"),
        ))
        assertEquals(2, response.candidateCount)
        assertEquals("https://example.org/public", response.results.single().url)
    }

    @Test fun anonymousRejectsUnusableUrlBeforeTakingTopHit() {
        val response = search(SearchAdapter.MWMBL, "Python", """{"query":"Python","results":[
            {"url":"https://example.org/doc?token=fixture","title":"Python","content":"Python notes for a private listing"},
            {"url":"https://example.org/public","title":"Python","content":"Python public release notes"}
        ]}""")
        assertEquals(2, response.candidateCount)
        assertEquals("https://example.org/public", response.results.single().url)
    }

    @Test fun anonymousLanguageFilterRunsBeforeMergingNewsLocales() {
        val response = search(SearchAdapter.MWMBL, "Genshin", """{"query":"Genshin","results":[
            {"url":"https://example.org/en/news/123","title":"Genshin","content":"Genshin announcements available via the news page in English."},
            {"url":"https://example.org/zh-cn/news/123","title":"Genshin","content":"Genshin 最新游戏活动和池子信息。"}
        ]}""", filters = SearchFilters(language = "zh"))
        assertEquals(2, response.candidateCount)
        assertEquals(listOf("https://example.org/zh-cn/news/123"), response.results.map { it.url })
    }

    @Test fun siteFilterUsesFullDnsNameRatherThanDisplayPrefix() {
        val prefix = "a".repeat(53) + "." + "b".repeat(50) + ".docs.python.org"
        assertEquals(120, prefix.length)
        val filters = SearchFilters(site = "python.org")
        fun result(host: String) = SearchResult("Python", "https://$host/doc", "Python guides")
        assertFalse(filters.allows(result("$prefix.other.test")))
        assertTrue(filters.allows(result("sub.$prefix")))
    }
}
