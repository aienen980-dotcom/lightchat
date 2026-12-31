package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Canonicalizes and deduplicates search result URLs, formats the persisted
 * sources appendix, and parses that appendix back out of assistant messages.
 *
 * The compact legacy appendix contains only a title and domain.
 * Current chat messages use withEvidenceAppendix with explicit HTTP links:
 *
 * ```
 * ---
 * **Sources**
 * 1. Title — example.com
 * ```
 *
 * Older messages used markdown links (`1. [Title](https://example.com/x) — example.com`)
 * which carry the full URL. [parse] understands both so existing conversations
 * stay readable and collapse the same way, and never throws on malformed input.
 */
object SearchSources {
    const val MAX_URL_CHARS = 1024
    private const val MAX_TITLE_CHARS = 160
    private const val MAX_DOMAIN_CHARS = 120
    private const val MAX_SOURCES = 8
    private const val MAX_PARSED_SOURCES = 20
    private const val SOURCES_HEADER = "**Sources**"
    private const val SOURCES_HEADER_ZH = "**来源**"
    private const val TOOL_URL_PREFIX = "URL:"

    /**
     * Per-conversation canonical URL -> global citation number registry.
     * Numbers start after [startAfter] and only ever increase, so one source
     * keeps one citation number for the whole conversation, across turns.
     */
    class CitationRegistry(startAfter: Int = 0) {
        private val ids = LinkedHashMap<String, Int>()
        // Title+domain aliases learned from persisted appendix blocks, which omit URLs.
        private val aliases = LinkedHashMap<String, Int>()
        private var next = startAfter.coerceAtLeast(0) + 1

        /** The next number [register] will assign. */
        val nextNumber: Int
            get() = next

        /**
         * Returns the existing number for [url], or assigns and remembers the
         * next number. Returns null for unusable (non-http(s) or malformed)
         * URLs. www and non-www host variants share the same citation number.
         */
        fun register(url: String, title: String? = null): Int? {
            val key = SearchSources.citationKey(url) ?: return null
            ids[key]?.let { return it }
            val alias = title?.let { SearchSources.aliasKey(it, SearchSources.domainOf(url)) }
            if (alias != null) {
                aliases[alias]?.let { existing ->
                    // A number already owned by a different URL must never be reused.
                    if (ids.values.none { it == existing }) {
                        ids[key] = existing
                        return existing
                    }
                }
            }
            val id = next
            ids[key] = id
            if (alias != null) aliases.putIfAbsent(alias, id)
            next = id + 1
            return id
        }

        /** Existing number for [url] without assigning a new one. */
        fun idFor(url: String): Int? = SearchSources.citationKey(url)?.let { ids[it] }

        /** Moves the next number past [maxNumber]; never moves it backwards. */
        fun reserve(maxNumber: Int) {
            if (maxNumber >= next) next = maxNumber + 1
        }

        /** Copy of the current canonical URL -> number assignments. */
        fun snapshot(): Map<String, Int> = LinkedHashMap(ids)

        /** Tentative IDs used while fitting the current, as-yet unsent web results. */
        internal fun fork() = CitationRegistry(next - 1).also {
            it.ids.putAll(ids)
            it.aliases.putAll(aliases)
        }

        /** Used by [registryFromHistory] to restore a known mapping. */
        internal fun restore(key: String, id: Int) {
            if (id <= 0) return
            if (ids.values.any { it == id && ids[key] != id }) return
            ids[key] = id
            if (id >= next) next = id + 1
        }

        /** Used by [registryFromHistory] for URL-less appendix entries. */
        internal fun restoreAlias(alias: String, id: Int) {
            if (id <= 0) return
            if (ids.values.any { it == id }) return
            if (aliases.values.any { it == id && aliases[alias] != id }) return
            aliases[alias] = id
            if (id >= next) next = id + 1
        }
    }

    data class Source(
        val number: Int,
        val title: String,
        val domain: String,
        val url: String? = null,
        val publishedAt: String? = null,
        val score: Double? = null,
    )

    data class Report(val candidates: Int?, val excerpts: Int, val elapsedMs: Long)
    private val reportPattern = Regex("""\*\*Sources\*\* · (\d{1,6}|-) hits · (\d{1,2}) excerpts · (\d{1,10}) ms""")

    data class Parsed(
        /** Message text with the trailing appendix removed (unchanged when there is none). */
        val body: String,
        val sources: List<Source>,
        val report: Report? = null,
    )

    private val numberedLine = Regex("""^\s*(\d{1,6})\s*[.)]\s+(.+?)\s*$""")
    private val legacyLink = Regex("""^\[((?:\\.|[^\]])*)\]\(([^)]*)\)\s*(?:—\s*(.*))?$""")
    private val lenientLink = Regex("""^\[((?:\\.|[^\]])*)\]\((.*)$""")
    private val toolResultHeader = Regex("""^\s*\[(\d{1,6})]\s*(.*)$""")
    private val markdownEscape = Regex("""\\(.)""")
    private val controlChars = Regex("""[\u0000-\u001F\u007F]+""")
    private val whitespace = Regex("""\s+""")

    /** Stable title+domain key usable when only a persisted Sources block survives. */
    private fun aliasKey(title: String, domain: String): String? {
        val cleanTitle = cleanLine(title, MAX_TITLE_CHARS).lowercase(Locale.ROOT)
        val cleanDomain = cleanLine(domain, MAX_DOMAIN_CHARS)
            .lowercase(Locale.ROOT)
            .removePrefix("www.")
        if (cleanTitle.isEmpty() || cleanDomain.isEmpty()) return null
        return "$cleanTitle|$cleanDomain"
    }

    /**
     * Canonical form used for deduplication: http(s) only, no credentials,
     * lowercase host (OkHttp), fragment removed, and no trailing slash on the
     * path. Path and query case are preserved because they can be significant.
     * Returns null for anything that is not a safe http(s) URL.
     */
    fun canonicalUrl(raw: String, maxChars: Int = MAX_URL_CHARS): String? {
        val parsed = raw.trim().toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" && parsed.scheme != "http") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val clean = parsed.newBuilder().fragment(null).build().toString()
        val queryStart = clean.indexOf('?')
        val pathEnd = if (queryStart >= 0) queryStart else clean.length
        val pathPart = clean.substring(0, pathEnd).trimEnd('/')
        val queryPart = if (queryStart >= 0) clean.substring(queryStart) else ""
        val canonical = pathPart + if (queryPart == "?") "" else queryPart
        if (canonical.isEmpty() || canonical.length > maxChars) return null
        return canonical
    }

    // Canonical identity may ignore a final slash, whereas the actual
    // destination may require it. Keep plain article paths unchanged across
    // page requests, prompts, saved links and restored citations.
    internal fun destinationUrl(raw: String, maxChars: Int = MAX_URL_CHARS): String? {
        val canonical = canonicalUrl(raw, maxChars) ?: return null
        if (!raw.endsWith('/') || raw.endsWith("//") || '?' in raw || '#' in raw) return canonical
        val url = canonical.toHttpUrlOrNull() ?: return null
        if (url.encodedPath == "/") return canonical
        return (canonical + "/").takeIf { it.length <= maxChars }
    }

    fun domainOf(url: String): String {
        val parsed = url.trim().toHttpUrlOrNull() ?: return ""
        return parsed.host.trimEnd('.')
    }

    /**
     * Drops later results with the same canonical URL, preserving first-seen
     * order. The kept result uses a validated destination so the
     * prompt, citations, and appendix all refer to the same URL. Entries with
     * invalid URLs are kept (never fabricated) and deduplicated by raw text.
     */
    fun dedupe(results: List<SearchResult>): List<SearchResult> {
        if (results.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<SearchResult>(results.size)
        for (result in results) {
            val canonical = destinationUrl(result.url)
            val key = canonical?.let { stripWww(SearchEvidence.identity(it)) } ?: "raw:${result.url.trim()}"
            if (!seen.add(key)) continue
            out += if (canonical != null && canonical != result.url) {
                result.copy(url = canonical)
            } else {
                result
            }
        }
        return out
    }

    /** Allocate only evidence actually shared with the model. Reserve the
     * same per-answer budget for the appendix, irrespective of request timing. */
    fun selectTurnResults(
        previous: List<SearchResult>, batches: List<List<SearchResult>>, limit: Int = MAX_SOURCES,
    ): List<SearchResult> {
        val cap = limit.coerceIn(1, 30)
        val pool = linkedMapOf<String, SearchResult>()
        fun add(row: SearchResult) {
            val url = SearchEvidence.publicUrl(row.url) ?: return
            val key = citationKey(url) ?: return
            val previousRow = pool[key]
            if (previousRow == null && pool.size < cap) {
                pool[key] = row.copy(url = url)
            } else if (previousRow?.url == url && previousRow.bodyExcerpt == null && row.bodyExcerpt != null) {
                // A later detail lookup verified a page already in the quick pass.
                pool[key] = previousRow.copy(bodyExcerpt = row.bodyExcerpt, excerptFromFeed = row.excerptFromFeed,
                    updatedAt = row.updatedAt ?: previousRow.updatedAt, publishedAt = row.publishedAt ?: previousRow.publishedAt)
            }
        }
        previous.forEach(::add)
        // Fair allocation when three parallel calls together exceed the cap.
        for (rank in 0 until cap) for (batch in batches) batch.getOrNull(rank)?.let(::add)
        return pool.values.toList()
    }

    /** A model can quote an earlier reply verbatim, including the app's
     * appendix. Keep a quoted list as Markdown, not as a client-generated report. */
    internal fun asAnswerText(raw: String): String {
        if (SOURCES_HEADER !in raw && SOURCES_HEADER_ZH !in raw) return raw
        if (!scanTrailingSources(raw).stripped) return raw
        return raw.replace(SOURCES_HEADER, "__Sources__").replace(SOURCES_HEADER_ZH, "__来源__")
    }

    /** Persist bounded public article URLs, not the query or fetched snippets.
     * Angle-bracket Markdown destinations distinguish the new format from
     * display-only legacy links. Metadata is revalidated during parsing. */
    fun withEvidenceAppendix(
        content: String, results: List<SearchResult>, registry: CitationRegistry, report: Report? = null,
    ): String {
        val rows = dedupe(results).mapNotNull { row ->
            val url = SearchEvidence.publicUrl(row.url) ?: return@mapNotNull null
            val id = registry.idFor(url) ?: return@mapNotNull null
            val host = domainOf(url)
            val title = cleanLine(row.title, MAX_TITLE_CHARS).ifBlank { host }
                .replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
            val target = url.replace("(", "%28").replace(")", "%29")
            val line = buildString {
                append("$id. [$title](<$target>) — $host")
                row.publishedAt?.let { append(" · $it") }
                row.score?.let { append(" · score=$it") }
            }
            id to line
        }.sortedBy { it.first }
        val body = scanTrailingSources(content).body.trimEnd()
        if (rows.isEmpty()) return body
        val stats = if (report == null) "" else " · ${report.candidates ?: "-"} hits · ${report.excerpts} excerpts · ${report.elapsedMs} ms"
        return body + "\n\n---\n" + SOURCES_HEADER + stats + "\n" + rows.joinToString("\n") { it.second }
    }

    /** Visible source line without markdown, e.g. `1. Title — example.com`. */
    fun displayLine(source: Source): String {
        val title = source.title.ifBlank { source.domain }.ifBlank { "Source" }
        return buildString {
            append(source.number).append(". ").append(title)
            if (source.domain.isNotBlank() && !title.equals(source.domain, ignoreCase = true)) {
                append(" — ").append(source.domain)
            }
        }
    }

    fun displayText(sources: List<Source>): String =
        sources.joinToString("\n") { displayLine(it) }

    /**
     * Markdown appendix persisted after the assistant's answer. With a
     * [registry], entries keep their conversation-global citation numbers and
     * URLs that cannot be registered are omitted; without one, entries are
     * numbered 1.. for this call (existing behavior).
     */
    fun appendix(
        results: List<SearchResult>,
        registry: CitationRegistry? = null,
    ): String {
        val usable = dedupe(results).take(MAX_SOURCES)
        val numbered: List<Pair<Int, SearchResult>> = if (registry == null) {
            usable.mapIndexed { index, result -> (index + 1) to result }
        } else {
            usable.mapNotNull { result ->
                registry.register(result.url, result.title)?.let { number -> number to result }
            }
        }
        if (numbered.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine()
            appendLine("---")
            appendLine(SOURCES_HEADER)
            numbered.forEach { (number, result) ->
                val domain = domainOf(result.url)
                val title = cleanLine(result.title, MAX_TITLE_CHARS)
                    .ifBlank { domain }
                    .ifBlank { "Source" }
                append(number).append(". ").append(title)
                if (domain.isNotBlank() && !title.equals(domain, ignoreCase = true)) {
                    append(" — ").append(domain)
                }
                appendLine()
            }
        }.trimEnd()
    }

    /**
     * Replaces every trailing sources appendix block in [content] with exactly
     * one freshly formatted appendix for [results]. Calling this repeatedly is
     * idempotent and never stacks duplicate blocks. When [results] produce no
     * appendix (empty/unusable), existing trailing blocks are removed.
     */
    fun withSourcesAppendix(
        content: String,
        results: List<SearchResult>,
        registry: CitationRegistry? = null,
    ): String {
        val scanned = scanTrailingSources(content)
        val appendix = appendix(results, registry)
        if (appendix.isEmpty()) {
            return if (scanned.stripped) scanned.body else content
        }
        val body = if (scanned.stripped) scanned.body else content.trimEnd()
        return body + appendix
    }

    /**
     * Deterministically rebuilds a conversation's citation registry from
     * chronological message contents. Trailing Sources blocks advance the known
     * maximum number, and SearchPrompt tool-result blocks (`[n] title` followed
     * by `URL: ...`) recover canonical URL -> number mappings.
     *
     * Legacy messages restarted numbering every turn. A number seen with two
     * different canonical URLs is ambiguous and dropped for all of them, so
     * those URLs receive fresh numbers above the maximum when registered again.
     * When one URL was cited under several numbers, its last unambiguous number
     * wins; no number is ever assigned to two different URLs.
     */
    fun registryFromHistory(contents: List<String>, includeToolMessages: Boolean = true): CitationRegistry {
        var maxNumber = 0
        val occurrences = ArrayList<Pair<Int, String>>()
        val numberKeys = HashMap<Int, MutableSet<String>>()
        val aliasOccurrences = ArrayList<Pair<Int, String>>()
        val aliasNumberKeys = HashMap<Int, MutableSet<String>>()

        for (content in contents) {
            if (content.isEmpty()) continue
            val scanned = scanTrailingSources(content)
            if (scanned.maxNumber > maxNumber) maxNumber = scanned.maxNumber
            // Persisted appendix entries contain title+domain only. Their URL is
            // gone, so remember the alias to resolve the same source on later turns.
            for (entry in scanned.entries) {
                if (entry.source.url != null) {
                    val key = citationKey(entry.source.url) ?: continue
                    occurrences += entry.source.number to key
                    numberKeys.getOrPut(entry.source.number) { LinkedHashSet() }.add(key)
                    continue
                }
                if (entry.canonicalUrl != null) continue
                val alias = aliasKey(entry.source.title, entry.source.domain) ?: continue
                aliasOccurrences += entry.source.number to alias
                aliasNumberKeys.getOrPut(entry.source.number) { HashSet() }.add(alias)
            }

            if (!includeToolMessages) continue
            val lines = normalizeNewlines(content).split('\n')
            var index = 0
            while (index + 1 < lines.size) {
                val match = toolResultHeader.matchEntire(lines[index].trim())
                if (match != null) {
                    val number = match.groupValues[1].toIntOrNull()
                    val urlLine = lines[index + 1].trim()
                    if (number != null && number > 0 && urlLine.startsWith(TOOL_URL_PREFIX)) {
                        if (number > maxNumber) maxNumber = number
                        val key = citationKey(urlLine.substring(TOOL_URL_PREFIX.length).trim())
                        if (key != null) {
                            occurrences += number to key
                            numberKeys.getOrPut(number) { LinkedHashSet() }.add(key)
                        }
                    }
                }
                index++
            }
        }

        val ambiguous = numberKeys.filterValues { it.size > 1 }.keys
        val chosen = LinkedHashMap<String, Int>()
        val numberOwner = HashMap<Int, String>()
        for ((number, key) in occurrences) {
            if (number in ambiguous) continue
            val owner = numberOwner[number]
            if (owner != null && owner != key) continue
            numberOwner[number] = key
            chosen[key] = number
        }

        val registry = CitationRegistry(startAfter = maxNumber)
        val usedNumbers = HashSet<Int>()
        for ((key, number) in chosen) {
            if (usedNumbers.add(number)) registry.restore(key, number)
        }
        val aliasAmbiguous = aliasNumberKeys.filterValues { it.size > 1 }.keys
        val chosenAliases = LinkedHashMap<String, Int>()
        val aliasOwner = HashMap<Int, String>()
        for ((number, key) in aliasOccurrences) {
            if (number in aliasAmbiguous || number in usedNumbers) continue
            val owner = aliasOwner[number]
            if (owner != null && owner != key) continue
            aliasOwner[number] = key
            chosenAliases[key] = number
        }
        val usedAliasNumbers = HashSet<Int>()
        for ((key, number) in chosenAliases) {
            if (usedAliasNumbers.add(number)) registry.restoreAlias(key, number)
        }
        return registry
    }

    /**
     * Strips every contiguous trailing sources appendix block from a message
     * and merges their entries. Supports the current title+domain format and
     * the older markdown-link format; duplicate entries are collapsed by
     * canonical URL (www and non-www alike) or title+domain while keeping the
     * first line's number so citations stay anchored where possible.
     */
    fun parse(content: String): Parsed {
        val scanned = scanTrailingSources(content)
        if (!scanned.stripped) return Parsed(content, emptyList())
        val seen = HashSet<String>()
        val sources = ArrayList<Source>()
        for (entry in scanned.entries) {
            val key = entry.canonicalUrl?.let { "url:$it" }
                ?: "text:${entry.source.title.lowercase(Locale.ROOT)}|${entry.source.domain.lowercase(Locale.ROOT)}"
            if (!seen.add(key)) continue
            sources += entry.source
            if (sources.size >= (if (entry.source.url != null) 30 else MAX_PARSED_SOURCES)) break
        }
        return Parsed(scanned.body, sources, scanned.report)
    }

    private data class ScannedSources(
        val body: String,
        val entries: List<Entry>,
        val maxNumber: Int,
        val stripped: Boolean,
        val report: Report? = null,
    )

    /**
     * Finds and removes every contiguous trailing Sources appendix block
     * (`---` + `**Sources**`/`**来源**` + numbered lines), not just the last
     * one. [ScannedSources.body] is only meaningful when stripped is true.
     */
    private fun scanTrailingSources(content: String): ScannedSources {
        if (content.isEmpty()) return ScannedSources(content, emptyList(), 0, false)
        if (!content.contains(SOURCES_HEADER) && !content.contains(SOURCES_HEADER_ZH)) {
            return ScannedSources(content, emptyList(), 0, false)
        }
        val lines = normalizeNewlines(content).split('\n')
        var end = lines.size
        var maxNumber = 0
        var stripped = false
        var report: Report? = null
        val blocksReversed = ArrayList<List<Entry>>()
        while (true) {
            while (end > 0 && lines[end - 1].isBlank()) end--
            if (end <= 0) break
            var headerIndex = -1
            var separatorIndex = -1
            for (i in end - 1 downTo 1) {
                val label = lines[i].trim()
                val detail = reportPattern.matchEntire(label)?.groupValues
                if (label != SOURCES_HEADER && label != SOURCES_HEADER_ZH && detail == null) continue
                var previous = i - 1
                while (previous >= 0 && lines[previous].isBlank()) previous--
                if (previous < 0 || lines[previous].trim() != "---") continue
                var valid = false
                var entries = 0
                for (j in i + 1 until end) {
                    val line = lines[j]
                    if (line.isBlank()) continue
                    if (!numberedLine.matches(line)) {
                        valid = false
                        entries = 0
                        break
                    }
                    valid = true
                    entries++
                }
                if (!valid || entries == 0) continue
                if (!stripped && detail != null) report = Report(detail[1].toIntOrNull(),
                    detail[2].toInt().coerceAtMost(30), detail[3].toLong())
                headerIndex = i
                separatorIndex = previous
                break
            }
            if (headerIndex < 0) break

            val blockEntries = ArrayList<Entry>()
            for (j in headerIndex + 1 until end) {
                val line = lines[j]
                if (line.isBlank()) continue
                val match = numberedLine.matchEntire(line) ?: continue
                val number = match.groupValues[1].toIntOrNull() ?: continue
                if (number > maxNumber) maxNumber = number
                val entry = parseEntry(number, match.groupValues[2].trim())
                if (entry != null) blockEntries += entry
            }
            blocksReversed += blockEntries
            end = separatorIndex
            stripped = true
        }
        if (!stripped) return ScannedSources(content, emptyList(), 0, false)
        val entries = ArrayList<Entry>()
        for (block in blocksReversed.asReversed()) entries += block
        val body = lines.subList(0, end).joinToString("\n").trimEnd()
        return ScannedSources(body, entries, maxNumber, true, report)
    }

    private data class Entry(
        val source: Source,
        val canonicalUrl: String?,
    )

    private fun parseEntry(number: Int, rest: String): Entry? {
        if (rest.isEmpty()) return null
        val link = legacyLink.matchEntire(rest)
        if (link != null) {
            val rawTitle = unescapeMarkdown(link.groupValues[1])
            val target = link.groupValues[2].trim()
            if (target.startsWith('<') && target.endsWith('>')) {
                val url = SearchEvidence.publicUrl(target.drop(1).dropLast(1)) ?: return null
                val host = domainOf(url)
                val detail = link.groupValues[3].split(" · ")
                val date = detail.firstNotNullOfOrNull { SearchFilters.publication(it) }
                val score = detail.firstOrNull { it.startsWith("score=") }?.substringAfter('=')
                    ?.toDoubleOrNull()?.takeIf { it in 0.0..3.0 }
                return Entry(Source(number, cleanLine(rawTitle, MAX_TITLE_CHARS).ifBlank { host },
                    host, url, date, score), citationKey(url))
            }
            val rawUrl = decodeLegacyLinkUrl(target)
            val suffix = link.groupValues[3].trim()
            val domain = if (suffix.isNotEmpty()) cleanDomain(suffix) else domainOf(rawUrl)
            val title = cleanLine(rawTitle, MAX_TITLE_CHARS)
                .ifBlank { domain }
                .ifBlank { "Source" }
            val canonical = citationKey(rawUrl)
            return Entry(
                source = Source(number, title, domain),
                canonicalUrl = canonical ?: rawUrl.takeIf { it.isNotEmpty() }?.let { "raw:$it" },
            )
        }
        val brokenLink = lenientLink.matchEntire(rest)
        if (brokenLink != null) {
            val rawTitle = unescapeMarkdown(brokenLink.groupValues[1])
            val rawUrl = decodeLegacyLinkUrl(
                brokenLink.groupValues[2].substringBefore(' ').trimEnd(')'),
            )
            val domain = domainOf(rawUrl)
            val title = cleanLine(rawTitle, MAX_TITLE_CHARS)
                .ifBlank { domain }
                .ifBlank { "Source" }
            return Entry(
                source = Source(number, title, domain),
                canonicalUrl = citationKey(rawUrl) ?: rawUrl.takeIf { it.isNotEmpty() }?.let { "raw:$it" },
            )
        }

        val split = splitPlainEntry(rest)
        val titlePart = split?.first ?: rest
        val domain = split?.second?.let { cleanDomain(it) }.orEmpty()
        val title = cleanLine(titlePart, MAX_TITLE_CHARS)
            .ifBlank { domain }
            .ifBlank { "Source" }
        return Entry(Source(number, title, domain), canonicalUrl = null)
    }

    /**
     * Splits `Title — domain` (also en dash/hyphen variants and the older
     * `Title — https://…` shape) only when the right side looks like a host or
     * URL, so dashes inside a title are not mistaken for a domain separator.
     */
    private fun splitPlainEntry(rest: String): Pair<String, String>? {
        var bestIndex = -1
        var bestLength = 0
        for (separator in listOf(" — ", " – ", " - ")) {
            val index = rest.lastIndexOf(separator)
            if (index > bestIndex) {
                bestIndex = index
                bestLength = separator.length
            }
        }
        if (bestIndex <= 0) return null
        val left = rest.substring(0, bestIndex).trim()
        val right = rest.substring(bestIndex + bestLength).trim()
        if (left.isEmpty() || !looksLikeDomainOrUrl(right)) return null
        return left to right
    }

    private fun looksLikeDomainOrUrl(value: String): Boolean {
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        if (value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)
        ) return true
        val host = value.substringBefore('/').substringBefore('?').substringBefore('#')
        return host == "localhost" || host.contains('.') ||
            (host.contains(':') && host.any { it.isDigit() })
    }

    private fun cleanDomain(value: String): String {
        val raw = value.trim()
        if (raw.isEmpty()) return ""
        val fromUrl = domainOf(raw)
        if (fromUrl.isNotEmpty()) return fromUrl
        val host = raw.substringBefore('/').substringBefore('?').substringBefore('#')
        return cleanLine(host, MAX_DOMAIN_CHARS).lowercase(Locale.ROOT)
    }

    private fun unescapeMarkdown(value: String): String =
        markdownEscape.replace(value) { it.groupValues[1] }

    private fun decodeLegacyLinkUrl(value: String): String =
        value.replace("%28", "(", ignoreCase = true)
            .replace("%29", ")", ignoreCase = true)

    private fun cleanLine(value: String, maxChars: Int): String =
        value.replace(controlChars, " ")
            .replace(whitespace, " ")
            .trim()
            .take(maxChars)

    private fun normalizeNewlines(value: String): String =
        value.replace("\r\n", "\n").replace('\r', '\n')

    /**
     * Citation identity key: [canonicalUrl] with a leading `www.` host label
     * removed when another label follows, so `www.example.com/a` and
     * `example.com/a` share one citation id. Null for unusable URLs.
     */
    internal fun citationKey(raw: String): String? =
        canonicalUrl(raw)?.let { stripWww(SearchEvidence.identity(it)) }

    private fun stripWww(canonical: String): String {
        val schemeEnd = canonical.indexOf("://")
        if (schemeEnd < 0) return canonical
        val authorityStart = schemeEnd + 3
        var authorityEnd = authorityStart
        while (authorityEnd < canonical.length) {
            val c = canonical[authorityEnd]
            if (c == '/' || c == '?' || c == '#') break
            authorityEnd++
        }
        val authority = canonical.substring(authorityStart, authorityEnd)
        val portIndex = authority.indexOf(':')
        val host = if (portIndex >= 0) authority.substring(0, portIndex) else authority
        if (!host.startsWith("www.")) return canonical
        val strippedHost = host.substring(4)
        if (!strippedHost.contains('.')) return canonical
        val port = if (portIndex >= 0) authority.substring(portIndex) else ""
        return canonical.substring(0, authorityStart) + strippedHost + port +
            canonical.substring(authorityEnd)
    }
}
