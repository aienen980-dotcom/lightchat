package com.lightchat.app.network.search

import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.SearchMode
import java.util.Locale

/** Use the actual latest user text, never a tool result or injected background. */
internal object TurnSearchPolicy {
    private val greeting = Regex(
        """(?i)^(?>嗯+|额+|呃+|啊+|哦+|哈喽|哈啰|哈+|嘿+|诶+|哎+|那+|好的?|okay|ok|well|hey|hi|hello|yo|嗨+|你好|您好|大家好|早上?好|下午好|晚上好|早安|晚安|在吗|谢谢你?|多谢|再见|拜拜|thanks?|thankyou|howareyou|goodmorning|goodnight|bye|你是谁|你在吗|在不在|呀|呢|嘛|吗|么|哇|啦|嗷){1,10}$""",
    )
    private val noWeb = Regex("""(?i)(?:不用|不要|别|禁止|无需|不必)(?:上网|联网|搜索|查网)|\b(?:do not|don't|without) (?:search|browse|web)""")
    private val privateRecall = Regex("""(?i)(?:查|搜|回顾|检索).{0,6}(?:我的|之前的|本地|长期|聊天|历史)?记忆|你还?记得|记住|\b(?:remember|recall|my memor(?:y|ies))\b""")
    private val writing = Regex("""(?i)^(?:请|帮我|帮忙|麻烦)?(?:翻译|润色|改写|写一[篇首段封]|校对|translate\b|rewrite\b|proofread\b)""")
    private val smallTalk = Regex("""(?i)(?:闲聊|聊聊天|聊一聊|随便聊|陪我聊|讲个笑话|讲个故事|有点无聊|没事干|好无聊|你好不好|你在干嘛|你叫什么|你能做什么|how'?s it going|what can you do|tell me a joke|let'?s chat|who are you)""")
    private val explicitWeb = Regex("""(?i)联网|上网|网页|网上|全网|谷歌|必应|百度|web search|search (?:the )?(?:internet|web)|online""")
    private val fresh = Regex("""(?i)最新|价格|行情|新闻|天气|今天|近况|本周|汇率|新版本|发布|\b(?:latest|today|prices?|weather|news|current)\b""")
    private val privateData = Regex("""(?i)[\w.+-]+@[\w.-]+\.[a-z]{2,}|(?<!\d)1[3-9]\d{9}(?!\d)|\b[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}\b""")
    private val term = Regex("""[\p{L}\p{M}\p{N}]+""")

    fun offer(mode: SearchMode, userText: String?): Boolean {
        if (mode != SearchMode.AUTO) return mode == SearchMode.ON
        val text = userText.orEmpty().trim().take(4096)
        if (text.isEmpty() || noWeb.containsMatchIn(text)) return false
        val compact = text.replace(Regex("""[\p{P}\p{Z}\p{S}\s]+"""), "")
        if (compact.isEmpty() || (compact.length <= 60 && greeting.matches(compact))) return false
        if (explicitWeb.containsMatchIn(text)) return true
        if (writing.containsMatchIn(text)) return false
        if (smallTalk.containsMatchIn(text)) return SearchQueryPlanner.plan(mode, text) != null
        if (privateRecall.containsMatchIn(text) && !fresh.containsMatchIn(text)) return false
        // Ambiguous follow-ups and factual questions can still use the model's choice.
        return true
    }

    private val urlOrPath = Regex("""(?i)://|//[a-z0-9]|(?:[a-z0-9-]+\.)+[a-z]{2,63}(?::\d+)?[/#?]""")

    // Public index terms and explicit page commands have different recipients.
    fun includesUrl(query: String): Boolean = query.length > 2048 || urlOrPath.containsMatchIn(query)

    fun permitsQuery(query: String, userText: String?, memoryInContext: Boolean): Boolean {
        if (query.isBlank() || query.length > 200 || query.any(Char::isISOControl) ||
            MemoryPolicy.containsCredential(query) || privateData.containsMatchIn(query)) return false
        if (!memoryInContext) return true
        // In mixed turns, a provider must not invent a new query term from
        // memory, tool output, prior messages or opaque lookup handles.
        val original = userText.orEmpty().take(16000).lowercase(Locale.ROOT)
        if (original.isBlank() || MemoryPolicy.containsCredential(original)) return false
        val words = term.findAll(query.lowercase(Locale.ROOT)).map { it.value }.toList()
        return words.isNotEmpty() && words.all { it in original } &&
            query.all { it.isLetterOrDigit() || it.isWhitespace() || it in "\"'.+-:#()/" || it in original }
    }

    /** Drop ungrounded modifiers, never append the user's message or prior history.
     * Only retry a reduced query when a substantive subject survives intact. */
    fun publicQuery(query: String, userText: String?, memoryInContext: Boolean): String? {
        if (permitsQuery(query, userText, memoryInContext)) return query
        if (!memoryInContext || !permitsQuery(query, userText, false)) return null
        val text = userText.orEmpty().take(16000)
        val retained = Regex("""[\p{L}\p{M}\p{N}]+(?:[.+-][\p{L}\p{M}\p{N}]+)*""")
            .findAll(query).map { it.value }
            .filter { it.length >= 2 && text.contains(it, ignoreCase = true) }.distinct().take(12).toList()
        if (retained.none { it.any(Char::isLetter) && it !in setOf("最新","今天","价格","天气","查询","搜索") }) return null
        return retained.joinToString(" ").takeIf { permitsQuery(it, text, true) }
    }
}
