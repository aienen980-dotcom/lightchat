package com.lightchat.app.network.search

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.LocalDateTime
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CacheControl
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/** Dedicated, anonymous network boundary for untrusted result URLs. No search
 * service credentials, application interceptors or cookies enter this client. */
internal object PublicPages {
    private const val MAX_BYTES = 384L * 1024
    private val download = Regex("""(?i)\.(?:apk|exe|dmg|zip|gz|rar|7z|pdf|docx?|pptx?|xlsx?|json|xml|csv|jpg|png|webp|gif|svg|css|js|mp[34]|webm)$""")
    private val action = Regex("""(?i)(?:^|/)(?:logout|unsubscribe|delete|signout|download|confirm|reset|token|auth|login|oauth)(?:[./_-]|$)""")

    internal fun publicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        fun b(i: Int) = bytes[i].toInt() and 255
        val a = b(0)
        val c = b(1)
        if (bytes.size == 4) return a in 1..223 && a != 10 && a != 127 &&
            !(a == 100 && c in 64..127) && !(a == 169 && c == 254) &&
            !(a == 172 && c in 16..31) && !(a == 192 && (c == 0 || c == 168 || c == 88 && b(2) == 99)) &&
            !(a == 198 && (c in 18..19 || c == 51 && b(2) == 100)) &&
            !(a == 203 && c == 0 && b(2) == 113)
        // Global unicast only, excluding transition, documentation and protocol ranges.
        return bytes.size == 16 && a in 0x20..0x3f &&
            !(a == 0x20 && (c == 2 || c == 1 && (b(2) <= 1 || b(2) == 0x0d && b(3) == 0xb8))) &&
            !(a == 0x3f && c == 0xff)
    }

    internal fun publicDns(resolver: Dns): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // Filter the actual addresses the socket will use, without a
            // separate lookup that could race with a changing DNS answer.
            val addresses = resolver.lookup(hostname)
            if (addresses.isEmpty() || !addresses.all(::publicAddress)) throw UnknownHostException("Non-public address")
            return addresses
        }
    }

    // Re-check immediately before opening the route as well as when selecting
    // candidate pages. Never fall back to a direct connection for a proxy URL.
    private object PublicRoute : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            if (!allowsDirect(uri)) throw UnknownHostException("Direct page reading unavailable")
            return listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    val client by lazy {
        OkHttpClient.Builder()
            .proxySelector(PublicRoute)
            .dns(publicDns(Dns.SYSTEM))
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val articlePath = Regex("""(?i)(?:^|/)(?:articles?|news|posts?|notices?|announcements?|detail)(?:/|$)""")
    private val id = Regex("""[0-9]{1,20}""")
    private val locale = Regex("""(?i)[a-z]{2,3}(?:[-_][a-z]{2,4})?""")

    /** A page may use a numeric news ID and optional locale instead of a
     * slug. Reject search terms, redirects, duplicate IDs and opaque values. */
    private fun articleParameters(url: HttpUrl): Boolean {
        if (url.query == null) return true
        if (url.querySize !in 1..2 || !articlePath.containsMatchIn(url.encodedPath) ||
            '%' in url.encodedQuery.orEmpty()) return false
        var hasId = false
        var hasLanguage = false
        for (index in 0 until url.querySize) {
            val value = url.queryParameterValue(index) ?: return false
            when (url.queryParameterName(index)) {
                "id", "article_id", "news_id", "post_id" -> {
                    if (hasId || !id.matches(value)) return false
                    hasId = true
                }
                "lang", "language", "locale" -> {
                    if (hasLanguage || !locale.matches(value)) return false
                    hasLanguage = true
                }
                else -> return false
            }
        }
        return hasId || url.pathSegments.any { id.matches(it) }
    }

    fun request(raw: String): Request? {
        val url = SearchEvidence.publicUrl(raw)?.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || !articleParameters(url) || !SearchFilters.validSite(url.host) ||
            url.host.endsWith(".home.arpa") || url.host.endsWith(".onion") ||
            url.host.endsWith(".corp") || url.host.endsWith(".home") ||
            url.host.endsWith(".test") || url.host.endsWith(".invalid") ||
            url.host.endsWith(".arpa") || url.host.contains(".local.") ||
            url.host in setOf("api.exchange.coinbase.com", "cdn.jsdelivr.net")) return null
        val path = url.pathSegments.joinToString("/")
        if (download.containsMatchIn(path) || action.containsMatchIn(path) ||
            path.any { it.isISOControl() } || '\\' in path || '%' in path) return null
        return Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "LightChat/0.4.13 (Android; public page excerpt)")
            .header("Accept", "text/html, text/plain").get().build()
    }

    // Never silently bypass a configured device proxy. When it would do the
    // DNS lookup for us, leave this page as a search snippet.
    fun directAllowed(request: Request) = allowsDirect(request.url.toUri())

    private fun allowsDirect(uri: URI) = try {
        ProxySelector.getDefault()?.select(uri)?.let { routes ->
            routes.isNotEmpty() && routes.all { it.type() == Proxy.Type.DIRECT }
        } ?: true
    } catch (_: Exception) { false }

    data class Extraction(
        val excerpt: String? = null,
        val publishedAt: String? = null,
        val reason: String? = null,
        val fromTable: Boolean = false,
    ) {
        override fun toString() = "PageExtraction(redacted)"
    }

    private val blockSnippet = Regex("""(?i)\b(?:nosnippet|noai)\b|max-snippet\s*:\s*0\b""")
    private val hiddenStyle = Regex("""(?i)(?:display\s*:\s*none|visibility\s*:\s*hidden)\b""")
    private val whitespace = Regex("""[\s\p{Z}\p{Cc}]+""")
    private val cellTags = setOf("td", "th")
    private val chinese = Regex("""[\u3400-\u9fff]""")

    fun extract(response: Response, query: String): String? = parse(response, query).excerpt

    fun parse(response: Response, query: String): Extraction {
        if (response.isRedirect) return Extraction(reason = "redirect")
        if (response.code != 200) return Extraction(reason = "http_error")
        // Static HTML can explicitly declare itself inline. Reject actual
        // downloads, filenames, conflicting values and malformed dispositions.
        val disposition = response.headers("Content-Disposition")
        if (disposition.isNotEmpty() && disposition.singleOrNull()?.trim()?.equals("inline", true) != true) {
            return Extraction(reason = "attachment")
        }
        if (response.headers("X-Robots-Tag").any { blockSnippet.containsMatchIn(it) }) {
            return Extraction(reason = "robots")
        }
        val body = response.body
        val mime = body.contentType()
        if (mime == null || mime.type != "text" || mime.subtype !in setOf("plain", "html")) {
            return Extraction(reason = "unsupported_type")
        }
        val html = mime.subtype == "html"
        if (!html && body.contentLength() > MAX_BYTES) return Extraction(reason = "oversize")
        val input = body.source()
        // One-byte lookahead also covers transparent gzip and chunked bodies.
        // Never drain a long response to finish a paragraph or discover a date.
        val prefix = input.request(MAX_BYTES + 1)
        if ((!html && prefix) || (!prefix && body.contentLength() > MAX_BYTES)) return Extraction(reason = "oversize")
        val charset = mime.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val raw = if (prefix) input.readString(MAX_BYTES, charset) else input.readString(charset)
        val terms = focus(query)
        var published: String? = null
        val text = if (html) {
            // Parse bytes already read. Never load scripts, frames, links or assets.
            // Cap tag density before allocating a DOM with source ranges.
            if (prefix && raw.count { it == '<' } > 16_384) return Extraction(reason = "oversize")
            val doc = Parser.htmlParser().setTrackPosition(prefix).parseInput(raw, "")
            if (doc.select("meta[name=robots]").any { blockSnippet.containsMatchIn(it.attr("content")) }) {
                return Extraction(reason = "robots")
            }
            if (prefix && (!closed(doc.head()) || doc.body().sourceRange().isImplicit)) {
                return Extraction(reason = "oversize")
            }
            // Removing only a hidden cell can shift a value under a different header.
            for (element in doc.select("[hidden],[aria-hidden=true],[data-nosnippet],[style]")) {
                if (element.hasAttr("hidden") || element.hasAttr("data-nosnippet") ||
                    element.attr("aria-hidden").equals("true", true) || hiddenStyle.containsMatchIn(element.attr("style"))) {
                    val hidden = if (element.normalName() in cellTags) element.parent() else element
                    if (hidden?.parent() != null) hidden.remove()
                }
            }
            doc.select("style,nav,[role=navigation],[role=menu],aside,footer,form,iframe,svg,template,noscript").remove()
            published = publication(if (prefix) doc.head() else doc)
            doc.select("script,header").remove()
            val content = doc.selectFirst("#mw-content-text,main,[role=main]") ?: doc.body()
            if (content.selectFirst("table") != null) {
                val row = if (terms.summary) null else tableExcerpt(content, terms, prefix)
                if (row != null) return Extraction(row, published, if (prefix) "page_prefix" else "table_row", fromTable = true)
                // A flattened table loses column and row boundaries. Never treat
                // its leftover values as a paragraph, even on complete pages.
                content.select("table").remove()
            }
            val main = content.selectFirst("article") ?: content
            val paragraph = paragraphExcerpt(main, terms, prefix)
            if (paragraph != null) return Extraction(paragraph, published, if (prefix) "page_prefix" else null)
            if (prefix) return Extraction(reason = "oversize")
            main.text()
        } else raw
        val clean = text.replace(whitespace, " ").trim()
        if (!substantial(clean)) {
            return Extraction(publishedAt = published, reason = "too_short")
        }
        if (terms.summary && '\uFFFD' in clean) return Extraction(reason = "unrelated")
        val excerpt = relevantExcerpt(clean, terms) ?: return Extraction(reason = "unrelated")
        return Extraction(excerpt, published)
    }

    // A parser-generated end tag at EOF does not establish that the source
    // paragraph was complete. Never combine disjoint paragraphs as one quote.
    private fun closed(element: Element) = element.endSourceRange().let { it.isTracked && !it.isImplicit }

    private fun substantial(text: String) = text.length >= 80 ||
        text.length >= 24 && chinese.findAll(text).take(12).count() == 12

    private fun paragraphExcerpt(main: Element, terms: Focus, prefix: Boolean): String? {
        var best: String? = null
        var bestScore = -1
        for (p in main.select("p").take(96)) {
            if (prefix && !closed(p)) continue
            val text = p.text().replace(whitespace, " ").trim()
            if (!substantial(text) || '\uFFFD' in text) continue
            val excerpt = relevantExcerpt(text, terms) ?: continue
            if (terms.summary) return excerpt
            val score = terms.words.count { excerpt.contains(it, ignoreCase = true) }
            // A single coincidental keyword in a long page is weak evidence.
            // For a version query the subject and exact version were checked above.
            if (terms.versions.isEmpty() && score < minOf(2, terms.words.size)) continue
            if (score > bestScore) {
                best = excerpt
                bestScore = score
                if (score == terms.words.size) break
            }
        }
        return best
    }

    private val siteTerm = Regex("""(?i)(?:^|\s)site[:=]\S+""")
    private val versionTerm = Regex("""(?<![0-9.])[0-9]{1,12}(?:\.[0-9]{1,12}){1,8}(?![0-9]|\.[0-9])""")
    private val term = Regex("""[\u3400-\u9fff]{2,}|[A-Za-z][A-Za-z0-9]+|[\u3040-\u30ff\uac00-\ud7a3]{2,}|[0-9]{2,}""")
    private val generic = setOf("version", "new", "latest", "release", "the", "what", "for", "and", "in", "of",
        "版本", "最新", "更新", "搜索", "查询", "卡池", "公告", "时间", "官方")

    private val fields = setOf("score", "scores", "rank", "ranking", "rankings", "index", "results", "price",
        "leaderboard", "benchmark", "comparison", "table", "points", "rating", "model", "details", "specs",
        "排名", "得分", "指数", "分数", "榜单", "价格", "型号")
    private const val nameSeparator = """[\s‐‑–—_-]{0,6}"""
    private class Focus(
        val words: List<String>,
        val versions: List<Regex>,
        val rowWords: List<String>,
        val summary: Boolean,
    )

    private fun nameAnchor(family: String): String = when {
        chinese.containsMatchIn(family) -> Regex.escape(family)
        else -> """(?<![a-z0-9])""" + Regex.escape(family)
    }

    private fun focus(query: String): Focus {
        val normalized = Normalizer.normalize(query.take(512), Normalizer.Form.NFKC).replace(siteTerm, " ").trim()
        val q = normalized.lowercase(Locale.ROOT)
        val rowWords = term.findAll(q.replace(versionTerm, " ")).map { it.value }.take(24).toList()
        val words = rowWords.asSequence().flatMap { word ->
            if (word.length > 2 && chinese.containsMatchIn(word)) word.windowed(2).asSequence()
            else sequenceOf(word)
        }.filterNot { it in generic }.distinct().take(24).toList()
        // Match the family and version together. A decimal in the next row
        // or a different product's release number cannot confirm the subject.
        val binding = if (versionTerm.containsMatchIn(q)) QueryVariants.versionBinding(normalized.trim('"')) else null
        val versions = if (binding != null) listOf(binding) else versionTerm.findAll(q).take(4).map { hit ->
            // Keep non-Latin names next to the requested release too.
            val family = term.findAll(q.substring(0, hit.range.first)).map { it.value }.lastOrNull {
                it.any(Char::isLetter) && it !in generic && it !in fields && it != "ver"
            } ?: words.firstOrNull { it.any(Char::isLetter) && it !in fields }
            val number = """(?<![0-9.])""" + Regex.escape(hit.value) + """(?![a-z0-9]|\.[0-9])"""
            val anchor = if (family == null) "" else nameAnchor(family) + nameSeparator +
                """(?:(?:release|v(?:er(?:sion)?)?\.?|版本)$nameSeparator)?"""
            Regex(anchor + number, RegexOption.IGNORE_CASE)
        }.toList()
        return Focus(words.ifEmpty { rowWords }, versions, rowWords, query.isBlank())
    }

    /** Only simple grids have an unambiguous same-column mapping. Never
     * concatenate rows, take a score from another cell as a version, or
     * return a number whose header or value was truncated. */
    private fun tableExcerpt(main: Element, focus: Focus, prefix: Boolean): String? {
        var best: String? = null
        var bestScore = -1
        for (table in main.select("table").take(12)) {
            if (table.parents().any { it.normalName() == "table" } || table.selectFirst("table table") != null) continue
            if (table.select("[rowspan],[colspan]").any { element ->
                    listOf("rowspan","colspan").any { element.hasAttr(it) && element.attr(it).trim() != "1" }
                }) continue
            val rows = table.select("tr")
            val head = table.select("thead tr")
            // Several public data grids use an introductory category row
            // followed by the actual labels. Only accept a rectangular grid
            // whose last header names every column independently.
            if (head.size > 3) continue
            val header = head.lastOrNull() ?: rows.firstOrNull() ?: continue
            val headers = header.children()
            if (headers.size !in 2..24 || (prefix && !closed(header))) continue
            if (head.isNotEmpty()) {
                if (table.select("thead").size != 1 || head.any { line ->
                        (prefix && !closed(line)) || line.childrenSize() != headers.size ||
                            line.children().any { it.normalName() !in cellTags }
                    }) continue
            } else if (headers.any { it.normalName() != "th" }) continue
            val labels = headers.map { it.text().replace(whitespace, " ").trim() }
            if (labels.any { it.length !in 1..80 || '\uFFFD' in it } || labels.distinct().size != labels.size) continue
            val headerText = labels.joinToString(" ").lowercase(Locale.ROOT)
            val names = if (focus.versions.isNotEmpty()) {
                if (focus.words.none { it.any(Char::isLetter) && it !in generic && it !in fields }) continue
                focus.versions
            } else {
                val subjects = focus.rowWords.filterNot { it in generic || it in fields || it in headerText }
                if (subjects.none { it.any(Char::isLetter) }) continue
                val name = subjects.joinToString(nameSeparator) { Regex.escape(it) }
                listOf(Regex("""(?<![a-z0-9])$name(?![a-z0-9])""", RegexOption.IGNORE_CASE))
            }
            val headerScore = focus.words.count { it in headerText }
            if (headerScore <= bestScore) continue
            for (row in rows.asSequence().drop(1).take(512)) {
                if (row.parent()?.normalName() in setOf("thead", "tfoot") || (prefix && !closed(row))) continue
                val cells = row.children()
                if (cells.size != labels.size || cells.any { it.normalName() !in cellTags } ||
                    cells.none { it.normalName() == "td" }) continue
                val values = cells.map { it.text().replace(whitespace, " ").trim() }
                if (values.any { it.length > 240 || '\uFFFD' in it } || values.count { it.isNotBlank() } < 2) continue
                // A requested name must occupy one complete cell. A longer
                // edition name or a passing mention in a note is insufficient.
                if (values.none { value -> names.any { it.matches(value) } }) continue
                val excerpt = labels.indices.filter { values[it].isNotBlank() }
                    .joinToString(" | ") { labels[it] + ": " + values[it] }
                if (excerpt.length <= 700) {
                    best = excerpt
                    bestScore = headerScore
                    break
                }
            }
        }
        return best
    }

    /** A release number must match exactly and with its subject. */
    private fun relevantExcerpt(text: String, focus: Focus): String? {
        if (focus.summary) return SearchEvidence.excerpt(text, "", 700)
        if (focus.versions.isEmpty()) {
            val hit = focus.words.firstOrNull { text.contains(it, ignoreCase = true) } ?: return null
            return SearchEvidence.excerpt(text, hit, 700)
        }
        val hit = focus.versions.firstNotNullOfOrNull { it.find(text) } ?: return null
        if (text.length <= 700) return text
        // Anchor on this exact match, even when 17.3 precedes 7.3.
        var start = (hit.range.first - 230).coerceIn(0, text.length - 698)
        var end = start + 698
        if (text[start].isLowSurrogate()) start++
        if (text[end - 1].isHighSurrogate()) end--
        return (if (start > 0) "…" else "") + text.substring(start, end) + if (end < text.length) "…" else ""
    }

    private val publishedNames = setOf("article:published_time", "datepublished", "pubdate", "publishdate",
        "publish_date", "publication_date", "date_published", "parsely-pub-date",
        "pub_date", "og:published_time", "dcterms.issued", "dc.date.issued")
    private val compactOffset = Regex("""([+-][0-9]{2})([0-9]{2})$""")
    private val articleTypes = setOf("Article", "NewsArticle", "BlogPosting", "TechArticle", "ReportageNewsArticle")

    /** Accept explicitly published dates only. Neither page fetch time,
     * Last-Modified, arbitrary event dates nor dateModified are substitutes. */
    private fun publication(doc: Element): String? {
        fun valid(raw: String): String? {
            val stamp = raw.trim().takeIf { it.length in 10..64 } ?: return null
            SearchFilters.publication(stamp)?.let { return it }
            if (stamp.length < 16 || stamp[10] !in " T") return null
            val iso = compactOffset.replace(stamp.replace(' ', 'T'), "$1:$2")
            return SearchFilters.publication(iso) ?: runCatching {
                // A local time with no timezone establishes its day only.
                LocalDateTime.parse(iso).toLocalDate().toString()
            }.getOrNull()
        }
        val dates = mutableSetOf<String>()
        val head = if (doc is Document) doc.head() else doc
        for (meta in head.select("meta[content]").take(100)) {
            if (listOf("property", "itemprop", "name").any { meta.attr(it).lowercase(Locale.ROOT) in publishedNames }) {
                valid(meta.attr("content"))?.let(dates::add)
            }
        }
        if (dates.isEmpty()) {
            for (item in doc.select("meta[itemprop=datePublished],time[itemprop=datePublished],time[pubdate]").take(12)) {
                valid(item.attr("datetime").ifBlank { item.attr("content") })?.let(dates::add)
            }
        }
        if (dates.isEmpty()) {
            for (script in doc.select("script[type=application/ld+json]").take(6)) {
                val data = script.data()
                if (data.length > 32768 || !boundedDepth(data)) continue
                val root = runCatching { Json.parseToJsonElement(data) }.getOrNull() ?: continue
                for (item in entries(root)) {
                    val types = item["@type"] ?: continue
                    if (types !is JsonPrimitive && types !is JsonArray) continue
                    val names = if (types is JsonArray) types.take(8) else listOf(types)
                    if (names.none { (it as? JsonPrimitive)?.content?.substringAfterLast('/') in articleTypes }) continue
                    val value = (item["datePublished"] as? JsonPrimitive)?.content ?: continue
                    valid(value)?.let(dates::add)
                }
            }
        }
        // Multiple unrelated articles on a listing must not inherit the first date.
        if (dates.map { it.take(10) }.distinct().size != 1) return null
        return dates.maxByOrNull { it.length }
    }

    private fun entries(root: JsonElement): List<JsonObject> {
        val graph = (root as? JsonObject)?.get("@graph") as? JsonArray
        val list = graph ?: (root as? JsonArray) ?: return listOfNotNull(root as? JsonObject)
        return list.take(32).filterIsInstance<JsonObject>()
    }

    // Bound nesting before decoding untrusted embedded structured data.
    private fun boundedDepth(raw: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in raw) {
            if (escaped) escaped = false
            else if (quoted && c == '\\') escaped = true
            else if (c == '"') quoted = !quoted
            else if (!quoted && (c == '{' || c == '[') && ++depth > 16) return false
            else if (!quoted && (c == '}' || c == ']') && --depth < 0) return false
        }
        return depth == 0 && !quoted
    }
}
