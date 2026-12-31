package com.lightchat.app.network.search

import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.WireMessage
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPlannerTest {
    private val messages = listOf(
        WireMessage(role = "user", content = "What changed in Kotlin 3.0?"),
        WireMessage(role = "assistant", content = "Let me check."),
        WireMessage(role = "user", content = "Today please."),
    )

    @Test
    fun autoAndOnUseModelChoiceAndCarryRecentConversation() {
        val auto = SearchPlanner.prompt(SearchMode.AUTO, messages, LocalDate.of(2026, 12, 24))
        assertTrue(auto.contains("AUTO: return a query only when a web search would materially improve"))
        assertTrue(auto.contains("Today is 2026-12-24."))
        assertTrue(auto.contains("user: What changed in Kotlin 3.0?"))
        assertTrue(auto.contains("assistant: Let me check."))
        assertTrue(auto.contains("Return exactly: {\"query\":\"concise search query\"}"))

        val on = SearchPlanner.prompt(SearchMode.ON, messages, LocalDate.of(2026, 12, 24))
        assertTrue(on.contains("ON: always return a non-empty query."))
    }

    @Test
    fun promptTruncatesLongMessagesAndKeepsOnlyRecentHistory() {
        val many = (1..14).map { WireMessage(role = "user", content = "message-$it " + "x".repeat(1000)) }

        val prompt = SearchPlanner.prompt(SearchMode.AUTO, many, LocalDate.of(2026, 12, 24))

        assertTrue(prompt.contains("user: message-14"))
        assertTrue(prompt.contains("user: message-3"))
        assertTrue(!prompt.contains("message-2 "))
        assertTrue(!prompt.contains("x".repeat(801)))
    }

    @Test
    fun promptProtectsNamedEntitiesAndRequiresDisambiguation() {
        val prompt = SearchPlanner.prompt(SearchMode.AUTO, messages, LocalDate.of(2026, 12, 24))
        assertTrue(prompt.contains("Recent conversation (oldest first; the last user message is the request to plan for):"))
        assertTrue(prompt.contains("Preserve named entities exactly as the user wrote them"))
        assertTrue(prompt.contains("spelling, capitalization, punctuation, handles, usernames, and creator names"))
        assertTrue(prompt.contains("keep \"xQc\" as \"xQc\""))
        assertTrue(prompt.contains("never turn \"xQc\" into \"XQC\""))
        assertTrue(prompt.contains("acronym, paper title, organization, or a different same-name entity"))
        assertTrue(prompt.contains("choose the sense most likely from the recent conversation"))
        assertTrue(prompt.contains("add disambiguating context to the query"))
        assertTrue(prompt.contains("keep that wording in the query instead of substituting a different name"))
        assertTrue(prompt.contains("Write the query in the language of the latest user message; do not translate proper names."))
    }

    @Test
    fun preserveEntityCasingRestoresHandlesAndCamelCaseNames() {
        assertEquals(
            "xQc vibe coding stream notes",
            SearchPlanner.preserveEntityCasing(
                "xQc Vibe Coding stream notes",
                "xqc vibe coding stream notes",
            ),
        )
        assertEquals(
            "xQc streamer vibe coding",
            SearchPlanner.preserveEntityCasing(
                "xQc Vibe Coding",
                "XQC streamer vibe coding",
            ),
        )
        assertEquals(
            "@SomeCreator iPhone review",
            SearchPlanner.preserveEntityCasing(
                "@SomeCreator iPhone review",
                "somecreator iphone review",
            ),
        )
        // Sentence-initial capitalization is not distinctive and is left alone.
        assertEquals(
            "kotlin release notes",
            SearchPlanner.preserveEntityCasing(
                "Kotlin release notes",
                "kotlin release notes",
            ),
        )
        assertEquals("", SearchPlanner.preserveEntityCasing(null, ""))
    }

    @Test
    fun secondQueryRetriesOnlyWhenEmptyOrOffEntity() {
        val user = "xQc Vibe Coding setup"
        val offEntity = listOf(
            com.lightchat.app.model.SearchResult(
                "XQC: a formal verification tool",
                "https://example.com/xqc-paper",
                "XQC paper abstract",
            ),
        )
        assertEquals(user, SearchPlanner.secondQuery(user, "XQC paper", offEntity))
        assertEquals(user, SearchPlanner.secondQuery(user, "XQC paper", emptyList()))

        // User's exact casing already appears: no second request.
        val onEntity = listOf(
            com.lightchat.app.model.SearchResult(
                "xQc Vibe Coding stream",
                "https://example.com/xqc",
                "xQc talks about Vibe Coding",
            ),
        )
        assertNull(SearchPlanner.secondQuery(user, "XQC", onEntity))
        // First query already is the user's wording.
        assertNull(SearchPlanner.secondQuery(user, user, emptyList()))
        // Results that never mention the name do not trigger a paid retry.
        val unrelated = listOf(
            com.lightchat.app.model.SearchResult("Kotlin news", "https://example.com/k", "release"),
        )
        assertNull(SearchPlanner.secondQuery(user, "XQC paper", unrelated))
        assertNull(SearchPlanner.secondQuery("   ", "anything", emptyList()))
    }

    @Test
    fun xQcPlannerAndKeywordFallbackKeepTheEntityWording() {
        val xqcMessages = listOf(
            WireMessage(role = "user", content = "Have you seen xQc's new Vibe Coding video?"),
        )
        val prompt = SearchPlanner.prompt(SearchMode.AUTO, xqcMessages, LocalDate.of(2026, 12, 24))
        assertTrue(prompt.contains("user: Have you seen xQc's new Vibe Coding video?"))
        assertTrue(prompt.contains("keep \"xQc\" as \"xQc\""))

        val fallback = SearchQueryPlanner.plan(SearchMode.AUTO, "search xQc's new Vibe Coding video")
        assertTrue(fallback != null && fallback.contains("xQc"))
    }

    @Test
    fun parseReadsQueryOrNoSearchDecisionAndToleratesCodeFences() {
        assertEquals(SearchPlanner.Plan("kotlin 3.0 release notes"), SearchPlanner.parse("{\"query\":\"kotlin 3.0 release notes\"}"))
        assertEquals(SearchPlanner.Plan(null), SearchPlanner.parse("{\"query\":null}"))
        assertEquals(SearchPlanner.Plan(null), SearchPlanner.parse("{\"query\":  \"  \"}"))
        assertEquals(
            SearchPlanner.Plan("weather Shanghai today"),
            SearchPlanner.parse("```json\n{\"query\":\"weather Shanghai today\"}\n```"),
        )
    }

    @Test
    fun parseRejectsUnusableRepliesAndBoundsQuery() {
        assertNull(SearchPlanner.parse(""))
        assertNull(SearchPlanner.parse("plain text"))
        assertNull(SearchPlanner.parse("{\"other\":\"x\"}"))
        assertNull(SearchPlanner.parse("{\"query\":42}"))
        assertNull(SearchPlanner.parse("{\"query\":\"unterminated\""))

        val query = SearchPlanner.parse("{\"query\":\"" + "a".repeat(SearchPlanner.MAX_QUERY_CHARS + 50) + "\"}")
        assertEquals(SearchPlanner.MAX_QUERY_CHARS, query?.query?.length)
    }
}
