package com.lightchat.app.network.search

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Rc15PageTableTest {
    private val query = "Regional Index Atlas-6.3 Dawn site:example.org"
    private val start = """<html><head><meta name="pubdate" content="2025-04-18"></head><body><main>"""
    private val heading = """<table><thead><tr><th>Name</th><th>Regional Index (pts)</th><th>Speed (m/s)</th></tr></thead><tbody>"""
    private val target = """<tr><th scope="row"><a href="/atlas">Atlas 6.3 Dawn</a></th><td>74.2</td><td>23</td></tr>"""
    private val end = "</tbody></table></main></body></html>"
    private val tail = "<p>" + "x".repeat(400_000)
    private val adjacent = listOf("Atlas 6.30 Dawn", "Atlas 6.3.1 Dawn", "Atlas 6.3 Dusk", "AltAtlas 6.3 Dawn",
        "Atlas 6.3 Dawn Turbo", "Boreas 6.3 Dawn").joinToString("") { target.replace("Atlas 6.3 Dawn", it).replace("74.2", "97.1") }

    private fun read(html: String, q: String = query, disposition: String? = null): PublicPages.Extraction {
        val res = Response.Builder().request(PublicPages.request("https://example.org/article/123")!!)
            .protocol(Protocol.HTTP_1_1).message("test").code(200)
            .apply { if (disposition != null) header("Content-Disposition",disposition) }
            .body(html.toResponseBody("text/html".toMediaType())).build()
        return res.use { PublicPages.parse(it, q) }
    }

    @Test fun extractsOnlyMatchingRowWithItsColumnLabelsAndUnits() {
        val result = read(start + heading + adjacent + target + adjacent + end)
        assertEquals("table_row", result.reason)
        assertEquals("2025-04-18", result.publishedAt)
        assertEquals("Name: Atlas 6.3 Dawn | Regional Index (pts): 74.2 | Speed (m/s): 23", result.excerpt)
        assertNull(read(start + heading + adjacent + end).excerpt)
    }

    @Test fun neverUsesAnAdjacentScoreAsAVersionOrAHeaderAsAName() {
        val wrong = target.replace("Atlas 6.3 Dawn", "Atlas Dawn").replace("74.2", "6.3")
        assertNull(read(start + heading + wrong + end).excerpt)
        assertNull(read(start + heading + target + end, "Regional Index").excerpt)
        assertNull(read(start + heading + target.replace("Atlas 6.3 Dawn", "Atlas Dusk") + end, "Atlas Dawn score").excerpt)
        assertNotNull(read(start + heading + target.replace("Atlas 6.3 Dawn", "Atlas Dawn") + end, "Atlas Dawn score").excerpt)
        val chinese = "<table><tr><th>设备</th><th>重量 (克)</th></tr><tr><td>海风4.8</td><td>120</td></tr></table>"
        assertEquals("设备: 海风4.8 | 重量 (克): 120", read(chinese, "海风4.8 重量").excerpt)
    }

    @Test fun noHiddenOrMisalignedCellsOrNavigationEvidence() {
        for (row in listOf(target.replace("<tr>", "<tr hidden>"), target.replace("<td>", "<td data-nosnippet>"),
            target.replace("<td>", "<td style='display:none'>"), target.replace("<td>", "<td colspan=2>"),
            target.replace("<th ", "<th rowspan=2 "), target.replace("</tr>", "<td>more</td></tr>"))) {
            assertNull(read(start + heading + row + end).excerpt)
        }
        assertNull(read(start + "<div role=navigation>" + heading + target + end).excerpt)
        assertEquals("robots", read(start.replace("</head>", "<meta name=robots content=noai></head>") + heading + target + end).reason)
    }

    @Test fun prefixRequiresACompleteRowAndStillReturnsOnlyOneRow() {
        val result = read(start + heading + adjacent + target + "</tbody></table>" + tail)
        assertEquals("page_prefix", result.reason)
        assertEquals("Name: Atlas 6.3 Dawn | Regional Index (pts): 74.2 | Speed (m/s): 23", result.excerpt)
        assertNull(read(start + heading + adjacent + target.substringBefore("</tr>") + "x".repeat(400_000)).excerpt)
    }

    @Test fun unrelatedVersionElsewhereIsNotAnExactSubjectMatch() {
        val unrelated = "<p>Atlas 3.4 achieved the fastest time on the course. " +
            "Boreas 6.3 Dawn was more efficient on steep climbs.</p>"
        assertNull(read(start + unrelated, "Atlas 6.3").excerpt)
        assertNotNull(read(start + unrelated, "Boreas 6.3").excerpt)
    }

    @Test fun explicitLinkSummaryReturnsFirstSubstantialVisibleParagraphOnly() {
        val first = "This outdoor weather station has recorded daily temperatures across every season since the early 1900s."
        val second = "The data supplied by these instruments are available at the visitor center every morning at sunrise."
        val page = start + "<nav><p>$second</p></nav><p hidden>$second</p><p>Menu</p><p>$first</p><p>$second</p>"
        assertEquals(first, read(page, "").excerpt)
        assertEquals(first, read(page + tail, "").excerpt)
        assertEquals("page_prefix", read(page + tail, "").reason)
        assertNull(read(start + "<p>$first" + "x".repeat(400_000), "").excerpt)
        assertNull(read(start + "<p data-nosnippet>$second</p>", "").excerpt)
        assertNull(read(page, "site:example.org").excerpt)
    }

    @Test fun releaseNotesCanMentionFeaturesBetweenTheNameAndVersionInTheQuery() {
        val article = "<p>Python 3.14.0 brings a new generation of useful features, including changes to error messages and diagnostics.</p>"
        assertNotNull(read(article, "Python release notes new changes 3.14.0").excerpt)
        val tree = "<p>SQLite 3.45.0 introduced JSONB storage and a binary representation of the internal parse tree.</p>"
        assertNotNull(read(tree, "SQLite JSONB parse tree 3.45.0").excerpt)
        assertNull(read(tree, "SQLite JSONB parse tree 3.45.1").excerpt)
    }

    @Test fun inlineAndLayeredHeadersAreAllowedOnlyForAlignedRows() {
        val group = """<tr><th colSpan="1"></th><th colSpan="1">Ratings</th><th colSpan="1">Motion</th></tr>"""
        val table = start + heading.replace("<thead>", "<thead>$group") + target + end + tail
        val excerpt = read(table, disposition = "inline").excerpt
        assertEquals("Name: Atlas 6.3 Dawn | Regional Index (pts): 74.2 | Speed (m/s): 23", excerpt)
        assertNull(read(table.replace("colSpan=\"1\"","colSpan=\"2\"")).excerpt)
        assertNull(read(table.replace("Ratings</th>","Ratings</th><th>extra</th>")).excerpt)
        for (value in listOf("attachment", "attachment; filename=bad.exe", "inline; filename=bad.exe", "other")) {
            assertEquals("attachment", read(table, disposition=value).reason)
        }
    }

    @Test fun qualifiedEditionMustBeExplicitForAnExactRow() {
        val table = start + heading + target.replace("Dawn","Dawn Max") + end
        assertNull(read(table).excerpt)
        assertTrue(read(table,"Atlas-6.3 Dawn Max").excerpt!!.contains("Dawn Max"))
    }
}
