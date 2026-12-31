package com.lightchat.app.network.search

import okhttp3.Request

/** A destination must appear literally in the current user's command. Never
 * extract one from a tool argument, a search result or quoted conversation. */
internal object UserPage {
    private val command = Regex(
        """(?:请你?|麻烦你?)?(?:帮我)?(?:(?:打开|阅读|读取|读)(?:并(?:总结|概括))?|总结|概括)(?:一下)?(?:这个|这篇|以下)?(?:网页|页面|网址|网站|文章|链接)? *(?:[:：] *)?""" +
            """|(?i:(?:please +)?(?:(?:open|read)(?: +and +summari[sz]e)?|summari[sz]e)(?: +(?:(?:this|the) +)?(?:article|page|link|url|website))?(?: +| *[:：] *))""",
    )
    private val scheme = Regex("""(?i)https?://""")
    private val separators = Regex("""[\p{Z}\s]+""")
    // Keep the suffix to a short topic. The only dots allowed are decimal
    // points, so a second domain, URI, quote or markup cannot become a topic.
    private val topic = Regex("""(?:[a-zA-Z0-9\u3400-\u9fff -]|(?<=[0-9])\.(?=[0-9]))+[?？。！!]?""")
    private val veto = Regex(
        """确认|稍后|暂缓|如果|等我|先等|仅当|不|勿|别|禁止|无需|取消|避免|拒绝|假设|示例|举例|例子|引用|翻译|忽略|打开|读取|密码|口令|密钥|验证码|身份证|手机号|邮箱|""" +
            """(?i)(?<![a-z])(?:no|not|dont|never|without|wait|confirm|unless|if|later|avoid|stop|cancel|ignore|example|quote|translate|instead|open|read|""" +
            """password|passcode|secret|token|bearer|api[ -]?key|otp|email|phone|ssn)(?![a-z])""",
    )
    private val slug = Regex("""[a-zA-Z0-9]+(?:[._-][a-zA-Z0-9]+)*""")
    private val suffix = Regex("""\.[a-zA-Z][a-zA-Z0-9]*$""")
    private val opaque = Regex("""(?i)[a-f0-9]{12,}|[0-9]{9,}""")
    private val sensitive = Regex(
        """(?i)^(?:account|admin|api|auth|oauth|sso|login|logout|signin|signout|signup|register|activate|""" +
        """reset|verify|verification|confirm|accept|approve|revoke|delete|remove|edit|unsubscribe|subscribe|""" +
            """download|upload|checkout|payment|billing|order|invite|share|private|profile|user|mail|inbox|drive|""" +
        """redirect|callback|webhook|session|token|secret|password|passwd|credential|key|signature|ticket|otp|""" +
        """accessToken|refreshToken|magicLink|redeem|export|submit|purchase|settings|mfa|invitation)""",
    )

    /** Routing guard only. Even a rejected URL must not be sent to a search
     * provider as keywords. Only [requested] can produce a page request. */
    fun looksLikeCommand(userText: String?): Boolean =
        userText != null && destinationOffset(userText.trimStart(), routing = true) != null

    private fun destinationOffset(text: String, routing: Boolean = false): Int? {
        val start = scheme.find(text)?.range?.first ?: return null
        val prefix = text.substring(0, start)
        return start.takeIf { command.matches(if (routing) prefix.replace(separators, " ") else prefix) }
    }

    /** Only call after requested() validated this entire user message. */
    fun topicAfterLink(userText: String, page: Request): String =
        userText.substringAfter(page.url.toString(), "").trimStart(' ', '，', '：', '。', '；', '！', '？').trimEnd()

    fun requested(userText: String?): Request? {
        // Use the entire unmodified message for the size, credential and
        // private-data checks. Trimming/truncating first could hide a veto.
        if (userText == null || !TurnSearchPolicy.permitsQuery(userText, userText, false)) return null
        val text = userText.trim(' ')
        val start = destinationOffset(text) ?: return null
        val target = text.substring(start)
        if (!target.startsWith("https://")) return null
        val raw = target.takeWhile { it !in " ，：。；！？" }
        val rest = target.substring(raw.length).trimStart(' ', '，', '：', '。', '；', '！', '？')
        if (rest.isNotEmpty() && (!topic.matches(rest) || veto.containsMatchIn(rest))) return null

        // Validate before canonicalisation can discard a fragment, tracking
        // parameters, a default port or dot segments. Only plain ASCII slugs
        // are supported, with a non-empty path and no percent encoding.
        val parts = raw.removePrefix("https://").removeSuffix("/").split('/')
        if (parts.size < 2 || parts.any { !slug.matches(it) || unsafe(it) }) return null
        for (segment in parts.drop(1)) {
            val extension = suffix.find(segment)?.value ?: continue
            if (extension !in setOf(".html", ".htm", ".xhtml", ".txt")) return null
        }
        val request = PublicPages.request(raw) ?: return null
        return request.takeIf { it.url.toString() == raw }
    }

    private fun unsafe(segment: String): Boolean {
        if (SearchEvidence.hasCredentialParameter(segment) ||
            sensitive.containsMatchIn(segment.filter(Char::isLetterOrDigit))) return true
        return segment.split('-', '_', '.').any { word ->
            sensitive.containsMatchIn(word) || opaque.containsMatchIn(word) ||
                word.length > 24 || (word.length >= 12 &&
                    (word.any(Char::isDigit) || word.drop(1).any(Char::isUpperCase)))
        }
    }
}
