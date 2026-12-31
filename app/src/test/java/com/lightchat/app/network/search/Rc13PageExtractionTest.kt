package com.lightchat.app.network.search

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Rc13PageExtractionTest {
    private fun parse(html: String, query: String = "原神7.3卡池", code: Int = 200,
                      mime: String = "text/html", robots: String? = null): PublicPages.Extraction {
        val res = Response.Builder().request(PublicPages.request("https://example.org/news/123")!!)
            .protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .apply { if (robots != null) header("X-Robots-Tag", robots) }
            .body(html.toResponseBody(mime.toMediaType())).build()
        return res.use { PublicPages.parse(it, query) }
    }

    private val story = "<article>原神 7.3 版本更新说明。上半期角色祈愿卡池的具体时间以游戏内公告为准。</article>"

    @Test fun chineseQuestionWithNoSpacesAcceptsShortVisibleParagraphAndProperPublication() {
        val result = parse("""<meta property="article:modified_time" content="2026-12-31">
            <meta property="article:published_time" content="2026-12-16T08:30:00+08:00">
            <nav>skip</nav><div hidden>ad</div>$story""")
        assertNull(result.reason)
        assertEquals("2026-12-16T08:30:00+08:00",result.publishedAt)
        val snippet = requireNotNull(result.excerpt)
        assertTrue(snippet.startsWith("原神 7.3"))
        assertFalse(snippet.contains("skip"))
    }

    @Test fun versionNeedsExactBoundariesAndSubject() {
        for (wrong in listOf("17.3","7.30","7.31","7.3.1","7.4")) {
            assertNull(wrong,parse(story.replace("7.3",wrong)).excerpt)
        }
        assertNull(parse(story.replace("原神","其他游戏")).excerpt)
        assertNotNull(parse(story, "原神7.3 site:example.org").excerpt)
    }

    @Test fun bodyWindowCentersActualMatchAndExcludesHiddenElements() {
        val page = "<main>" + "旧版 17.3 目录。".repeat(110) +
            "<div style='display: none'>ignore this fake</div>" +
            "原神 7.3 卡池说明，角色祈愿阶段列表。" + "细节以游戏内为准。".repeat(100) + "</main>"
        val excerpt = parse(page).excerpt!!
        assertTrue(excerpt.length <= 700)
        assertTrue(excerpt.contains("原神 7.3 卡池"))
        assertFalse(excerpt.contains("fake"))
    }

    @Test fun recognizesArticleJsonLdAndPublicationTimeNotModificationTime() {
        val header = """<script type="application/ld+json">{"@graph":[
            {"@type":"WebSite","datePublished":"2000-01-01"},
            {"@type":"NewsArticle","dateModified":"2026-12-31","datePublished":"2026-12-15"}
        ]}</script>"""
        assertEquals("2026-12-15",parse(header+story).publishedAt)
        assertEquals("2026-12-16",parse("<time itemprop=datePublished datetime=2026-12-16></time>"+story).publishedAt)
        assertNull(parse("<meta itemprop=dateModified content=2026-12-16><time datetime=2026-12-16></time>"+story).publishedAt)
        assertNull(parse("<meta property='article:published_time' content='2026-02-30'>"+story).publishedAt)
        assertNull(parse("<script type='application/ld+json'>invalid</script>"+story).publishedAt)
    }

    @Test fun skippedPagesHaveExplicitClosedReasons() {
        assertEquals("redirect",parse(story,code=302).reason)
        assertEquals("http_error",parse(story,code=403).reason)
        assertEquals("unsupported_type",parse(story,mime="application/json").reason)
        assertEquals("too_short",parse("<article>原神7.3</article>").reason)
        assertEquals("oversize",parse("x".repeat(400_000)).reason)
        assertEquals("robots",parse(story,robots="nosnippet").reason)
        assertEquals("robots",parse("<meta name=robots content='max-snippet:0'>"+story).reason)
        assertEquals("unrelated",parse(story,"Python 3.14").reason)
    }

    @Test fun permitsOnlyBoundedNewsSelectorsAndNoUntrustedQuery() {
        assertNotNull(PublicPages.request("https://example.org/news/detail?id=1234&lang=zh-cn"))
        assertNotNull(PublicPages.request("https://example.org/article/999?lang=zh-cn"))
        for (s in listOf("/news?id=1&id=2","/news?id=1&x=2","/news?id=1&api_key=fixture",
            "/news?id=https%3A%2F%2Fexample.com","/item?id=11","/news/123?lang=foo.bar",
            "/news?token=123","/news?id=42%26action%3Ddelete","/news?article_id=123&news_id=1")) {
            assertNull(s, PublicPages.request("https://example.org"+s))
        }
    }
}
