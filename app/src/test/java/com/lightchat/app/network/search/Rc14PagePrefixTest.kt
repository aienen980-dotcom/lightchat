package com.lightchat.app.network.search

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class Rc14PagePrefixTest {
    private val page = "<html><head><meta property='article:published_time' content='2025-03-22'></head><body><main>"
    private val lead = "<p>Explorers observed quiet weather during the morning over high ground on their long mountain hike.</p>"
    private val relevant = "<p>Explorers mapped the summit at an elevation of 1245 metres. " +
        "They measured it from the riverbank. ".repeat(24) + "</p>"
    private val tail = "<p>" + "later ".repeat(70_000) + "</p></main></body></html>"

    private fun read(
        html: String, query: String = "explorers summit elevation", mime: String = "text/html",
        status: Int = 200, robots: String? = null, chunked: Buffer? = null,
    ): PublicPages.Extraction {
        val type = mime.toMediaType()
        val res = Response.Builder().request(PublicPages.request("https://example.org/story")!!)
            .protocol(Protocol.HTTP_1_1).message("test").code(status)
            .apply { if (robots != null) header("X-Robots-Tag", robots) }
            .body(chunked?.writeUtf8(html)?.asResponseBody(type, -1L) ?: html.toResponseBody(type))
            .build()
        return res.use { PublicPages.parse(it, query) }
    }

    @Test fun markedPartialExtractionRequiresCompletedRelevantParagraph() {
        val r = read(page + lead + relevant + tail)
        assertEquals("page_prefix", r.reason)
        assertEquals("2025-03-22", r.publishedAt)
        val text = requireNotNull(r.excerpt)
        assertTrue("1245 metres" in text)
        assertFalse("weather" in text || "later" in text)
        assertTrue(text.length <= 700)
    }

    @Test fun onlyConsumeThePrefixOfAnUnknownLengthResponse() {
        val buffer = Buffer()
        val html = page + relevant + tail
        val r = read(html, chunked = buffer)
        assertEquals("page_prefix", r.reason)
        assertNotNull(r.excerpt)
        assertEquals(html.length - 384L * 1024, buffer.size)
    }

    @Test fun noHiddenOrPartialTextAndNoBodyDatesFromIncompletePage() {
        val hidden = "<aside>$relevant</aside><template>$relevant</template>" +
            "<div data-nosnippet>$relevant</div><div hidden>$relevant</div><script>$relevant</script>"
        val unclosed = page + hidden + "<p>Explorers mapped the summit. " + "x".repeat(410_000)
        assertNull(read(unclosed).excerpt)
        assertNull(read(page + relevant + tail, query = "electrical circuits").excerpt)
        assertNull(read(page + relevant + tail, query = "explorers satellite orbit").excerpt)
        val noHeadDate = "<html><head></head><body><main><time pubdate datetime='2001-03-20'></time>"
        val valid = read(noHeadDate + hidden + lead + tail, query = "weather")
        assertNull(valid.publishedAt)
        assertFalse("1245" in requireNotNull(valid.excerpt))
    }

    @Test fun largeResponsesStillRequirePermittedHtmlAndAnExplicitHeadBoundary() {
        assertEquals("oversize", read(page + relevant + tail, mime = "text/plain").reason)
        assertEquals("oversize", read("<article>$relevant</article>" + tail).reason)
        assertEquals("oversize", read(page + "<br>".repeat(20_000) + relevant + tail).reason)
        assertEquals("robots", read(page + relevant + tail, robots = "nosnippet").reason)
        assertEquals("robots", read(page.replace("</head>", "<meta name=robots content=noai></head>") + relevant + tail).reason)
        assertEquals("redirect", read(page + relevant + tail, status = 301).reason)
        assertEquals("http_error", read(page + relevant + tail, status = 206).reason)
    }

    @Test fun shortChineseParagraphAndExactVersionRequired() {
        val paragraph = "<p>海风 4.8 版本已经公开发布，产品新增多种视频格式导出功能，可在设置中找到。</p>"
        assertNotNull(read(page + paragraph + tail, "海风4.8").excerpt)
        assertNull(read(page + paragraph + tail, "海风4.80").excerpt)
        assertNull(read(page + paragraph + tail, "河流4.8").excerpt)
    }

    @Test fun explicitPublishedFieldsOnlyAndNoInventedZone() {
        fun stamp(k: String, v: String) =
            read("<head><meta name='$k' content='$v'></head><article>$lead</article>").publishedAt
        assertEquals("2025-02-12T11:00:00+08:00", stamp("pub_date", "2025-02-12 11:00:00+0800"))
        assertEquals("2025-02-12", stamp("DCTERMS.issued", "2025-02-12 11:00:00"))
        assertEquals("2025-02-12", stamp("og:published_time", "2025-02-12"))
        assertNull(stamp("DCTERMS.modified", "2025-02-12"))
        assertNull(stamp("pub_date", "2025-02-30 11:00:00+0800"))
        assertNull(stamp("pub_date", "2025-02-12 11:00:00+2500"))
    }
}
