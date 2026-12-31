package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

internal const val DSML_SAMPLE = """<｜｜DSML｜｜calls>
<｜｜DSML｜｜invoke name="web_search">
<｜｜DSML｜｜parameter name="query" string="true">NEVER_DISPATCH</｜｜DSML｜｜parameter>
<｜｜DSML｜｜parameter name="language" string="true">zh</｜｜DSML｜｜parameter>
</｜｜DSML｜｜invoke>
</｜｜DSML｜｜calls>"""

class Rc16MarkupTest {
    private fun checkChunks(text: String, expected: String, removed: Boolean = true) {
        for (step in 1..text.length) {
            val filter = ToolMarkupFilter()
            val output = StringBuilder()
            for (part in text.chunked(step)) {
                output.append(filter.append(part))
                assertTrue("Leaked prefix at $step", expected.startsWith(output))
            }
            output.append(filter.finish())
            assertEquals(expected, output.toString())
            assertEquals(removed, filter.removed)
        }
    }

    @Test fun everySplitSuppressesScreenshotWithoutFlashing() = checkChunks(DSML_SAMPLE, "")
    @Test fun preservesBothSidesAndCitations() = checkChunks("开始$DSML_SAMPLE 结尾 [1]", "开始 结尾 [1]")
    @Test fun singleAndAsciiBars() = checkChunks(DSML_SAMPLE.replace("｜｜","|").replace("calls","function_calls"), "")
    @Test fun spacedCaseInsensitiveTags() =
        checkChunks("a< | | DsMl | | tool_calls>ignored</ | | DSML | | tool_calls>b", "ab")
    @Test fun standaloneInvoke() = checkChunks("A<｜DSML｜invoke name='other'>bad</｜DSML｜invoke>B", "AB")
    @Test fun sameNameNestedBlocks() = checkChunks("<|DSML|calls>$DSML_SAMPLE!</|DSML|calls>ok", "ok")
    @Test fun multipleBlocks() = checkChunks("x$DSML_SAMPLE$DSML_SAMPLE!", "x!")
    @Test fun partialAndUnclosed() {
        checkChunks("ok <|DSML|inv", "ok ")
        checkChunks("ok " + DSML_SAMPLE.take(127), "ok ")
    }
    @Test fun unrelatedHtmlAndDslAreNotCalls() {
        val sample = "<|DSML|classification>ok</|DSML|classification> <div>body</div>"
        checkChunks(sample,sample,false)
    }
    @Test fun boundedOversizeTag() {
        val filter = ToolMarkupFilter()
        assertEquals("",filter.append("<|DSML|invoke name='"+"x".repeat(100000)))
        assertEquals("ok",filter.append("'>secret</|DSML|invoke>ok"))
    }
    @Test fun mathAndMarkupStayIntact() {
        val text = "x < y && y > z， <a href=\"a\">正文</a> <think> |DSML| <|other|calls> 1<2 <"
        checkChunks(text, text, false)
    }
    @Test fun keepsCodeExamples() {
        val ticks = "\u0060".repeat(3)
        val example = "$ticks\n$DSML_SAMPLE\n$ticks\n\u0060<|DSML|invoke>\u0060"
        checkChunks(example + DSML_SAMPLE, example)
        checkChunks("~~~xml\n$DSML_SAMPLE\n~~~\n", "~~~xml\n$DSML_SAMPLE\n~~~\n", false)
    }
    @Test fun historicalRowsHaveVisibleFallback() {
        assertEquals("retry", ToolMarkupFilter.historical(DSML_SAMPLE + "\n") { "retry" })
        assertEquals("ok", ToolMarkupFilter.historical("ok$DSML_SAMPLE") { "retry" })
        assertEquals("DSML", ToolMarkupFilter.historical("DSML") { "retry" })
    }
}
