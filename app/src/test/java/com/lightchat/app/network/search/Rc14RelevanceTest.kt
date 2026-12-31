package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc14RelevanceTest {
    private fun page(id: String, title: String, excerpt: String) =
        SearchResult(title, "https://docs.example.org/$id", excerpt)

    private fun rank(query: String, vararg rows: SearchResult, strict: Boolean = true) =
        SearchRelevance.rank(query, rows.asList(), 30, strict)

    @Test fun detachedNumbersAndOtherGenerationsCannotMatchProductEvidence() {
        val wrong = page("forum", "Nova 12 Pro screen issue", "I updated my Nova 12 Pro to OS 16.4.1 today.")
        val next = page("other", "Nova 17 Pro", "This new device replaces the Nova 16 Pro model.")
        val variant = page("max", "Nova 16 Pro Max", "The screen on this device is 7 inches.")
        val match = page("right", "Nova 16 Pro - Specifications", "The panel is a 6-inch display.")
        for (q in listOf("Nova 16 Pro screen size", "Nova16 Pro 屏幕尺寸", "Nova 16 Pro site:example.org")) {
            for (strict in listOf(true, false)) {
                assertEquals(listOf(match), rank(q, wrong, next, variant, match, strict = strict))
            }
        }
    }

    @Test fun ChineseProductCanBeCompactedOrContainedInSummary() {
        val match = page("yes", "本年度新品规格对照", "星云 12 Ultra 的机身重量是 235 克。")
        val wrong = page("no", "星云 10 Ultra 电池", "该系列在 12 月发布了电池重量数据。")
        assertEquals(listOf(match), rank("星云12Ultra 重量", wrong, match))
    }

    @Test fun titlesAndSummariesCannotBeJoinedToInventAnEdition() {
        val split = page("split", "Vega 18", "Pro edition with separately sold screen protector.")
        val different = page("wrong", "Vega 18 Pro", "The battery replacement costs 21 dollars.")
        assertTrue(rank("Vega 18 Pro battery", split).isEmpty())
        for (q in listOf("Vega 21 battery", "Vega 21", "Vega 21 价格", "Vega 21 price")) {
            assertTrue(q, rank(q, different).isEmpty())
        }
    }

    @Test fun quotedPhrasesAndSiteFiltersRemainHardConstraints() {
        val match = page("spec", "Quartz 18 Pro specifications", "The panel measures 10 inches across.")
        assertTrue(rank("Quartz 18 Pro screen site:other.example.org", match).isEmpty())
        assertTrue(rank("\"Quartz 18 Pro screen\"", match).isEmpty())
        assertTrue(rank("Quartz 18 Pro screen", match).isNotEmpty())
    }

    @Test fun releaseDocumentsCanOutrankChecklistsAndForums() {
        val checklist = page("todo", "Terra Release Checklist for Terra 4.2.1", "Check these release notes for items to do.")
        val thread = page("thread", "Terra 4.2.1 release notes - Forum", "Discussion of the upcoming release date.")
        val release = page("release", "Terra Release 4.2.1", "A new storage layout is available in this version.")
        for (q in listOf("Terra 4.2.1 新特性", "Terra 4.2.1 release notes")) {
            assertEquals(release, rank(q, checklist, thread, release).first())
        }
    }

    @Test fun measuredSpecsBeatKeywordHeavyLandingPage() {
        val banner = page("ad", "Quartz 18 Pro screen size", "Look at our range of Quartz 18 Pro screen sizes.")
        val spec = page("spec", "Quartz 18 Pro - Tech Specs", "Diagonal measurement of the new panel is 6.2 inches.")
        assertEquals(spec, rank("Quartz 18 Pro screen size", banner, spec).first())
        assertEquals(spec, rank("Quartz 18 Pro 屏幕尺寸", banner, spec).first())
    }

    @Test fun boostIsEvidenceSpecificAndDoesNotTurnDatesIntoScores() {
        fun compare(query: String, strong: String, weak: String) {
            val boost = SearchRelevance.boost(query)
            assertTrue(query, boost(page("one", query, strong)) > boost(page("two", query, weak)))
        }
        compare("展览 开放时间", "每天上午 08:30 开门", "2025 年的开门时间")
        compare("Festival date", "Held on 4 May 2025.", "This year's festival will be held in May.")
        compare("门票价格", "门票售价 80 元", "活动从上午 10:00 开始")
        compare("cup final score", "The match ended 2–1.", "The cup ended 2025-04-01.")
        compare("deposit rate", "Set at 2.25 percent.", "Current since 2024.")
        compare("奖项得主", "本届比赛由他获得最佳创作奖。", "颁奖现场流程说明。")
    }

    @Test fun incidentalNumbersCannotPromoteAnUnrelatedArticleAboveAnExactMatch() {
        val q = "Delta deposit facility rate"
        val boost = SearchRelevance.boost(q)
        val mention = page("euro", "Economic history", "Delta once reported a growth rate of 5%.")
        val target = page("deposit", "Delta deposit facility rate", "The current interest rate is shown in a graph.")
        assertTrue(boost(mention) <= boost(target))
        assertTrue(boost(target.copy(snippet = "The current rate is 3%.")) > boost(target))
        val entity = SearchRelevance.boost("Ocean Finch")
        assertTrue(entity(page("bird", "Ocean Finch", "Bird species")) >
            entity(page("movie", "Ocean Finch (film)", "Motion picture")))
    }

    @Test fun ordinaryYearOrVersionIsNotAProductModel() {
        val history = page("history", "Flight archive", "Flight specifications published in 2024.")
        assertEquals(history, rank("Flight 2024 specifications", history).single())
        val release = page("release", "Nova version 12.2", "Battery management changes were introduced.")
        assertEquals(release, rank("Nova 12.2 battery", release).single())
    }
}
