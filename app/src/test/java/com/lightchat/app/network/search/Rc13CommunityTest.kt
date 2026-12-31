package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Synthetic, deterministic MediaWiki and structured schedule records. */
class Rc13CommunityTest {
    private fun plan(q: String, filters: SearchFilters = SearchFilters()) =
        FreeSearch.aggregate(q, filters) {}.associate { it.name to it.step }

    private val text = """
        ==角色==
        ===新角色===
        *5星：冰属性·弓·{{图标|角色甲}}
        *5星：火属性·剑·{{图标|角色乙}}
        <center>[[文件:预览图.png]]</center>
        ===卡池顺序===
        ====活动祈愿====
        *第一期卡池：角色祈愿UP角色{{图标|角色甲}}
        *第二期卡池：角色祈愿UP角色{{图标|角色乙}}
        注：请以实际公告为准。
        *其他卡池：这条和前文不连续，不能拼成一段
        ==武器==
        *其他卡池：后续武器信息
    """.trimIndent()

    private fun wiki(source: String = text, version: String = "7.3", time: String = "2026-12-12T08:00:00Z"): String {
        val main = """{"*":${JsonPrimitive(source)}}"""
        val revision = """{"timestamp":"$time","slots":{"main":$main}}"""
        val page = """{"title":"原神${version}版本前瞻直播总结","revisions":[$revision]}"""
        return """{"query":{"pages":{"123":$page}}}"""
    }

    @Test fun compactVersionUsesTheMatchingPreviewAndOnlyItsUpdateTime() {
        for (query in listOf("原神7.3", "原神 7.3 版本", "Genshin Impact 7.3")) {
            val steps = plan(query)
            assertTrue("Gacha" in steps)
            val lookup = steps.getValue("BWIKI")
            assertEquals("原神7.3版本前瞻直播总结", lookup.request.url.queryParameter("titles"))
            assertNull(lookup.request.url.queryParameter("q"))
            assertTrue("timestamp" in lookup.request.url.queryParameter("rvprop").orEmpty())
            val row = lookup.decode(wiki()).single()
            assertEquals("2026-12-12T08:00:00Z", row.updatedAt)
            assertNull(row.publishedAt)
            assertNull(row.bodyExcerpt)
            assertTrue(row.snippet.contains("第一期卡池"))
            assertEquals("5星：冰属性·弓·角色甲\n5星：火属性·剑·角色乙", row.sourceExcerpt)
            assertTrue(lookup.decode(wiki(version = "17.3")).isEmpty())
            assertTrue(lookup.decode(wiki(version = "7.30")).isEmpty())
        }
    }

    @Test fun passageDoesNotSpliceSeparatedSectionsOrExecuteMarkup() {
        val lookup = plan("原神7.3卡池").getValue("BWIKI")
        val row = lookup.decode(wiki(time = "not-a-date")).single()
        assertNull(row.updatedAt)
        assertEquals("第一期卡池：角色祈愿UP角色角色甲\n第二期卡池：角色祈愿UP角色角色乙", row.sourceExcerpt)
        assertFalse(row.snippet.contains("其他卡池"))
        assertTrue(lookup.decode(wiki("===卡池===\n*第一期卡池：{{恶意模板|参数}}")).isEmpty())
        assertTrue(lookup.decode(wiki("===卡池===\n*第一期卡池：<script>代码</script>")).isEmpty())
        val old = FreeSearch.plan(SearchAdapter.FREE, "原神7.3卡池", 5).last().decode(wiki()).single()
        assertNull(old.sourceExcerpt)
    }

    @Test fun scopeRestrictionsAndUnrelatedTopicsNeverProduceSchedules() {
        for (query in listOf("原神7.3 site:wiki.biligame.com", "site:wiki.biligame.com 原神7.3卡池")) {
            val steps = plan(query)
            assertTrue("BWIKI" in steps)
            assertFalse("Gacha" in steps)
        }
        for (query in listOf("原神7.3地图", "原神7.3武器卡池", "原神7.3.1卡池", "原神7.2和7.3卡池",
            "原神7.3 site:hoyolab.com", "原神7.3卡池 site:wiki.biligame.com.evil.test")) {
            assertTrue(query, plan(query).keys.none { it in setOf("Gacha", "BWIKI") })
        }
        val scope = plan("原神7.3卡池", SearchFilters(site = "hoyoverse.com"))
        assertFalse("BWIKI" in scope)
        assertFalse("Gacha" in scope)
        assertFalse("Gacha" in plan("原神7.3新角色"))
        assertTrue(FreeSearch.plan(SearchAdapter.FREE, "原神7.3", 5).first().isMwmbl)
        assertEquals(1, FreeSearch.plan(SearchAdapter.MWMBL, "原神7.3", 5).size)
    }

    @Test fun structuredSnapshotIsNotAWebPageOrAPublicationDate() {
        val now = Instant.now().epochSecond
        val sample = """{"ok":true,"updated":$now,"games":[{"id":"genshin","name":"原神","ok":true,
            "cur_ver_name":"7.3","cur_ver":{"first":{"ver":"7.3","start":$now,"end":${now + 3600},
            "chars":[{"n":"角色甲","r":5}]}}}]}"""
        val step = plan("原神7.3").getValue("Gacha")
        val row = step.decode(sample).single()
        assertEquals(Instant.ofEpochSecond(now).toString(), row.updatedAt)
        assertTrue(row.snippet.contains("角色甲") && row.snippet.contains("UTC"))
        assertNull(row.publishedAt)
        assertNull(row.sourceExcerpt)
        assertNull(row.bodyExcerpt)
        assertTrue(step.decode(sample.replace("7.3", "7.4")).isEmpty())
    }
}
