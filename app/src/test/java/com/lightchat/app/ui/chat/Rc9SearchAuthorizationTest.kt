package com.lightchat.app.ui.chat

import com.lightchat.app.network.WireToolCall
import org.junit.Assert.*
import org.junit.Test

class Rc9SearchAuthorizationTest {
    private fun parse(raw: String) = SearchRoundAuthorization.parse(WireToolCall("test", "web_search", raw))

    @Test fun explicitSearchFields() {
        val request = parse("""{"query":"原神 7.3","site":"Example.Org","language":"zh","count":30,"after":"2026-02-01","before":"2026-03-01","need_content":true}""")!!
        assertEquals("example.org", request.filters.site)
        assertEquals(30, request.filters.count)
        assertEquals("zh", request.filters.language)
        assertTrue(request.filters.needContent)
        assertFalse(parse("""{"query":"Python"}""")!!.filters.needContent)
    }

    @Test fun badOptionsCannotExpandTheGrant() {
        val bad = listOf(
            """"site":"localhost"""", """"site":"a.test/path"""", """"site":"https://a.test"""",
            """"count":0""", """"count":31""", """"count":"30"""", """"count":5,"count":30""",
            """"language":"en lang:zh"""", """"after":"2026-02-29"""",
            """"before":"2026-01-01","after":"2026-01-01"""", """"need_content":"true"""",
            """"query":"replacement"""", """"unknown":true""", """"site":"a.test\n"""",
        )
        for (option in bad) assertNull(option, parse("""{"query":"Python",$option}"""))
        assertNull(parse("{\"query\":\"" + "x".repeat(2000) + "\"}"))
    }

    @Test fun markUnmatchedNumbersWithoutRemappingOrFlaggingYearsAndLinks() {
        val body = "Answer [30] [31] [31] [2026] [32](https://example.org)\n~~~\n[33]\n~~~"
        assertEquals(listOf(31), SearchSourceLinks.unmatched(body, setOf(30)))
    }
}
