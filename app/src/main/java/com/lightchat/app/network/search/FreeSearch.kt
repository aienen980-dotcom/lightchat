package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** Fixed HTTPS destinations for the two explicitly selected anonymous modes.
 * No discovered URLs are fetched. A specialist receives only a version or
 * trading pair. General searches use the already privacy-checked query. */
internal object FreeSearch {
    class Step(
        val request: Request,
        val alternateQuery: String? = null,
        val decode: (String) -> List<SearchResult>,
    ) {
        val isMwmbl get() = request.url.host == "api.mwmbl.org"
    }

    private fun get(url: HttpUrl, html: Boolean = false) = Request.Builder()
        .url(url)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("Accept", if (html) "text/html" else "application/json")
        .header("User-Agent", "LightChat/0.4.13 (Android; com.lightchat.app; public search)")
        .get().build()

    private fun invalid(): Nothing =
        throw SearchException("The public source returned unreadable data.", SearchErrorKind.BAD_RESPONSE)

    private fun parse(text: String) = Json.parseToJsonElement(text) as? JsonObject ?: invalid()
    private fun JsonObject.str(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun clean(value: String?, limit: Int) = SearchRelevance.text(value.orEmpty().take(4096)).take(limit)

    fun plan(
        adapter: SearchAdapter, query: String, limit: Int,
        filters: SearchFilters = SearchFilters(), review: CandidateReview? = null, onCandidates: (Int) -> Unit = {},
    ): List<Step> {
        require(adapter.fixedAnonymous)
        val web = mwmbl(query, limit, filters, onCandidates, review = review)
        if (SearchRelevance.siteFilter(query)) return listOf(web)
        // Try the exact spelling first. Only split a single unquoted acronym
        // plus a capitalized word, and only after an actual empty response.
        val parts = acronymName.matchEntire(query)
        if (parts != null) {
            val spaced = parts.groupValues[1] + " " + parts.groupValues[2]
            return listOf(web, mwmbl(spaced, limit, filters, onCandidates, alternate = true, review = review))
        }
        if (adapter == SearchAdapter.MWMBL) return listOf(web)
        // Never substitute a cached web excerpt for a requested live quote.
        quote(query)?.let { return listOf(it) }
        val v = version.findAll(query).singleOrNull()?.value
        val title = games.entries.singleOrNull { it.value.containsMatchIn(query) }?.key
        if (title != null && wish.containsMatchIn(query) && !weapon.containsMatchIn(query) &&
            (v != null || !version.containsMatchIn(query) && !past.containsMatchIn(query))
        ) {
            val alternative = if (title == "genshin" && v != null) wishes(v) else web
            return listOf(banners(title, v), alternative)
        }
        if (v != null && python.containsMatchIn(query) && release.containsMatchIn(query)) {
            return listOf(pythonNotes(v), web)
        }
        return listOf(web, wikipedia(query, limit, filters, onCandidates))
    }

    // Select recipients locally. A quote must stay a live ticker. Other
    // specialist lookups can be combined with independent web indexes.
    fun aggregate(
        query: String, filters: SearchFilters, articles: Boolean = false, review: CandidateReview? = null,
        onCount: (Int) -> Unit,
    ): List<AggregateSearch.Lane> {
        val steps = genshinCommunity(query, filters) ?: plan(SearchAdapter.FREE, query, 30, filters, review, onCount)
        val lanes = mutableListOf<AggregateSearch.Lane>()
        for (step in steps.filter { it.alternateQuery == null }) {
            val name = when (step.request.url.host) {
                "api.mwmbl.org" -> "Mwmbl"
                "cdn.jsdelivr.net" -> "Gacha"
                "wiki.biligame.com" -> "BWIKI"
                "docs.python.org" -> "Python"
                "api.exchange.coinbase.com" -> "Coinbase"
                "zh.wikipedia.org", "en.wikipedia.org" -> "Wikipedia"
                else -> error("Unrecognized public source")
            }
            val retry = if (step.isMwmbl) steps.firstOrNull { it.alternateQuery != null } else null
            lanes += AggregateSearch.Lane(name, step, retry)
        }
        if (lanes.any { it.name == "Coinbase" }) return lanes
        if (lanes.none { it.step.isMwmbl }) {
            lanes += AggregateSearch.Lane("Mwmbl", mwmbl(query, 30, filters, onCount, review = review))
        }
        val site = QueryVariants.siteOf(query)
        if (lanes.size == 1 && lanes[0].retry != null) {
            lanes += AggregateSearch.Lane("Wikipedia", wikipedia(query, 30, filters, onCount))
        }
        val specialist = lanes.any { it.name in setOf("Python", "BWIKI", "Gacha") }
        if (site == "github.com" || (site == null && !specialist && githubIntent.containsMatchIn(query))) {
            github(query, filters, onCount)?.let { lanes += AggregateSearch.Lane("GitHub", it) }
        }
        if (!specialist && lanes.none { it.retry != null }) {
            val variant = QueryVariants.webRetry(query)
            val index = lanes.indexOfFirst { it.step.isMwmbl }
            if (variant != null && index >= 0) {
                val match = when {
                    site == null -> variant
                    QueryVariants.versionRetry(query) == variant -> "$variant site:$site"
                    else -> query
                }
                lanes[index] = lanes[index].copy(retry = mwmbl(variant, 30, filters, onCount,
                    alternate = true, match = match, review = review))
            }
        }
        val index = lanes.indexOfFirst { it.name == "Wikipedia" }
        val wikiSite = site in setOf("wikipedia.org", "zh.wikipedia.org", "en.wikipedia.org")
        if ((index >= 0 || wikiSite) && WikiSearch.supports(query, filters)) {
            val summary = lanes.getOrNull(index)?.step ?: run {
                val lang = site?.substringBefore('.')?.takeIf { it in setOf("en","zh") }
                wikipedia(scopedSite.replace(query, " ").trim(), 30, filters.copy(language = lang ?: filters.language), onCount)
            }
            val article = if (articles) WikiSearch.step(query, 30, filters, onCount) else null
            val variant = if (site == null) QueryVariants.versionRetry(query) ?:
                (if (articles) QueryVariants.shorter(query) else QueryVariants.englishSubject(query, filters))
                else null
            val retry = variant?.takeIf { WikiSearch.supports(it, filters) }?.let {
                val next = if (articles) WikiSearch.step(it, 30, filters, onCount)
                    else wikipedia(it, 30, filters, onCount)
                Step(next.request, it, next.decode)
            }
            val lane = AggregateSearch.Lane("Wikipedia", article ?: summary, retry,
                summaryFallback = if (articles) summary else null)
            if (index >= 0) lanes[index] = lane else lanes += lane
        }
        return lanes
    }

    private val githubIntent = Regex("""(?i)\b(?:github|kotlin|python|linux|android|rust|open.source|repo|repository)\b|开源|代码库|仓库|源代码""")

    private fun github(query: String, filters: SearchFilters, onCount: (Int) -> Unit): Step? {
        val terms = query.replace(Regex("""(?i)(?:^|\s)site:github\.com\b|\bgithub\b|开源|代码库|仓库|源代码"""), " ")
            .trim().takeIf { it.isNotEmpty() && ':' !in it } ?: return null
        val url = "https://api.github.com/search/repositories".toHttpUrl().newBuilder()
            .addQueryParameter("q", terms).addQueryParameter("per_page", "15").build()
        return Step(get(url)) { text ->
            val items = parse(text)["items"] as? JsonArray ?: invalid()
            onCount(items.size)
            val rows = items.take(15).mapNotNull { item ->
                val repo = item as? JsonObject ?: return@mapNotNull null
                val path = repo.str("full_name")?.takeIf { it.matches(Regex("""[\w.-]+/[\w.-]+""")) }
                    ?: return@mapNotNull null
                val link = "https://github.com/$path"
                if (repo.str("html_url") != link) return@mapNotNull null
                val description = clean(repo.str("description"), 500)
                if (!SearchRelevance.usable(path, description)) return@mapNotNull null
                SearchResult(path.take(160), link, description,
                    publishedAt = SearchFilters.publication(repo.str("created_at"))).takeIf { filters.allows(it) }
            }
            SearchRelevance.rank(terms, rows, 15, strict = true, preserveOrder = true)
        }
    }

    private val acronymName = Regex("""([A-Z]{2,10})([A-Z][a-z]{2,40})""")

    private fun mwmbl(
        query: String, limit: Int, filters: SearchFilters, onCandidates: (Int) -> Unit, alternate: Boolean = false,
        match: String = query, review: CandidateReview? = null,
    ): Step {
        val url = SearchAdapter.MWMBL.defaultEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("q", query).build()
        return Step(get(url), alternateQuery = query.takeIf { alternate }) { raw ->
            val root = parse(raw)
            // Reject a stale response for a different query, even with HTTP 200.
            if (root.str("query")?.trim() != query || "error" in root) invalid()
            val items = root["results"] as? JsonArray ?: invalid()
            onCandidates(items.size)
            val candidates = items.take(150).mapNotNull { item ->
                val row = item as? JsonObject ?: return@mapNotNull null
                val link = SearchEvidence.publicUrl(row.str("url") ?: return@mapNotNull null) ?: return@mapNotNull null
                val title = clean(row.str("title"), 160)
                val snippet = clean(row.str("content"), 500)
                if (title.isBlank()) return@mapNotNull null
                // A generated topic index with no article text is not evidence.
                if (snippet.startsWith("$title content on ", ignoreCase = true) &&
                    link.toHttpUrl().pathSegments.firstOrNull() in setOf("t", "tag", "tags")
                ) return@mapNotNull null
                val published = SearchFilters.publication(row.str("published_at") ?: row.str("published_date"))
                val result = SearchResult(title, link, snippet, publishedAt = published)
                review?.observe("Mwmbl", result)
                result.takeIf { SearchRelevance.usable(title, snippet) && filters.allows(it) }
            }
            SearchRelevance.rank(match, candidates, limit, strict = true)
        }
    }

    private val highlight = Regex("""(?i)</?span[^>]{0,150}>""")

    private fun wikipedia(query: String, limit: Int, filters: SearchFilters, onCandidates: (Int) -> Unit): Step {
        val zh = filters.language == "zh" || filters.language == null && query.any { it in '\u3400'..'\u9fff' }
        val origin = if (zh) "https://zh.wikipedia.org" else "https://en.wikipedia.org"
        val url = "$origin/w/rest.php/v1/search/page".toHttpUrl().newBuilder()
            .addQueryParameter("q", query).addQueryParameter("limit", "10").build()
        return Step(get(url).newBuilder().apply {
            if (zh) header("Accept-Language", "zh-hans")
        }.build()) { raw ->
            val pages = parse(raw)["pages"] as? JsonArray ?: invalid()
            onCandidates(pages.size)
            val candidates = pages.take(10).mapNotNull { item ->
                val page = item as? JsonObject ?: return@mapNotNull null
                val key = page.str("key")?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                    ?: return@mapNotNull null
                val url = "$origin/wiki/".toHttpUrl().newBuilder().addPathSegment(key).build()
                val link = SearchEvidence.publicUrl(url.toString()) ?: return@mapNotNull null
                val title = clean(page.str("title"), 160)
                val excerpt = clean(page.str("excerpt")?.replace(highlight, ""), 500)
                val description = clean(page.str("description"), 160)
                val snippet = if (description.length >= 12 && !excerpt.contains(description, true)) {
                    listOf(description, excerpt).filter { it.isNotBlank() }.joinToString(" · ").take(500)
                } else excerpt
                if (title.isBlank() || !SearchRelevance.usable(title, snippet)) return@mapNotNull null
                SearchResult(title, link, snippet).takeIf { filters.allows(it) }
            }
            // An extra keyword in a different article can otherwise displace
            // the encyclopedia’s exact topic match for names, years and events.
            SearchRelevance.rank(query, candidates, limit, strict = true, preserveOrder = true)
        }
    }

    private val version = Regex("""(?<![\d.])(\d{1,2}\.\d{1,2})(?!\d|\.\d)""")
    private val games = mapOf(
        "genshin" to Regex("""(?i)原神|genshin"""),
        "starrail" to Regex("""(?i)星穹铁道|星穹鐵道|星铁|star rail"""),
        "zenless" to Regex("""(?i)绝区零|絕區零|zenless"""),
    )
    private val weapon = Regex("""(?i)武器|光锥|音擎|weapon|light cone|w-engine""")
    private val past = Regex("""(?i)历史|历代|以前|往期|上次|上个版本|history|previous|past|\d{4}""")
    private val wish = Regex("""(?i)卡池|祈愿|祈願|复刻|復刻|banners?|wishes""")
    private val python = Regex("""(?i)(?<![a-z])python(?![a-z])""")
    private val release = Regex("""(?i)新特性|新功能|发布说明|变化|更新|改动|release notes?|what.s new|new features?|changelog""")

    private enum class Focus { OVERVIEW, CHARACTERS, WISHES }
    private val scopedSite = Regex("""(?i)(?:^|\s)site:([\w.-]+)""")
    private val overview = Regex(
        """(?i)(?:原神|genshin(?:\s+impact)?)\s*(?:版本|version|v)?\s*\d{1,2}\.\d{1,2}\s*(?:版本)?\s*(?:前瞻(?:直播)?(?:总结)?|更新(?:内容)?|介绍|概览|版本信息|overview|preview)?[?？]?""",
    )

    // Scope this broader route to aggregate mode. A bare version can use the
    // matching preview, but a map, quest or weapon query must not turn into a
    // character schedule. The specialist receives only a validated version.
    private fun genshinCommunity(query: String, filters: SearchFilters): List<Step>? {
        val subject = scopedSite.replace(query, " ").trim()
        if (games.entries.singleOrNull { it.value.containsMatchIn(subject) }?.key != "genshin") return null
        if (weapon.containsMatchIn(subject)) return null
        val v = version.findAll(subject).singleOrNull()?.value
            ?: return if (subject.contains(Regex("""\d\.\d"""))) emptyList() else null
        val focus = when {
            wish.containsMatchIn(subject) -> Focus.WISHES
            subject.contains("新角色") || subject.contains("角色属性") -> Focus.CHARACTERS
            overview.matches(subject) -> Focus.OVERVIEW
            else -> return null
        }
        val sites = scopedSite.findAll(query).map { it.groupValues[1].lowercase(Locale.ROOT) }.toSet() +
            listOfNotNull(filters.site)
        if (filters.language != null && filters.language != "zh") return emptyList()
        if (sites.isNotEmpty() && sites != setOf("wiki.biligame.com")) return emptyList()
        return buildList {
            add(wishes(v, focus))
            if (sites.isEmpty() && focus != Focus.CHARACTERS) add(banners("genshin", v))
        }
    }

    private const val POOLS = "https://cdn.jsdelivr.net/gh/Xiao-QiLin/gacha-pools-data@main/pools.json"

    /** A small public snapshot containing several games. The fixed URL
     * discloses neither the selected game nor any query terms to the CDN. */
    private fun banners(id: String, wanted: String?) = Step(get(POOLS.toHttpUrl())) { raw ->
        val root = parse(raw)
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) invalid()
        val epoch = ((root["updated"] ?: root["generated"]) as? JsonPrimitive)?.longOrNull ?: invalid()
        val now = Instant.now().epochSecond
        if (epoch !in (now - 3 * 86400)..(now + 300)) return@Step emptyList()
        val rows = root["games"] as? JsonArray ?: invalid()
        val game = rows.filterIsInstance<JsonObject>().singleOrNull { it.str("id") == id } ?: return@Step emptyList()
        if ((game["ok"] as? JsonPrimitive)?.booleanOrNull != true) return@Step emptyList()
        val label = clean(game.str("name"), 30).ifBlank { return@Step emptyList() }
        val lines = mutableListOf<String>()
        for (slot in listOf("cur_ver", "next_ver")) {
            val v = game.str(slot + "_name")?.takeIf { version.matches(it) } ?: continue
            if (wanted != null && wanted != v) continue
            val period = game[slot] as? JsonObject ?: continue
            for ((key, phase) in listOf("first" to "上半", "second" to "下半")) {
                val pool = period[key] as? JsonObject ?: continue
                if (pool.str("ver")?.let { it != v } == true) continue
                val start = (pool["start"] as? JsonPrimitive)?.longOrNull ?: continue
                val end = (pool["end"] as? JsonPrimitive)?.longOrNull ?: continue
                if (start !in 1_500_000_000L..4_000_000_000L || end !in (start + 1)..(start + 120 * 86400)) continue
                val names = (pool["chars"] as? JsonArray)?.take(10)?.mapNotNull {
                    val item = it as? JsonObject ?: return@mapNotNull null
                    val name = clean(item.str("n"), 24).ifBlank { return@mapNotNull null }
                    val rarity = (item["r"] as? JsonPrimitive)?.longOrNull
                    if (rarity in 4L..5L) "$name（$rarity 星）" else name
                }?.distinct().orEmpty()
                if (names.isEmpty()) continue
                val startTime = Instant.ofEpochSecond(start)
                val endTime = Instant.ofEpochSecond(end)
                lines += "$v $phase " + names.joinToString("、") + "  $startTime — $endTime"
            }
        }
        if (lines.isEmpty()) return@Step emptyList()
        val update = Instant.ofEpochSecond(epoch)
        val summary = "社区数据，非官方公告。更新于 $update。时间均为 UTC。 " + lines.joinToString("。 ")
        // The snapshot is structured data. Its update timestamp is neither
        // a publication date nor the start of an event. No webpage text here.
        listOf(SearchResult("$label 角色卡池 · 卡池速览（社区整理）", POOLS, summary.take(500),
            language = "zh", updatedAt = update.toString()))
    }

    private fun pythonNotes(v: String): Step {
        val url = "https://docs.python.org/$v/whatsnew/$v.html".toHttpUrl()
        return Step(get(url, html = true)) { raw ->
            val title = clean(raw.substringAfter("<h1>", "").substringBefore("</h1>").replace("¶", ""), 160)
            val release = raw.substringAfter("id=\"summary-release-highlights\"", "")
                .substringAfter("</h2>", "").substringBefore("<section").take(8192)
            val summary = release.substringAfter("The biggest changes", "")
            val snippet = clean(if (summary.isBlank()) release else "The biggest changes$summary", 500)
            if (!title.contains("Python $v") || version.find(title)?.value != v ||
                !SearchRelevance.usable(title, snippet)
            ) emptyList() else listOf(SearchResult(title, url.toString(), snippet))
        }
    }

    // Android uses ICU. Escape literal closing braces as well as opening
    // braces. Keep this parser out of the general search class initializer.
    private object WishMarkup {
        val icon = Regex("""\{\{(?:图标|角色图标)\|([^{}|]{1,50})(?:\|[^{}]{0,100})?\}\}""")
        val heading = Regex("""(?m)^={2,4}\s*([^=\n]+?)\s*={2,4}\s*$""")
        val bannerHeading = Regex("""卡池|活动祈愿|角色祈愿""")
        val newCharacters = Regex("""新角色""")
        val unsafe = Regex("""(?i)[{}\[\]<>]|https?:|[\p{Cc}\p{Cf}]""")

        // Read only the first contiguous run of list items in this section.
        // Resolve simple character icons as displayed names, never expand
        // arbitrary templates or splice around an unrelated paragraph.
        fun passage(source: String, characters: Boolean): String? {
            val section = if (characters) newCharacters else bannerHeading
            val header = heading.findAll(source).firstOrNull { section.containsMatchIn(it.groupValues[1]) }
                ?: return null
            val lines = mutableListOf<String>()
            for (raw in source.substring(header.range.last + 1).take(4096).lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("==") && !line.startsWith("====")) break
                val text = icon.replace(line.trimStart('*', ' ')) { it.groupValues[1] }
                val usable = if (characters) line.startsWith("*") && ("星" in text || "属性" in text)
                    else wish.containsMatchIn(text) && !text.startsWith("注")
                if (!usable || text.length !in 4..250 || unsafe.containsMatchIn(text) || text.startsWith("==")) {
                    if (lines.isNotEmpty()) break
                    continue
                }
                if (lines.sumOf { it.length + 1 } + text.length > 700) break
                lines += text
            }
            return lines.joinToString("\n").takeIf { it.length >= 10 }
        }
    }

    private fun wishes(v: String, focus: Focus? = null): Step {
        val title = "原神" + v + "版本前瞻直播总结"
        val url = "https://wiki.biligame.com/ys/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query").addQueryParameter("prop", "revisions")
            .addQueryParameter("rvprop", "content|timestamp").addQueryParameter("rvslots", "main")
            .addQueryParameter("titles", title).addQueryParameter("format", "json")
            .addQueryParameter("utf8", "1").build()
        return Step(get(url)) { raw ->
            val pages = (parse(raw)["query"] as? JsonObject)?.get("pages") as? JsonObject ?: invalid()
            val page = pages.values.singleOrNull() as? JsonObject ?: invalid()
            if ("missing" in page || page.str("title") != title) return@Step emptyList()
            val revision = (page["revisions"] as? JsonArray)?.firstOrNull() as? JsonObject ?: invalid()
            val main = (revision["slots"] as? JsonObject)?.get("main") as? JsonObject ?: invalid()
            val source = main.str("*")?.take(64_000) ?: invalid()
            val characters = if (focus == Focus.CHARACTERS || focus == Focus.OVERVIEW) {
                WishMarkup.passage(source, characters = true)
            } else null
            val banners = if (focus == Focus.CHARACTERS) null else WishMarkup.passage(source, characters = false)
            val excerpt = characters ?: banners ?: return@Step emptyList()
            val summary = listOfNotNull(characters?.let { "新角色：$it" }, banners).joinToString("。")
            val snippet = clean(summary, 500)
            if (!SearchRelevance.usable(title, snippet)) return@Step emptyList()
            val updated = revision.str("timestamp")?.let {
                runCatching { Instant.parse(it).toString() }.getOrNull()
            }
            val link = "https://wiki.biligame.com/ys/".toHttpUrl().newBuilder().addPathSegment(title).build()
            listOf(SearchResult("$title · BWIKI（社区整理）", link.toString(), snippet,
                language = "zh", updatedAt = updated, sourceExcerpt = excerpt.takeIf { focus != null }))
        }
    }

    private val asset = Regex("""(?i)比特币|比特幣|以太坊|(?<![a-z])(?:bitcoin|ethereum|btc|eth)(?![a-z])""")
    private val price = Regex("""(?i)价格|價格|报价|行情|多少钱|多少美元|prices?|quotes?|spot|usd""")
    private val nonSpot = Regex("""(?i)人民币|人民幣|日元|欧元|港币|英镑|cny|rmb|eur|usdt|hkd|gbp|jpy|历史|预测|走势|原因|昨日|昨天|forecast|prediction|history|yesterday|\d{4}""")

    private fun quote(query: String): Step? {
        if (!price.containsMatchIn(query) || nonSpot.containsMatchIn(query)) return null
        val symbol = asset.findAll(query).map {
            when (it.value.lowercase(Locale.ROOT)) {
                "bitcoin", "btc", "比特币", "比特幣" -> "BTC"
                else -> "ETH"
            }
        }.distinct().singleOrNull() ?: return null
        val pair = "$symbol-USD"
        val url = "https://api.exchange.coinbase.com/products/$pair/ticker".toHttpUrl()
        return Step(get(url)) { raw ->
            val data = parse(raw)
            val amount = data.str("price")?.takeIf { it.matches(Regex("""\d{1,15}(?:\.\d{1,12})?""")) }
                ?.takeIf { it.toBigDecimal().signum() > 0 } ?: invalid()
            val time = Instant.parse(data.str("time") ?: invalid())
            val age = Instant.now().epochSecond - time.epochSecond
            if (age !in -60L..600L) invalid()
            listOf(SearchResult("Coinbase Exchange · $pair", url.toString(), "$pair last trade: $amount USD ($time)"))
        }
    }
}
