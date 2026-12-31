package com.lightchat.app.network.search

import com.lightchat.app.model.SearchMode
import java.time.Year

/**
 * Decides whether the current user request should trigger a web search and
 * produces a bounded query. AUTO only searches for requests that ask for
 * current / explicitly searched information; ordinary chat stays local.
 */
object SearchQueryPlanner {
    private val englishAction = Regex(
        """\b(search|google|look\s+up|check\s+online|browse|find\s+online)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val englishFreshTopic = Regex(
        """\b(latest|breaking|current|today's|tonight's|recent|live|today|tonight)\b.{0,24}\b(news|weather|forecast|price|prices|stock|stocks|score|scores|schedule|release|version|exchange\s+rate|updates?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val englishTopicNow = Regex(
        """\b(news|weather|forecast|price|stocks?|scores?|schedule|exchange\s+rate)\b.{0,24}\b(today|tonight|tomorrow|now|currently|live|latest|current)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val englishDirectTopic = Regex(
        """\b(stock\s+prices?|release\s+notes|recently\s+announced|service\s+(?:live|status)|live\s+yet|is\s+\S+\s+(?:live|down|online))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val chineseAction = listOf("搜索", "搜一下", "查一下", "查查", "联网", "百度", "谷歌", "帮我查", "帮我搜")
    private val chineseFreshTopic = listOf(
        "新闻", "天气", "预报", "价格", "股价", "比分", "赛程", "汇率", "实时汇率", "实时行情",
        "现价", "热搜", "最新消息", "最新版本", "最新进展", "最新动态", "最新",
    )
    private val chineseTimeSensitive = Regex(
        """(最新|今天|今日|现在|目前|最近|近期).{0,8}(发布|更新|版本|价格|政策|消息|情况|进展|动态|上映|开售|上市|通车|开幕)""",
    )
    private val chineseRelease = Regex(
        """新版本.{0,16}(什么时候|何时|发布|上线|更新)|什么时候(发布|上市|开售|更新)""",
    )
    private val translationOrWritingOnly = Regex(
        """^\s*(请|帮我|帮忙|麻烦)?\s*(把|将)?.{0,30}(翻译|译成|译为|润色|改写|校对|拼写检查)|^\s*(翻译|translate)\b|英文怎么说|用英语怎么说|怎么读|发音""",
        RegexOption.IGNORE_CASE,
    )
    private val yearMention = Regex("""\b20\d{2}\b""")

    fun plan(mode: SearchMode, userText: String?, currentYear: Int = Year.now().value): String? {
        if (mode == SearchMode.OFF) return null
        val compact = userText
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            .orEmpty()
        if (compact.isEmpty()) return null
        if (mode == SearchMode.AUTO) {
            if (compact.length < 3) return null
            if (!shouldSearchAuto(compact, currentYear)) return null
        }
        return compact.take(QUERY_MAX_CHARS)
    }

    private fun shouldSearchAuto(text: String, currentYear: Int): Boolean {
        val explicitAction = englishAction.containsMatchIn(text) || chineseAction.any { text.contains(it) }
        if (explicitAction) return true
        if (translationOrWritingOnly.containsMatchIn(text)) return false
        if (englishFreshTopic.containsMatchIn(text) || englishTopicNow.containsMatchIn(text)) return true
        if (englishDirectTopic.containsMatchIn(text)) return true
        if (chineseFreshTopic.any { text.contains(it) } ||
            chineseTimeSensitive.containsMatchIn(text) ||
            chineseRelease.containsMatchIn(text)
        ) return true
        if (yearMention.containsMatchIn(text)) {
            val mentioned = yearMention.find(text)?.value?.toIntOrNull()
            if (mentioned != null && mentioned >= currentYear - 1) return true
        }
        return false
    }

    const val QUERY_MAX_CHARS = 400
}
