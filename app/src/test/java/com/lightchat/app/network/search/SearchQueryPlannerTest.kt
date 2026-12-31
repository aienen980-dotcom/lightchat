package com.lightchat.app.network.search

import com.lightchat.app.model.SearchMode
import java.time.Year
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SearchQueryPlannerTest {

    private fun plan(mode: SearchMode, text: String?, currentYear: Int = 2026): String? =
        SearchQueryPlanner.plan(mode, text, currentYear)

    @Test
    fun offNeverSearchesEvenForClearlyFreshOrExplicitRequests() {
        assertNull(plan(SearchMode.OFF, "search the latest news today", 2026))
        assertNull(plan(SearchMode.OFF, "帮我搜索一下最新的安卓版本", 2026))
        assertNull(plan(SearchMode.OFF, "2026 最新 新闻 天气", 2026))
        assertNull(plan(SearchMode.OFF, null, 2026))
        assertNull(plan(SearchMode.OFF, "   ", 2026))
    }

    @Test
    fun onReturnsQueryForAnyNonBlankText() {
        assertNull(plan(SearchMode.ON, null))
        assertNull(plan(SearchMode.ON, ""))
        assertNull(plan(SearchMode.ON, "   "))
        // ON forces search, so very short non-blank text still produces a query.
        assertEquals("a", plan(SearchMode.ON, "a"))
        assertEquals("ab", plan(SearchMode.ON, "ab"))
        assertEquals("a", plan(SearchMode.ON, "   a   "))
        assertEquals("你好", plan(SearchMode.ON, "你好"))
        assertEquals("abc", plan(SearchMode.ON, "abc"))
    }

    @Test
    fun onReturnsEveryLongEnoughRequestIncludingOrdinaryChat() {
        assertEquals("abc", plan(SearchMode.ON, "abc"))
        assertEquals(
            "帮我写一首关于秋天的诗",
            plan(SearchMode.ON, "帮我写一首关于秋天的诗"),
        )
        assertEquals(
            "tell me a joke",
            plan(SearchMode.ON, "  tell   me \n a   joke  "),
        )
    }

    @Test
    fun onTruncatesToQueryMaximum() {
        val long = "a".repeat(SearchQueryPlanner.QUERY_MAX_CHARS + 50)
        val query = plan(SearchMode.ON, long)
        assertNotNull(query)
        assertEquals(SearchQueryPlanner.QUERY_MAX_CHARS, query!!.length)
        assertEquals(long.take(SearchQueryPlanner.QUERY_MAX_CHARS), query)
        assertEquals(400, SearchQueryPlanner.QUERY_MAX_CHARS)
    }

    @Test
    fun autoTriggersOnEnglishActionAndFreshnessWords() {
        val triggering = listOf(
            "please search for kotlin coroutines",
            "look up the okhttp docs",
            "google this error message",
            "can you check online for the schedule",
            "browse for a new laptop",
            "find online the best price",
            "what is the latest android version",
            "weather in Shanghai tomorrow",
            "bitcoin price now",
            "today's top news",
            "current exchange rate usd cny",
            "stock price of example corp",
            "release notes for the new version",
            "is the service live yet",
            "recently announced features",
        )
        assertTriggered(triggering)
    }

    @Test
    fun autoTriggersOnChineseActionAndFreshnessWords() {
        val triggering = listOf(
            "帮我搜一下 kotlin 协程",
            "搜索安卓开发文档",
            "帮我查一下这个报错",
            "查查今天的汇率",
            "联网查资料",
            "百度一下这个名词",
            "谷歌翻译是什么",
            "帮我查最新的版本",
            "今天北京天气怎么样",
            "最近有什么新闻",
            "现在股价多少",
            "目前比分是多少",
            "赛程安排出来了吗",
            "新版本什么时候发布",
            "实时汇率查询",
            "热搜榜第一是什么",
        )
        assertTriggered(triggering)
    }

    @Test
    fun autoDoesNotTriggerOnOrdinaryChat() {
        val chatting = listOf(
            "tell me a joke",
            "how are you doing",
            "what is a monad",
            "explain this function to me",
            "write a poem about autumn",
            "帮我写一首关于秋天的诗",
            "讲个笑话吧",
            "如何学习 kotlin 协程",
            "总结一下这篇文章的要点",
            "translate this paragraph into English",
            // Contains "search" only as part of another word.
            "research methods in sociology",
            // Requests to translate or edit are not searches, even when they
            // contain otherwise fresh words such as 今天 or 更新.
            "帮我翻译：今天天气很好",
            "我现在好累，帮我写首诗吧",
            "帮我润色一下这段新闻稿",
            "把这段话翻译成英文",
            "我今天好累",
            "代码需要更新",
        )
        for (text in chatting) {
            assertNull("Did not expect AUTO trigger for '$text'", plan(SearchMode.AUTO, text))
        }
    }

    @Test
    fun autoDoesNotTriggerForTranslationOrWritingEvenWithFreshWords() {
        val notSearching = listOf(
            "帮我翻译：今天天气很好",
            "帮我润色这段新闻稿",
            "帮我改写这份报告",
            "翻译一下最新的新闻",
            "translate the latest news",
            "我今天好累",
            "代码需要更新",
        )
        for (text in notSearching) {
            assertNull("Did not expect AUTO trigger for '$text'", plan(SearchMode.AUTO, text))
        }
    }

    @Test
    fun autoDoesNotTriggerWhenOnlyTextIsTooShort() {
        assertNull(plan(SearchMode.AUTO, "hi"))
        assertNull(plan(SearchMode.AUTO, "搜"))
        assertNull(plan(SearchMode.AUTO, "a b"))
        assertNull(plan(SearchMode.AUTO, null))
    }

    @Test
    fun autoYearMentionDependsOnCurrentYear() {
        // With 2026 as "now", 2026 and 2025 are fresh enough, older years are not.
        assertNotNull(plan(SearchMode.AUTO, "2026 roadmap planning", 2026))
        assertNotNull(plan(SearchMode.AUTO, "2025 roadmap planning", 2026))
        assertNull(plan(SearchMode.AUTO, "2024 roadmap planning", 2026))
        assertNull(plan(SearchMode.AUTO, "2020 roadmap planning", 2026))

        // The same absolute text flips when the current year changes.
        assertNotNull(plan(SearchMode.AUTO, "2024 roadmap planning", 2024))
        assertNotNull(plan(SearchMode.AUTO, "2023 roadmap planning", 2024))
        assertNull(plan(SearchMode.AUTO, "2022 roadmap planning", 2024))
    }

    @Test
    fun autoOldYearDoesNotOverrideFreshnessOrActionTriggers() {
        // An old year plus a freshness word still searches because the word itself triggers.
        assertEquals("latest 2020 news", plan(SearchMode.AUTO, "latest 2020 news", 2026))
        // Digits inside a larger token are not treated as a year.
        assertNull(plan(SearchMode.AUTO, "model 20245 benchmark", 2026))
        assertNull(plan(SearchMode.AUTO, "x2026 roadmap", 2026))
    }

    @Test
    fun defaultYearUsesTheCurrentCalendarYear() {
        val currentYear = Year.now().value
        assertNotNull(plan(SearchMode.AUTO, "$currentYear roadmap planning", currentYear))
        assertNotNull(plan(SearchMode.AUTO, "${currentYear - 1} roadmap planning", currentYear))
        assertNull(plan(SearchMode.AUTO, "${currentYear - 2} roadmap planning", currentYear))
        // Sanity check that the default argument is wired to the real clock.
        assertNotNull(SearchQueryPlanner.plan(SearchMode.AUTO, "$currentYear roadmap planning"))
    }

    @Test
    fun autoQueryIsTrimmedWhitespaceCollapsedAndBounded() {
        assertEquals(
            "search kotlin coroutines",
            plan(SearchMode.AUTO, "  search \n\t kotlin   coroutines  "),
        )
        val long = "search " + "x".repeat(500)
        val query = plan(SearchMode.AUTO, long)
        assertNotNull(query)
        assertEquals(400, query!!.length)
        assertEquals(long.take(400), query)
    }

    @Test
    fun englishTriggersAreCaseInsensitive() {
        assertEquals("SEARCH for cats", plan(SearchMode.AUTO, "SEARCH for cats"))
        assertEquals("Latest NEWS", plan(SearchMode.AUTO, "Latest NEWS"))
    }

    /** Reports every prompt AUTO did not search for (instead of stopping at the first). */
    private fun assertTriggered(prompts: List<String>) {
        val notTriggered = prompts
            .map { it to plan(SearchMode.AUTO, it) }
            .filter { (text, query) -> query != text }
            .map { (text, query) -> "  '$text' -> ${if (query == null) "null (no search)" else "'$query'"}" }
        assertEquals("AUTO did not search for:\n${notTriggered.joinToString("\n")}", emptyList<String>(), notTriggered)
    }
}
