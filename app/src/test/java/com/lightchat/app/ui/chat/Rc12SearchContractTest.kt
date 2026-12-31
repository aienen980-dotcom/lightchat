package com.lightchat.app.ui.chat

import com.lightchat.app.network.WireToolCall
import com.lightchat.app.model.SearchAdapter
import org.junit.Assert.*
import org.junit.Test

class Rc12SearchContractTest {
    private fun parse(raw: String) = SearchRoundAuthorization.parse(WireToolCall("test", "web_search", raw))

    @Test fun oneCallCanRequestThirtySourcesAndFiveExcerpts() {
        val call = parse("""{"query":"原神 7.3 卡池","max_results":30,"time_range":"month","language":"zh","read_pages":5}""")
        assertNotNull(call)
        assertEquals(30, call!!.filters.count)
        assertNotNull(call.filters.after)
        assertTrue(call.filters.info().contains("read_pages=5"))
    }

    @Test fun derivedDatesAreLocalButModelSuppliedDatesAndSitesStillNeedGrounding() {
        val relative = parse("""{"query":"Linux","time_range":"month"}""")!!
        assertFalse(relative.containsUngroundedFilters("Linux 最近一个月"))
        assertNotNull(relative.filters.before)
        val explicit = parse("""{"query":"Linux","after":"2026-08-01"}""")!!
        assertTrue(explicit.containsUngroundedFilters("Linux 最近一个月"))
        assertFalse(explicit.containsUngroundedFilters("Linux 2026-08-01 之后"))
        val site = parse("""{"query":"Linux","time_range":"week","site":"private.example.org"}""")!!
        assertTrue(site.containsUngroundedFilters("Linux 最近一周"))
    }

    @Test fun rejectAmbiguousOrInvalidFields() {
        for (bad in listOf(
            """"max_results":30,"count":3""", """"read_pages":6""", """"read_pages":"2"""",
            """"read_pages":1,"read_pages":2""", """"read_pages":3,"need_content":false""",
            """"time_range":"month","after":"2026-01-01"""", """"time_range":"soon"""",
            """"read_url":"https://example.org"""", """"max_results":31"""
        )) assertNull(bad,parse("""{"query":"Linux",$bad}"""))
    }

    @Test fun anExistingTurnCannotInheritNewRecipientsOrPageConsent() {
        val adapter = SearchAdapter.AGGREGATE
        val settings = com.lightchat.app.model.SearchSettings(adapter,adapter.defaultEndpoint)
        val grant = SearchDestinationGrant.capture(settings)!!
        assertTrue(grant.permits(settings))
        assertFalse(grant.permits(settings.copy(aggregate=settings.aggregate.copy(bing=true))))
        assertFalse(grant.permits(settings.copy(aggregate=settings.aggregate.copy(pages=true))))
        assertFalse(grant.permits(settings.copy(aggregate=settings.aggregate.copy(searx="https://example.org/search"))))
    }

    @Test fun aggregationIsExplicitAndKeyless() {
        val adapter = SearchAdapter.fromStored("AGGREGATE")
        assertTrue(adapter.fixedAnonymous)
        assertFalse(adapter.requiresKey)
        assertEquals(30, adapter.resultLimit)
        assertNotEquals(adapter, SearchAdapter.fromStored("FREE"))
        assertFalse(adapter.acceptsEndpoint("https://other.test", false))
    }
}
