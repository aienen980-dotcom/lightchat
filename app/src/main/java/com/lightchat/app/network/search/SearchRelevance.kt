package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import java.text.Normalizer
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Rank the complete bounded response before truncation. Require concrete
 * version evidence and always apply site restrictions locally. */
internal object SearchRelevance {
    private val tags = Regex("""<[^>]{0,300}>""")
    private val entities = Regex("""(?i)&#(x?)([0-9a-f]{1,7});""")
    private val whitespace = Regex("""[\s\p{Z}\p{Cc}]+""")
    private val site = Regex("""(?i)(?:^|\s)site:([\w.-]+)""")
    private val nonSubjects = setOf(
        "please", "find", "search", "about", "when", "which", "version", "current", "today", "release",
        "更新", "版本", "今日", "今天", "帮我", "一下", "请查", "查一", "帮忙", "下查", "联网", "网查", "查找",
    )
    private val token = Regex("""[a-z]+[a-z0-9]*|[0-9]+(?:\.[0-9]+)*|[\u3400-\u9fff]+""")
    private val version = Regex("""(?<![0-9.])\d+(?:\.\d+)+(?!\d)""")
    private val generic = setOf("www", "https", "http", "com", "and", "the", "for", "of", "in", "on",
        "a", "is", "what", "how", "to", "rss", "site", "latest", "最新", "查询", "搜索", "一下", "官网")
    private val nav = Regex("""(?i)^(?:home|homepage|official (?:site|website)|sign in|log in|menu|read more|首页|官网|登录|注册|导航|查看更多|进入官网|更多|网站首页)(?:[\s·|,，/._-]+|$)""")
    private val markup = mapOf("&nbsp;" to " ", "&lt;" to "<", "&gt;" to ">", "&amp;" to "&",
        "&quot;" to "\"", "&apos;" to "'", "&hellip;" to "…", "&ndash;" to "–", "&mdash;" to "—")

    fun text(raw: String): String {
        var value = entities.replace(raw) {
            val code = it.groupValues[2].toIntOrNull(if (it.groupValues[1].isEmpty()) 10 else 16) ?: 0
            if (code in 1..0x10ffff && code !in 0xd800..0xdfff) String(Character.toChars(code)) else " "
        }
        for ((key, replacement) in markup) value = value.replace(key, replacement)
        return value.replace(tags, " ").replace(whitespace, " ").trim()
    }

    private fun norm(value: String) =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(whitespace, " ").trim()

    fun usable(title: String, snippet: String): Boolean =
        snippet.length >= 4 && !snippet.equals(title, true) && snippet.replace(nav, "").trim().length >= 4

    fun siteFilter(query: String): Boolean = site.containsMatchIn(query)

    // Bind a product family, generation and optional edition within a single
    // field. A number borrowed from an unrelated OS version is not a match.
    private val model = Regex(
        """(?<![a-z0-9])([a-z]{2,32}|[\u3400-\u9fff]{2})[ -]?([1-9][0-9]{0,3})(?![0-9]|\.[0-9])(?:[ -]?(pro[ -]?max|pro|plus|mini|ultra|lite|air|max|xl|se))?(?![a-z])""",
    )
    private val attachedVariant = Regex("""(?<![a-z0-9])([a-z]{2,32}|[\u3400-\u9fff]{2})[ -]?[1-9][0-9]{0,3}[a-z]{1,3}(?![a-z0-9])""")
    private val specification = Regex("""屏幕|尺寸|规格|参数|分辨率|重量|电池|续航|\b(?:screen|display|dimensions?|specs?|specifications?|resolution|weight|battery)\b""")
    private val price = Regex("""价格|售价|多少钱|票价|\b(?:prices?|cost|fare)\b""")
    private val document = Regex("""技术规格|技术参数|规格参数|参数表|\b(?:tech(?:nical)? )?spec(?:s|ifications)\b""")

    private data class Model(val family: String, val generation: String, val edition: String) {
        fun accepts(title: String, snippet: String): Boolean {
            val named = models(title).filter { it.family == family }.toList()
            // Echoing the requested name in a comparison does not make a
            // differently suffixed product in the title a matching model.
            if (named.isEmpty() && attachedVariant.findAll(title).any { it.groupValues[1] == family }) return false
            val candidates = if (named.isNotEmpty()) named.asSequence() else models(snippet)
            return candidates.any {
                it.family == family && it.generation == generation && (edition.isEmpty() || edition == it.edition)
            }
        }
    }

    private fun models(value: String) = model.findAll(value).map {
        val (family, generation, edition) = it.destructured
        Model(family, generation, edition.replace(" ", "").replace("-", ""))
    }

    // These are ranking signals, never inferred facts or publication dates.
    // Ask for a specific kind of evidence before rewarding its shape. A year
    // alone is not an answer to a timing question, nor is a price a score.
    private val signals = listOf(
        specification to Regex("""\d[ -]?(?:英寸|厘米|毫米|千克|克|毫安时|像素|吋|["′″]|(?:inch(?:es)?|cm|mm|kg|g|mah|hz|pixels?)\b)|\d{3,5} ?[x×] ?\d{3,5}"""),
        Regex("""开放时间|营业时间|开门|关门|几点|首班|末班|时刻|\b(?:hours|timetable|first train|last train)\b""") to
            Regex("""(?<!\d)(?:[01]?\d|2[0-3])(?::[0-5]\d|[点时]| ?[ap]\.?m\b)"""),
        Regex("""日期|何时|哪天|哪一天|发射时间|发布时间|\b(?:when|date)\b""") to
            Regex("""\d{4}[-年/]\d{1,2}[-月/]\d{1,2}|(?:\d{1,2} [a-z]{3,9}|[a-z]{3,9} \d{1,2},?) \d{4}"""),
        Regex("""利率|涨幅|百分比|\b(?:rate|percent(?:age)?)\b""") to Regex("""\d ?(?:%|percent|基点|basis points)"""),
        price to Regex("""[€£¥$] ?\d|\d ?(?:元|美元|欧元|usd|eur|cny|dollars?)"""),
        Regex("""比分|\bscores?\b""") to Regex("""(?<![\d:-])\d{1,2} ?[-:–] ?\d{1,2}(?![\d:-])"""),
        Regex("""得主|冠军|金牌|获奖|\b(?:winner|gold medal|who won)\b""") to
            Regex("""(?:荣获|摘得|夺得|获得|赢得|贏得).{0,24}(?:冠军|金牌|奖)|\b(?:won|awarded to|winner of)\b"""),
    )
    private val changes = Regex("""新特性|新功能|更新说明|发布说明|版本变化|\b(?:release|changes|changelog|new features|what.s new)\b""")
    private val releasePage = Regex("""更新日志|发布说明|更新说明|\b(?:changelog|what.s new|release notes?|release v?\d)""")
    private val prerelease = Regex("""\b(?:alpha|beta|rc)\s*\d*\b|预览版|测试版""")
    private val secondary = Regex("""论坛|讨论区|发布清单|\b(?:forum|checklist|discussion|pre-release|upcoming)\b""")
    private val boilerplate = Regex("""\b(?:sign in to|you signed in|saved searches|enable javascript|accept all cookies)\b|登录后查看|请先登录""")

    /** Apply once per query in each index and again when combining indexes.
     * Keep the provider order for equally useful evidence. */
    fun boost(query: String): (SearchResult) -> Double {
        val terms = norm(query.take(400)).replace(site, " ").trim()
        if (terms.isEmpty()) return { 1.0 }
        val evidence = signals.filter { it.first.containsMatchIn(terms) }.map { it.second }
        val specs = specification.containsMatchIn(terms)
        val device = if (specs) models(terms).singleOrNull() else null
        val release = changes.containsMatchIn(terms) || version.containsMatchIn(terms)
        val topic = terms.length in 2..48 && (' ' !in terms || evidence.isEmpty())
        // A matching percentage or clock time alone must not promote an
        // incidental mention over a page covering the requested subject.
        // In a segmented Chinese query the first noun often identifies an
        // institution or location. A clock or percentage for a different
        // entity should not win just because its units match. Use a soft
        // signal only, so aliases and translated titles remain discoverable.
        val anchor = terms.substringBefore(' ').takeIf { word ->
            ' ' in terms && word.length in 3..20 && word.all { it in '\u3400'..'\u9fff' }
        }?.take(2)?.takeUnless { it in generic || it in nonSubjects }
        val keywords = token.findAll(terms).map { it.value }
            .filter { word -> word.length >= 2 && word.all { it in 'a'..'z' } &&
                word !in generic && word !in nonSubjects }
            .distinct().take(28).toList()
        return { row ->
            val title = norm(row.title)
            val summary = norm(row.snippet)
            val specificationSheet = specs && document.containsMatchIn(title)
            val sameSubject = anchor == null || anchor in title || anchor in summary
            var weight = when {
                anchor != null && anchor in title -> 1.25
                !sameSubject -> 0.80
                else -> 1.0
            }
            if (topic && title == terms) weight += 0.25
            if (topic && (summary.startsWith("$terms is ") || summary.startsWith("$terms are ") ||
                    summary.startsWith(terms + "是")) && summary.indexOfAny(charArrayOf('.', '。', '!')) > terms.length
            ) weight += 0.30
            when {
                (release || specs) && secondary.containsMatchIn(title) -> weight -= 0.25
                specificationSheet -> weight += 0.65
                release && releasePage.containsMatchIn(title) -> weight += 0.65
            }
            if (sameSubject && evidence.any { it.containsMatchIn(summary) || it.containsMatchIn(title) } &&
                (specificationSheet || device?.accepts(title, summary) == true || keywords.size < 3 || keywords.count { it in title || it in summary } * 2 > keywords.size)
            ) weight += 0.75
            if (release && prerelease.containsMatchIn(title) && !prerelease.containsMatchIn(terms)) weight -= 0.50
            if (boilerplate.containsMatchIn(summary)) weight -= 0.50
            weight.coerceIn(0.65, 2.2)
        }
    }

    fun rank(
        query: String,
        candidates: List<SearchResult>,
        limit: Int,
        strict: Boolean,
        preserveOrder: Boolean = false,
    ): List<SearchResult> {
        val q = norm(query.take(400))
        val requiredHost = site.find(q)?.groupValues?.get(1)?.trim('.')
        val terms = q.replace(site, " ")
        val requestedModel = models(terms).singleOrNull()?.takeIf {
            it.family !in generic && it.family !in nonSubjects &&
                (it.edition.isNotEmpty() || it.generation.toInt() !in 1900..2099 &&
                    (model.matches(terms.trim()) || specification.containsMatchIn(terms) || price.containsMatchIn(terms)))
        }
        val spaced = if (requestedModel == null) terms else model.replace(terms) {
            it.groupValues.drop(1).joinToString(" ")
        }
        val words = token.findAll(spaced).map { it.value }.filterNot { it in generic }
            .flatMap { word ->
                if (word.length > 2 && word[0] in '\u3400'..'\u9fff') word.windowed(2).asSequence()
                else sequenceOf(word)
            }.filterNot { it in generic }.distinct().take(28).toList()
        val versions = version.findAll(terms).map {
            Regex("(?<![0-9.])" + Regex.escape(it.value) + "(?![0-9]|\\.[0-9])")
        }.toList()
        val binding = if (versions.isNotEmpty()) QueryVariants.versionBinding(query) else null
        val compactAlias = Regex("""([a-z]{2,5})([\u3400-\u9fff]{2,4})""").matchEntire(terms.trim())?.let {
            Regex("""(?<![a-z0-9])""" + it.groupValues[1] + """[\s-]*""" + it.groupValues[2])
        }
        val numbers = words.filter { it.all(Char::isDigit) && it.length >= 2 }
            .map { Regex("(?<![0-9])$it(?![0-9])") }
        val subject = words.firstOrNull { w -> w.length >= 2 && w.any(Char::isLetter) && w !in nonSubjects }
        val literals = Regex(""""([^"]{2,100})"""").findAll(q).map { it.groupValues[1] }.toList()
        // OpenAIRE, OpenAIS, etc. are different names from OpenAI. A digit
        // after an alphabetic product name can be a release (e.g. Python3).
        val name = words.singleOrNull()?.takeIf { it.length >= 2 && it.all { ch -> ch in 'a'..'z' || ch.isDigit() } &&
            it.any(Char::isLetter) }
        val wholeName = name?.let { Regex("(?<![a-z0-9])" + Regex.escape(it) + "(?![a-z])") }
        val han = words.any { word -> word.any { it in '\u3400'..'\u9fff' } }
        val weight = boost(query)
        val ranked = candidates.mapNotNull { candidate ->
            val (title, url, snippet) = candidate
            val host = url.toHttpUrlOrNull()?.host ?: return@mapNotNull null
            if (requiredHost != null && host != requiredHost && !host.endsWith("." + requiredHost)) return@mapNotNull null
            val heading = norm(title)
            val summary = norm(snippet)
            if (requestedModel != null && !requestedModel.accepts(heading, summary)) return@mapNotNull null
            val body = "$heading $summary"
            if (binding != null && !binding.containsMatchIn(heading) && !binding.containsMatchIn(summary)) return@mapNotNull null
            if (compactAlias != null && !compactAlias.containsMatchIn(body)) return@mapNotNull null
            if (wholeName != null && !wholeName.containsMatchIn(body)) return@mapNotNull null
            val matches = words.count { it in body }
            // A dictionary entry, an unrelated annual calendar or a generic
            // product landing page cannot substantiate a specific version.
            if (versions.any { !it.containsMatchIn(body) }) {
                return@mapNotNull null
            }
            if (words.isNotEmpty() && (matches == 0 ||
                (words.size >= 2 && matches < 2) ||
                (words.any { w -> w.any(Char::isLetter) } && words.none { w -> w.any(Char::isLetter) && w in body })
            )) return@mapNotNull null
            // RSS evidence may be short, but must still match the specified subject and date.
            if (literals.any { it !in body }) return@mapNotNull null
            if (numbers.any { !it.containsMatchIn(body) }) return@mapNotNull null
            if (binding == null && subject != null && subject !in body && (versions.isNotEmpty() || numbers.isNotEmpty())) return@mapNotNull null
            if (strict) {
                if (snippet.length < 12 || summary in heading) return@mapNotNull null
                if (words.size > 4 && matches * 3 < words.size) return@mapNotNull null
                // Keep a stray pair of common words in a long document from
                // qualifying as a multi-word name or measurement.
                if (!han && versions.isEmpty() && words.size in 5..8 && matches < 3) return@mapNotNull null
            }
            val sameScript = han && snippet.count { it in '\u3400'..'\u9fff' } >= 5
            val typeBonus = when (SearchEvidence.kind(host)) {
                SearchEvidence.Kind.PUBLISHER -> 4
                SearchEvidence.Kind.AGGREGATOR -> -2
                else -> 0
            }
            val score = matches * 12 + words.count { it in heading } * 5 + minOf(4, snippet.length / 45) +
                (if (sameScript) 6 else 0) + typeBonus
            (if (preserveOrder) score.toDouble() else score + (weight(candidate) - 1.0) * 38) to candidate
        }
        val ordered = if (preserveOrder) ranked else ranked.sortedByDescending { it.first }
        return SearchSources.dedupe(ordered.map { it.second }).distinctBy { norm(it.snippet) }.take(limit)
    }

    /** One literal refinement at the same configured destination, no extra user context. */
    fun refine(query: String): String? {
        if ('"' in query || site.containsMatchIn(query)) return null
        val literal = version.find(query)?.value ?: query.trim().split(whitespace).firstOrNull { it.length >= 2 }
            ?: return null
        return query.replaceFirst(literal, "\""+literal+"\"").takeIf { it != query && it.length <= 200 }
    }
}
