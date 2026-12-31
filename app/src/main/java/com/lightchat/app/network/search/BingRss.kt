package com.lightchat.app.network.search

import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Treat RSS as untrusted XML. The enclosing transport caps the decoded bytes.
 * Inspect the full bounded candidate list before applying the display limit. */
internal object BingRss {
    private val dtd = Regex("""(?i)<!\s*(?:DOCTYPE|ENTITY)\b""")
    private val fields = setOf("title", "description", "link", "summary", "encoded", "content", "pubdate", "date", "language")

    private class Feed : DefaultHandler() {
        var depth = 0
        var itemDepth = 0
        var field: String? = null
        var validFeed = false
        val rows = mutableListOf<Map<String, StringBuilder>>()
        private val row = mutableMapOf<String, StringBuilder>()
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            throw SAXException("External entity")
        }
        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            val tag = qName.substringAfterLast(':').lowercase(Locale.ROOT)
            if (++depth > 48) throw SAXException("Depth")
            if (depth == 1) validFeed = tag == "rss" || tag == "channel"
            if (tag == "item" && itemDepth == 0) {
                itemDepth = depth
                row.clear()
            } else if (itemDepth > 0 && depth == itemDepth + 1) {
                field = tag.takeIf { it in fields }
            } else if (field != null) {
                characters(charArrayOf(' '), 0, 1)
            }
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            val key = field ?: return
            val part = row.getOrPut(key) { StringBuilder() }
            if (part.length < 8192) part.append(ch, start, minOf(length, 8192 - part.length))
        }
        override fun endElement(uri: String, localName: String, qName: String) {
            if (field != null && depth > itemDepth + 1) characters(charArrayOf(' '), 0, 1)
            if (itemDepth > 0 && depth == itemDepth + 1) field = null
            if (depth == itemDepth) {
                if (rows.size < 48) rows += row.toMap()
                itemDepth = 0
            }
            depth--
        }
    }

    fun parse(
        xml: String, query: String, limit: Int, filters: SearchFilters = SearchFilters(),
        review: CandidateReview? = null, count: (Int) -> Unit = {},
    ): List<SearchResult> {
        fun invalid(): Nothing = throw SearchException("Unreadable Bing RSS response.", SearchErrorKind.BAD_RESPONSE)
        if (dtd.containsMatchIn(xml)) invalid()
        val handler = Feed()
        try {
            val parser = SAXParserFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
            }.newSAXParser()
            parser.parse(InputSource(StringReader(xml.removePrefix("\uFEFF"))), handler)
        } catch (_: Exception) { invalid() }
        if (!handler.validFeed) invalid()
        count(handler.rows.size)
        val candidates = handler.rows.mapNotNull { row ->
            val rawLink = row["link"]?.toString()?.trim() ?: return@mapNotNull null
            val url = SearchEvidence.publicUrl(rawLink) ?: return@mapNotNull null
            val title = SearchRelevance.text(row["title"]?.toString().orEmpty())
                .ifBlank { SearchSources.domainOf(url) }.take(160)
            val snippet = listOf("description", "encoded", "summary", "content")
                .mapNotNull { key -> row[key]?.let { SearchEvidence.excerpt(SearchRelevance.text(it.toString()), query, 750) } }
                .filter { SearchRelevance.usable(title, it) }
                .maxByOrNull { it.length }.orEmpty()
            val date = SearchFilters.publication((row["pubdate"] ?: row["date"])?.toString())
            val lang = row["language"]?.toString()?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.matches(Regex("""[a-z]{2,3}(?:-[a-z]{2,8})?""")) }
            val result = SearchResult(title, url, snippet, date, lang)
            review?.observe("Bing", result)
            result.takeIf { snippet.isNotEmpty() && filters.allows(it) }
        }
        return SearchRelevance.rank(query, candidates, limit, strict = false)
    }

    fun refine(query: String): String? = SearchRelevance.refine(query)
}
