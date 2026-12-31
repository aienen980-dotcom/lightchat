package com.lightchat.app.ui.chat

import com.lightchat.app.R
import com.lightchat.app.model.SearchResult
import com.lightchat.app.network.search.SearchPrompt
import com.lightchat.app.network.search.SearchSources
import org.junit.Assert.*
import org.junit.Test

class Rc15DiagnosticsTest {
    private val row = SearchResult("Aster 4.2", "https://example.org/model", "Model reports")

    private fun empty(notes: List<String>, attempts: Int = 0) = SearchPrompt.toolResult(
        query = "Aster 4.2 benchmark", source = "aggregate", results = emptyList(),
        candidateCount = 17, reason = SearchPrompt.emptyReason(17, notes),
        pagesAttempted = attempts, pageNotes = notes,
    )

    @Test fun offSiteCandidatesAreNotSeventeenEligiblePagesOrEvidenceOfDisabledReading() {
        val report = empty(listOf("reading_enabled", "no_results", "site_no_match"))
        assertTrue(report.contains("candidate_count: 17"))
        assertTrue(report.contains("reason: site_no_match"))
        assertTrue(report.contains("page_reading: enabled"))
        assertTrue(report.contains("page_attempts: 0  body_excerpts: 0"))
        assertTrue(report.contains("No eligible result reached the page reader."))
        assertFalse(report.contains("reason: filtered"))
        assertFalse(report.contains("disabled"))
    }

    @Test fun noEvidenceOfPermissionNeverTurnsIntoARequestToEnableReading() {
        assertTrue(empty(listOf("no_results")).contains("page_reading: unknown"))
        assertTrue(empty(listOf("snippets_requested")).contains("page_reading: snippets_only_this_call"))
        assertTrue(empty(listOf("disabled")).contains("page_reading: disabled"))
        val report = empty(listOf("weak_candidates", "reading_enabled", "proxy", "candidate_unverified"))
        assertTrue(report.contains("reason: candidate_unverified"))
        assertTrue(report.contains("page_reading: enabled"))
        assertTrue(report.contains("Proxy prevented"))
    }

    @Test fun failedVerificationAfterFetchingDoesNotClaimThatNoPageReachedTheReader() {
        val notes = listOf("reading_enabled", "no_results", "candidate_unverified", "version_unverified")
        val report = empty(notes, attempts = 1)
        assertTrue(report.contains("reason: version_unverified"))
        assertFalse(report.contains("No eligible result reached"))
        assertEquals("language_unverified", SearchPrompt.emptyReason(3, listOf("no_results", "language_unverified")))
        assertEquals("no_hits", SearchPrompt.emptyReason(0, emptyList()))
        assertEquals("unknown_citation", SearchPrompt.emptyReason(null, listOf("reading_enabled", "unknown_citation"), true))
    }

    @Test fun aSubjectRetryAndATableDoNotJustifyGuessingTheMetric() {
        val report = SearchPrompt.toolResult("Aster 4.2", listOf(row.copy(bodyExcerpt = "Aster 4.2 | Price 17")),
            source = "aggregate", registry = SearchSources.CitationRegistry(), pagesAttempted = 1,
            pageNotes = listOf("reading_enabled", "verified_candidate", "table_row", "subject_only_retry"))
        assertTrue(report.contains("exact metric"))
        assertTrue(report.contains("row and column label"))
        assertTrue(report.contains("Body excerpt: Aster 4.2 | Price 17"))
    }

    @Test fun finalEvidenceWinsOverEarlierEmptyOrBlockedReadsInEitherOrder() {
        for (reverse in listOf(true, false)) {
            val notices = SearchTurnDiagnostics()
            val blocked = { notices.record(null, listOf("proxy"), citation = false, userLink = false, explicitRead = true) }
            val success = { notices.record(null, listOf("source_article"), citation = false, userLink = false, explicitRead = true) }
            notices.record("site_no_match", listOf("disabled", "no_results"), false, false, true)
            assertEquals(R.string.aggregate_site_no_match, notices.message(emptyList(), true))
            assertNull(notices.message(listOf(row), true))
            if (reverse) { success(); blocked() } else { blocked(); success() }
            assertEquals(R.string.aggregate_proxy, notices.message(listOf(row), true))
            assertNull(notices.message(listOf(row.copy(bodyExcerpt = "Aster report")), true))
        }
    }

    @Test fun multipleMissesAndCitationOnlyReadsDoNotInventSpecificFilterFailures() {
        val notices = SearchTurnDiagnostics()
        notices.record("unknown_citation", listOf("unknown_citation"), true, false, false)
        assertNull(notices.message(emptyList(), true))
        notices.record("no_hits", emptyList(), false, false, false)
        notices.record("site_no_match", listOf("no_results", "site_no_match"), false, false, false)
        assertEquals(R.string.chat_search_filtered, notices.message(emptyList(), true))
        assertNull(notices.message(listOf(row), true))
    }

    @Test fun userLinkFailuresAreNotIndexSearchesAndHaveSpecificNotices() {
        for ((issue, message) in mapOf(
            "link_unavailable" to R.string.aggregate_link_unavailable,
            "disabled" to R.string.aggregate_disabled,
            "proxy" to R.string.aggregate_proxy,
            "timeout" to R.string.aggregate_page_request,
            "too_short" to R.string.aggregate_link_unverified,
        )) {
            val notes = if (issue == "disabled" || issue == "link_unavailable") listOf(issue)
                else listOf("user_link", "reading_enabled", issue)
            val reason = SearchPrompt.emptyReason(null, notes, userLink = true)
            assertEquals(issue, reason)
            val notices = SearchTurnDiagnostics()
            notices.record(reason, notes, citation = false, userLink = true, explicitRead = false)
            assertEquals(message, notices.message(emptyList(), true))
            assertNull(notices.message(listOf(row.copy(bodyExcerpt = "Aster report")), true))
        }
        val direct = empty(listOf("user_link", "reading_enabled", "too_short"), 1)
        assertTrue(direct.contains("No index search was performed."))
        assertFalse(direct.contains("retry with a different query"))
        assertTrue(empty(listOf("user_link", "timeout"), 1).contains("status: timeout"))
        assertTrue(empty(listOf("user_link", "http_error"), 1).contains("status: error"))
        assertTrue(empty(listOf("user_link", "disabled")).contains("status: empty"))
    }
}
