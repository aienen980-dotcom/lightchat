package com.lightchat.app.network.search

/** At most one additional spelling per index. Only the already-authorised
 * search text is available here. Never translate a name from a result page
 * and send it to another service, or lose a requested number or quotation. */
internal object QueryVariants {
    private val site = Regex("""(?i)(?:^|\s)site:([a-z0-9.-]+)(?=\s|$)""")
    private val lead = Regex("""(?i)^(?:请问|请帮我查一下|帮我搜一下|请搜索|查一下|搜一下|请查询|(?:please\s+)?(?:look up|search for|who is|what is|when was)\s+)\s*""")
    private val tail = Regex("""(?:是多少|是什么|是谁|有哪些|怎么样|多少钱|如何|哪天|怎么查|几点开门|什么时候|[?？。！!])+\s*$""")
    private val suffix = Regex("""(?i)(?:\s*(?:的)?(?:发射日期|发布日期|上市日期|上线时间|发射时间|得主|新特性|新功能|屏幕尺寸|参数配置|技术规格|比分)|\s+(?:latest updates?|release notes?|new features?|screen size|technical specifications|launch date|release date|winner|score))$""")
    private val numbers = Regex("""[0-9]+(?:\.[0-9]+)*""")
    private val latinWord = Regex("""[A-Za-z]{2,}""")
    private val hanWord = Regex("""[\u3400-\u9fff]{2,}""")

    fun siteOf(query: String): String? = site.find(query)?.groupValues?.get(1)?.lowercase()

    fun shorter(query: String): String? {
        if (query.length > 200 || '"' in query || ':' in query || '/' in query) return null
        val clean = query.trim().replace(lead, "").replace(tail, "").trim().removeSuffix("的")
        val reduced = clean.replace(suffix, "").trim().removeSuffix("的")
        val subject = reduced.takeIf { latinWord.containsMatchIn(it) || hanWord.containsMatchIn(it) } ?: clean
        return subject.takeIf {
            !it.equals(query.trim(), ignoreCase = true) && it.length >= 2 &&
                (latinWord.containsMatchIn(it) || hanWord.containsMatchIn(it)) &&
                numbers.findAll(query).map { n -> n.value }.toList() == numbers.findAll(it).map { n -> n.value }.toList() &&
                TurnSearchPolicy.permitsQuery(it, null, false)
        }
    }

    private val dotted = Regex("""(?<![\d.])\d{1,5}(?:\.\d{1,5}){1,4}(?!\d|\.\d)""")
    private val label = Regex("""[a-zA-Z][a-zA-Z0-9]{1,31}|[\u3400-\u9fff]{2,16}""")
    private val qualifiers = Regex("""^[ -]+([A-Za-z][A-Za-z0-9]{1,24})\b""")
    private val modifiers = setOf(
        "version", "ver", "new", "release", "notes", "update", "updates", "changes", "changelog",
        "score", "rating", "rank", "ranking", "index", "leaderboard", "benchmarks", "benchmark",
        "features", "date", "time", "latest", "price", "support", "download", "official", "docs",
        "battery", "dimensions", "weight", "display", "screen", "size", "resolution", "speed", "comparison",
        "announcement", "install", "installation", "performance", "compatibility", "manual", "news", "details", "highlights", "specs", "specifications", "for", "of", "in", "to",
        "with", "and", "the", "what", "is", "how", "when", "does", "about", "search", "find",
        "版本", "新功能", "发布日期", "更新", "特性", "查询", "搜索", "最新", "官方", "分数", "指数", "排名",
    )

    /** One named subject and one unambiguous version. Extract a literal slice
     * where possible. Never rewrite quotes, operators, ranges or comparisons. */
    fun versionSubject(query: String): String? {
        val plain = query.replace(site, " ").trim()
        if (plain.length > 200 || plain.any { it in "\"“”:/@+|<>=()[]&" || it.isISOControl() } ||
            !TurnSearchPolicy.permitsQuery(plain, null, false)) return null
        val version = dotted.findAll(plain).singleOrNull() ?: return null
        if (numbers.findAll(plain).count() != 1) return null
        val prefix = plain.substring(0, version.range.first)
        val names = label.findAll(prefix).filterNot { it.value.lowercase() in modifiers }.toList()
        val nearest = names.lastOrNull() ?: return null
        val gap = prefix.substring(nearest.range.last + 1)
        val trailingDescription = names.size > 1 && names.first().value.any(Char::isUpperCase) &&
            nearest.value.all(Char::isLowerCase)
        val contiguous = !trailingDescription && gap.matches(Regex("""(?i)[\s‐‑–—_-]*(?:v(?:er(?:sion)?)?\.?\s*)?"""))
        val family = if (contiguous) nearest else names.first()
        val tail = plain.substring(version.range.last + 1)
        if (tail.firstOrNull()?.let { it in 'A'..'Z' || it in 'a'..'z' } == true) return null
        val extra = qualifiers.find(tail)?.takeUnless { it.groupValues[1].lowercase() in modifiers }?.value.orEmpty()
        val edition = if (extra.isEmpty()) "" else
            Regex("""(?i)^[ -]+(?:pro[ -]max|max|pro|mini|ultra|plus|lite|turbo|xl|air)\b""")
                .find(tail.drop(extra.length))?.value.orEmpty()
        val start = if (contiguous) prefix.substring(family.range.first) else family.value + " "
        return (start + version.value + extra + edition).takeIf { TurnSearchPolicy.permitsQuery(it, null, false) }
    }

    // Use a tight local binding for Latin product names. A decimal in a
    // different row, a patch version or another edition is not a match.
    fun versionBinding(query: String): Regex? {
        val subject = versionSubject(query) ?: return null
        val number = dotted.find(subject) ?: return null
        val family = label.find(subject)?.value?.takeIf { latinWord.matches(it) } ?: return null
        val edition = subject.substring(number.range.last + 1).trimStart(' ', '-')
        val end = if (edition.isEmpty()) "" else """[\s‐‑–—_-]+""" + Regex.escape(edition) + """(?![a-z0-9])"""
        return Regex("""(?<![a-z0-9])""" + Regex.escape(family) +
            """[\s‐‑–—_:-]*(?:(?:release|v(?:er(?:sion)?)?\.?|版本)[\s:‐‑–—_-]*)?""" +
            Regex.escape(number.value) + """(?![a-z0-9]|\.[0-9])""" + end, RegexOption.IGNORE_CASE)
    }

    fun versionRetry(query: String): String? {
        val subject = versionSubject(query) ?: return null
        return subject.takeUnless { it.equals(query.replace(site, " ").trim(), true) }
    }

    // Some indexes return only a few unrelated rows for site: queries. Send
    // the same terms without that operator to the SAME index after an empty
    // response, then require the original host and query locally.
    fun webRetry(query: String): String? {
        val scoped = site.findAll(query).toList()
        if (scoped.isEmpty()) return versionRetry(query) ?: shorter(query)
        if (scoped.size != 1 || !SearchFilters.validSite(scoped.single().groupValues[1].lowercase())) return null
        val words = query.replace(site, " ").trim()
        return versionRetry(words) ?: shorter(words) ?: words.takeIf { it.length >= 2 && ':' !in it && it.any(Char::isLetter) &&
            TurnSearchPolicy.permitsQuery(it, null, false) }
    }

    // Cross-script searches can contain a standalone international name.
    // Keep the complete name (including version and qualifiers) intact.
    fun englishSubject(query: String, filters: SearchFilters): String? {
        if (filters.language != null || filters.site != null || !hanWord.containsMatchIn(query)) return null
        val reduced = shorter(query) ?: return null
        return reduced.takeIf { latinWord.containsMatchIn(it) && it.all { ch -> ch.code in 32..126 } }
    }
}
