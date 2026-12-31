package com.lightchat.app.network.search

import com.lightchat.app.model.SearchErrorKind
import com.lightchat.app.model.SearchException
import com.lightchat.app.model.SearchResult
import java.time.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.CacheControl
import okhttp3.Request
import org.jsoup.Jsoup

/** Public news feeds used by the publisher's own /news pages. The application
 * and channel IDs are public feed identifiers. No credentials, search terms,
 * versions, dates or user-selected domains are sent to the publisher. */
internal object GenshinNews {
    private const val MAINLAND = "https://act-api-takumi-static.mihoyo.com/content_v2_user/app/" +
        "16471662a82d418a/getContentList?iAppId=43&iChanId=719&iPageSize=30&iPage=1&sLangKey=zh-cn"
    private const val GLOBAL = "https://sg-public-api-static.hoyoverse.com/content_v2_user/app/" +
        "a1b1f9d3315447cc/getContentList?iAppId=32&iChanId=395&iPageSize=30&iPage=1&sLangKey="

    private enum class Feed(val endpoint: String, val articles: String, val language: String) {
        CN(MAINLAND, "https://ys.mihoyo.com/main/news/detail/", "zh"),
        ZH(GLOBAL + "zh-tw", "https://genshin.hoyoverse.com/zh-tw/news/detail/", "zh"),
        EN(GLOBAL + "en-us", "https://genshin.hoyoverse.com/en/news/detail/", "en"),
    }

    private val version = Regex("""(?<![\d.])\d{1,2}\.\d{1,2}(?!\d|\.\d)""")
    private val game = Regex("""(?i)原神|(?<![a-z])genshin(?:\s*impact)?(?![a-z])""")
    private val site = Regex("""(?i)(?:^|\s)site[:=](?:\*\.)?(\S+)""")
    private val banner = Regex("""(?i)卡池|祈[愿願]|复刻|復刻|\bbanners?\b|\bwish(?:es)?\b""")
    private val update = Regex("""(?i)更新[说說]明|更新[内內]容|update details|patch notes""")
    private val maintenance = Regex("""(?i)维[护護]|維護|maintenance""")
    private val events = Regex("""(?i)活动速递|活動快報|events preview""")
    private val unrelated = Regex("""(?i)创作者|創作者|激励计划|超话|discord quest""")
    private val phaseTwo = Regex("""(?i)第二期|下半|phase\s+(?:ii|2)\b""")
    private val phaseOne = Regex("""(?i)第一期|上半|phase\s+(?:i|1)\b""")
    private val number = Regex("""[1-9][0-9]{0,11}""")

    fun lane(query: String, filters: SearchFilters, onCount: (Int) -> Unit): AggregateSearch.Lane? {
        val terms = site.replace(query, "").trim()
        val wanted = version.findAll(terms).singleOrNull()?.value ?: return null
        val domains = site.findAll(query).map { it.groupValues[1].lowercase() }.toSet() + listOfNotNull(filters.site)
        if (domains.size > 1) return null
        val domain = domains.singleOrNull()
        if (!game.containsMatchIn(terms) && domain !in setOf("ys.mihoyo.com", "genshin.hoyoverse.com")) return null
        val zh = when (filters.language) {
            "zh" -> true
            "en" -> false
            null -> terms.any { it in '\u3400'..'\u9fff' }
            else -> return null
        }
        val feed = when (domain) {
            "mihoyo.com", "ys.mihoyo.com" -> if (filters.language == "en") return null else Feed.CN
            "hoyoverse.com", "genshin.hoyoverse.com" -> if (zh) Feed.ZH else Feed.EN
            null -> if (zh) Feed.CN else Feed.EN
            else -> return null
        }
        val request = Request.Builder().url(feed.endpoint)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/json")
            .header("User-Agent", "LightChat/0.4.13 (Android; com.lightchat.app; public search)")
            .build()
        return AggregateSearch.Lane("GenshinNews", FreeSearch.Step(request) { raw ->
            decode(raw, feed, wanted, terms, filters, onCount)
        })
    }

    private fun invalid(): Nothing =
        throw SearchException("The publisher news feed is unavailable.", SearchErrorKind.BAD_RESPONSE)

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun visibleText(source: String): String {
        if (source.isBlank()) return ""
        val body = Jsoup.parseBodyFragment(source.take(64_000)).body()
        body.select("script,style,iframe,template,form,noscript,svg,[hidden],[aria-hidden=true],[data-nosnippet]").remove()
        return body.text()
    }

    private fun decode(
        raw: String, feed: Feed, wanted: String, query: String, filters: SearchFilters, onCount: (Int) -> Unit,
    ): List<SearchResult> {
        val root = try { Json.parseToJsonElement(raw) as? JsonObject }
            catch (_: IllegalArgumentException) { null } ?: invalid()
        if ((root["retcode"] as? JsonPrimitive)?.intOrNull != 0) invalid()
        val posts = (root["data"] as? JsonObject)?.get("list") as? JsonArray ?: invalid()
        val wantsWishes = banner.containsMatchIn(query)
        val phase = if (phaseTwo.containsMatchIn(query)) phaseTwo else if (phaseOne.containsMatchIn(query)) phaseOne else null
        val candidates = posts.take(30).mapNotNull { element ->
            val post = element as? JsonObject ?: return@mapNotNull null
            val id = (post["iInfoId"] as? JsonPrimitive)?.content?.takeIf(number::matches) ?: return@mapNotNull null
            // The publisher uses sUrl for outbound videos and promotional
            // links. Never construct an article URL or fetch them as pages.
            if (post.text("sUrl").isNotBlank()) return@mapNotNull null
            val title = SearchRelevance.text(post.text("sTitle").take(300)).take(160)
            if (version.findAll(title).singleOrNull()?.value != wanted || unrelated.containsMatchIn(title))
                return@mapNotNull null
            val wishes = banner.containsMatchIn(title)
            if (wantsWishes && !wishes || phase != null && !phase.containsMatchIn(title)) return@mapNotNull null
            val priority = when {
                maintenance.containsMatchIn(title) && maintenance.containsMatchIn(query) -> 0
                events.containsMatchIn(title) && events.containsMatchIn(query) -> 0
                update.containsMatchIn(title) -> 1
                wishes -> 2
                maintenance.containsMatchIn(title) -> 3
                events.containsMatchIn(title) -> 4
                else -> 5
            }
            // dtStartTime is the news listing date. The server provides no
            // UTC offset. Never substitute creation time or event start time.
            val date = runCatching {
                LocalDateTime.parse(post.text("dtStartTime").replace(' ', 'T')).toLocalDate().toString()
            }.getOrNull()
            val intro = visibleText(post.text("sIntro").take(2048))
            val text = visibleText(post.text("sContent"))
            val excerpt = text.takeIf { it.length >= 24 }?.let { SearchEvidence.excerpt(it, query, 700) }
            if (intro.isBlank() && excerpt == null) return@mapNotNull null
            val snippet = SearchEvidence.excerpt(intro.ifBlank { text }, query, 150)
            priority to SearchResult(title, feed.articles + id, snippet, publishedAt = date,
                language = feed.language, sourceExcerpt = excerpt)
        }.distinctBy { it.second.url }
        onCount(candidates.size)
        return candidates.sortedBy { it.first }.map { it.second }.filter { filters.allows(it) }.take(6)
    }
}
