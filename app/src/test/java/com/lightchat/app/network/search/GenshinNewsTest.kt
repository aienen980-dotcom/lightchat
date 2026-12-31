package com.lightchat.app.network.search

import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** Local protocol fixtures only. No official text or network connection. */
class GenshinNewsTest {
    private fun lane(query: String, filters: SearchFilters = SearchFilters()) =
        requireNotNull(GenshinNews.lane(query, filters) {})

    private fun post(
        title: String, id: String = "12", date: String = "2026-12-15 18:00:00", link: String = "",
    ) = """{"sTitle":"$title","iInfoId":"$id","sIntro":"","sUrl":"$link",
        "dtStartTime":"$date","dtCreateTime":"2001-01-01 12:00:00",
        "sContent":"<script>hidden()</script><p>Fixture details about the event and its start and end dates.</p>"}"""

    private fun feed(vararg posts: String) = """{"retcode":0,"data":{"list":[${posts.joinToString()}]}}"""

    @Test fun compactChineseQueryUsesFixedListAndSelectsOnlyExactVersion() {
        val data = feed(
            post("7.3版本活动祈愿预告第一期"),
            post("7.30版本更新说明", "2"),
            post("17.3版本活动快报", "3"),
            post("7.3.2版本更新说明", "4"),
            post("7.3版本更新说明", "5"),
            post("7.3版本创作者激励计划", "6"),
            post("其他消息", "7"),
        )
        var matched = 0
        val plan = GenshinNews.lane("原神7.3", SearchFilters()) { matched = it }!!
        val req = plan.step.request
        assertEquals("GenshinNews", plan.name)
        assertEquals("act-api-takumi-static.mihoyo.com", req.url.host)
        assertEquals(req.url, lane("原神 7.4 卡池").step.request.url)
        assertNull(req.header("Authorization"))
        val rows = plan.step.decode(data)
        assertEquals(2,matched)
        assertEquals(listOf("7.3版本更新说明", "7.3版本活动祈愿预告第一期"), rows.map { it.title })
        val wish = lane("原神 7.3 卡池").step.decode(data).single()
        assertEquals("https://ys.mihoyo.com/main/news/detail/12", wish.url)
        assertEquals("2026-12-15", wish.publishedAt)
        assertNull(wish.bodyExcerpt)
        assertEquals("Fixture details about the event and its start and end dates.",wish.sourceExcerpt)
        assertTrue(lane("原神 7.3 下半卡池").step.decode(data).isEmpty())
    }

    @Test fun languagesAndDomainsNeverFallBackToAnotherPublisher() {
        val traditional = lane("原神7.3 site:hoyoverse.com")
        assertEquals("zh-tw",traditional.step.request.url.queryParameter("sLangKey"))
        assertEquals("https://genshin.hoyoverse.com/zh-tw/news/detail/12",
            traditional.step.decode(feed(post("7.3版本更新說明"))).single().url)
        val english = lane("Genshin Impact Version 7.3", SearchFilters(language="en",site="genshin.hoyoverse.com"))
        assertEquals("https://genshin.hoyoverse.com/en/news/detail/12",
            english.step.decode(feed(post("Version 7.3 Update Details"))).single().url)
        assertNull(GenshinNews.lane("原神7.3", SearchFilters(site="hoyolab.com")) {})
        assertNull(GenshinNews.lane("原神7.3", SearchFilters(site="ys.mihoyo.com",language="en")) {})
        for (q in listOf("7.3", "Python 7.3", "原神 7.3.1", "原神 7.2 7.3", "原神 卡池",
                "原神7.3 site:example.org", "原神7.3 site=hoyolab.com")) {
            assertNull(q, GenshinNews.lane(q, SearchFilters()) {})
        }
    }

    @Test fun filtersRejectUndatedOrStalePostsAndExternalTargets() {
        val data = feed(
            post("7.3版本更新说明", "1", "2026-12-14 15:00:00"),
            post("7.3版本更新说明", "2", "invalid"),
            post("7.3版本更新说明", "3", link="https://other.example/"),
            post("7.3版本更新说明", "../4"),
            post("7.3版本更新说明", "5"),
        )
        val result = lane("原神 7.3", SearchFilters(after=LocalDate.parse("2026-12-14"))).step.decode(data)
        assertEquals("https://ys.mihoyo.com/main/news/detail/5",result.single().url)
        assertNull(lane("原神 7.3").step.decode(feed(post("7.3版本公告",date="invalid"))).single().publishedAt)
    }

    @Test fun malformedOrUnavailableFeedIsNotEmptySearch() {
        val step = lane("原神7.3").step
        for (s in listOf("bad data", "{}", """{"retcode":1,"data":{"list":[]}}""")) {
            val err = assertThrows(SearchException::class.java) { step.decode(s) }
            assertEquals(SearchErrorKind.BAD_RESPONSE, err.kind)
        }
        assertTrue(step.decode(feed()).isEmpty())
    }
}
