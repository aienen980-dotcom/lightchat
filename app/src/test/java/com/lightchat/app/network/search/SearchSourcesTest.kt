package com.lightchat.app.network.search

import com.lightchat.app.model.SearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSourcesTest {

    private fun result(
        title: String,
        url: String,
        snippet: String = "",
    ) = SearchResult(title, url, snippet)

    @Test
    fun canonicalUrlNormalizesHostSlashFragmentAndKeepsPathQueryCase() {
        assertEquals(
            "https://example.com/Path?q=A",
            SearchSources.canonicalUrl("https://Example.COM/Path/?q=A#Frag"),
        )
        assertEquals("https://example.com", SearchSources.canonicalUrl("https://example.com/"))
        assertEquals("http://example.com", SearchSources.canonicalUrl("http://example.com"))
        assertEquals(
            "https://example.com/a/b?x=1",
            SearchSources.canonicalUrl("https://example.com/a/b///?x=1#top"),
        )
        assertNull(SearchSources.canonicalUrl("ftp://example.com/file"))
        assertNull(SearchSources.canonicalUrl("javascript:alert(1)"))
        assertNull(SearchSources.canonicalUrl("/relative/path"))
        assertNull(SearchSources.canonicalUrl("https://user:pass@example.com/a"))
        assertNull(SearchSources.canonicalUrl("   "))
        assertNull(SearchSources.canonicalUrl("https://example.com/" + "a".repeat(2000)))
    }

    @Test
    fun dedupeKeepsFirstOrderAndCanonicalUrl() {
        val results = listOf(
            result("First", "https://Example.com/a/#one", "one"),
            result("Second", "https://example.com/b", "two"),
            result("Duplicate A", "https://example.com/a", "dup"),
            result("Duplicate B", "https://EXAMPLE.COM/b/#frag", "dup"),
            result("Third", "https://example.com/c", "three"),
        )
        val deduped = SearchSources.dedupe(results)
        assertEquals(listOf("First", "Second", "Third"), deduped.map { it.title })
        assertEquals("https://example.com/a", deduped[0].url)
        assertEquals("one", deduped[0].snippet)
        assertEquals("three", deduped[2].snippet)
    }

    @Test
    fun appendixUsesTitleAndDomainOnlyAndNeverSnippetsOrUrls() {
        val appendix = SearchSources.appendix(
            listOf(
                result("Example Title", "https://www.example.com/path?x=1#frag", "SECRET"),
                result("   ", "https://sub.example.org/page", "SECRET"),
            ),
        )
        assertEquals(
            "\n\n---\n**Sources**\n" +
                "1. Example Title — www.example.com\n" +
                "2. sub.example.org",
            appendix,
        )
        assertFalse(appendix.contains("SECRET"))
        assertFalse(appendix.contains("http"))
        assertFalse(appendix.contains("path"))
    }

    @Test
    fun parseRoundTripsNewAppendixAndStripsItFromBody() {
        val appendix = SearchSources.appendix(
            listOf(
                result("Kotlin 2.0 — release notes", "https://kotlinlang.org/docs/whatsnew.html", "s"),
                result("Another", "https://example.com/a", "s"),
            ),
        )
        val content = "The answer is **here**.\n\nDetails." + appendix
        val parsed = SearchSources.parse(content)
        assertEquals("The answer is **here**.\n\nDetails.", parsed.body)
        assertEquals(2, parsed.sources.size)
        assertEquals(SearchSources.Source(1, "Kotlin 2.0 — release notes", "kotlinlang.org"), parsed.sources[0])
        assertEquals(SearchSources.Source(2, "Another", "example.com"), parsed.sources[1])
        assertEquals("1. Kotlin 2.0 — release notes — kotlinlang.org\n2. Another — example.com", SearchSources.displayText(parsed.sources))
    }

    @Test
    fun parseUnderstandsLegacyVerboseMarkdownAppendix() {
        val content = "Old answer." + "\n\n---\n**Sources**\n" +
            "1. [Example Title](https://example.com/path?x=1) — example.com\n" +
            "2. [Fallback](https://www.example.org:8080/a) — www.example.org"
        val parsed = SearchSources.parse(content)
        assertEquals("Old answer.", parsed.body)
        assertEquals(
            listOf(
                SearchSources.Source(1, "Example Title", "example.com"),
                SearchSources.Source(2, "Fallback", "www.example.org"),
            ),
            parsed.sources,
        )
        assertFalse(SearchSources.displayText(parsed.sources).contains("http"))
    }

    @Test
    fun legacyAppendixUnescapesMarkdownAndDeduplicatesByUrl() {
        val content = "Answer.\n\n---\n**Sources**\n" +
            "1. [A \\[b\\] \\\\ c](https://example.com/a%28b%29) — example.com\n" +
            "2. [Dup](https://Example.com/a%28b%29#frag) — example.com\n" +
            "3. [Same title elsewhere](https://example.com/z) — example.com"
        val parsed = SearchSources.parse(content)
        assertEquals("Answer.", parsed.body)
        assertEquals(2, parsed.sources.size)
        assertEquals("A [b] \\ c", parsed.sources[0].title)
        assertEquals(1, parsed.sources[0].number)
        assertEquals(3, parsed.sources[1].number)
        assertEquals("Same title elsewhere", parsed.sources[1].title)
    }

    @Test
    fun parseHandlesChineseHeaderAndLegacyMissingDomain() {
        val content = "答案。\n\n---\n**来源**\n1. 标题 — example.com\n"
        val parsed = SearchSources.parse(content)
        assertEquals("答案。", parsed.body)
        assertEquals(listOf(SearchSources.Source(1, "标题", "example.com")), parsed.sources)

        val legacy = SearchSources.parse("Body\n---\n**Sources**\n1. [Title](https://example.com/x) —\n")
        assertEquals("Body", legacy.body)
        assertEquals(listOf(SearchSources.Source(1, "Title", "example.com")), legacy.sources)
    }

    @Test
    fun parseLeavesNormalMessagesAloneAndNeverCrashesOnMalformedAppendix() {
        val plain = "Just a normal answer with a list:\n1. one\n2. two"
        assertEquals(SearchSources.Parsed(plain, emptyList()), SearchSources.parse(plain))

        val malformed = "Body\n\n---\n**Sources**\nnot a source line"
        assertEquals(SearchSources.Parsed(malformed, emptyList()), SearchSources.parse(malformed))

        val malformedLink = "Body\n---\n**Sources**\n1. [broken](https://example.com"
        val parsed = SearchSources.parse(malformedLink)
        assertEquals("Body", parsed.body)
        assertEquals(1, parsed.sources.size)
        assertEquals("broken", parsed.sources[0].title)
        assertEquals("example.com", parsed.sources[0].domain)
        assertFalse(parsed.sources[0].title.contains("http"))
    }

    @Test
    fun parseDeduplicatesNewAppendixByTitleAndDomain() {
        val content = "Answer\n\n---\n**Sources**\n1. Same — example.com\n2. Same — EXAMPLE.com\n3. Other — example.org"
        val parsed = SearchSources.parse(content)
        assertEquals("Answer", parsed.body)
        assertEquals(
            listOf(
                SearchSources.Source(1, "Same", "example.com"),
                SearchSources.Source(3, "Other", "example.org"),
            ),
            parsed.sources,
        )
    }

    @Test
    fun displayLineFallsBackGracefullyForBlankFields() {
        assertEquals("1. Source", SearchSources.displayLine(SearchSources.Source(1, "", "")))
        assertEquals("2. Example.com", SearchSources.displayLine(SearchSources.Source(2, "Example.com", "example.com")))
        assertTrue(SearchSources.parse("").body.isEmpty())
        assertTrue(SearchSources.parse("").sources.isEmpty())
    }

    @Test
    fun citationRegistryAssignsIncreasingIdsAndReusesCanonicalUrl() {
        val registry = SearchSources.CitationRegistry()
        assertEquals(1, registry.nextNumber)
        assertEquals(1, registry.register("https://Example.com/a/#one"))
        assertEquals(1, registry.register("https://example.com/a"))
        assertEquals(2, registry.register("https://example.com/b?x=1"))
        assertEquals(1, registry.idFor("https://example.com/a"))
        assertEquals(2, registry.idFor("https://example.com/b?x=1#frag"))
        assertNull(registry.idFor("https://example.com/c"))
        assertNull(registry.register("javascript:alert(1)"))
        assertNull(registry.register("ftp://example.com/a"))
        assertNull(registry.idFor("not a url"))
        assertEquals(3, registry.nextNumber)
        assertEquals(
            mapOf(
                "https://example.com/a" to 1,
                "https://example.com/b?x=1" to 2,
            ),
            registry.snapshot(),
        )
    }

    @Test
    fun citationRegistryTreatsWwwAndNonWwwAsTheSameSource() {
        val registry = SearchSources.CitationRegistry()
        assertEquals(1, registry.register("https://www.example.com/a"))
        assertEquals(1, registry.register("https://example.com/a"))
        assertEquals(1, registry.idFor("https://www.example.com/a#frag"))
        assertEquals(1, registry.idFor("https://example.com/a"))
        assertEquals(2, registry.register("https://EXAMPLE.com/b"))
        assertEquals(2, registry.register("https://www.example.com/b"))
        assertEquals(1, registry.snapshot()["https://example.com/a"])
        assertEquals(2, registry.snapshot()["https://example.com/b"])
        assertEquals(2, registry.snapshot().size)
    }

    @Test
    fun citationRegistryReserveAndStartAfterAdvanceOnlyForward() {
        val registry = SearchSources.CitationRegistry(startAfter = 4)
        assertEquals(5, registry.nextNumber)
        registry.reserve(3)
        assertEquals(5, registry.nextNumber)
        registry.reserve(9)
        assertEquals(10, registry.nextNumber)
        assertEquals(10, registry.register("https://example.com/a"))
        assertEquals(11, registry.nextNumber)

        val snapshot = registry.snapshot()
        assertEquals(mapOf("https://example.com/a" to 10), snapshot)
        registry.register("https://example.com/b")
        assertEquals(mapOf("https://example.com/a" to 10), snapshot)
        assertEquals(
            mapOf(
                "https://example.com/a" to 10,
                "https://example.com/b" to 11,
            ),
            registry.snapshot(),
        )
    }

    @Test
    fun registryFromHistoryRebuildsGlobalIdsDeterministically() {
        val registry = SearchSources.CitationRegistry()
        val first = listOf(
            result("A", "https://example.com/a"),
            result("B", "https://example.com/b"),
        )
        val second = listOf(
            result("B again", "https://www.example.com/b#frag"),
            result("C", "https://example.com/c"),
        )
        val tool1 = SearchPrompt.toolResult("q1", first, registry = registry)
        val answer1 = SearchSources.withSourcesAppendix("Answer one", first, registry)
        val tool2 = SearchPrompt.toolResult("q2", second, registry = registry)
        val answer2 = SearchSources.withSourcesAppendix("Answer two", second, registry)
        assertEquals(4, registry.nextNumber)

        val rebuilt = SearchSources.registryFromHistory(listOf(tool1, answer1, tool2, answer2))
        assertEquals(registry.snapshot(), rebuilt.snapshot())
        assertEquals(registry.nextNumber, rebuilt.nextNumber)
        assertEquals(1, rebuilt.idFor("https://example.com/a"))
        assertEquals(2, rebuilt.idFor("https://example.com/b"))
        assertEquals(3, rebuilt.idFor("https://example.com/c"))
        assertEquals(4, rebuilt.register("https://example.com/d"))
        assertEquals(4, registry.register("https://example.com/d"))
        assertEquals(registry.snapshot(), rebuilt.snapshot())
    }

    @Test
    fun registryFromHistoryDropsAmbiguousLegacyNumbersAndNeverReusesIds() {
        val legacyTurn1 = SearchPrompt.toolResult(
            query = "q1",
            results = listOf(
                result("A", "https://example.com/a"),
                result("B", "https://example.com/b"),
            ),
        )
        val legacyTurn2 = SearchPrompt.toolResult(
            query = "q2",
            results = listOf(result("C", "https://example.com/c")),
        )
        val legacyAnswer = "Answer\n\n---\n**Sources**\n1. C — example.com\n2. B — example.com"
        val rebuilt = SearchSources.registryFromHistory(
            listOf(legacyTurn1, legacyTurn2, legacyAnswer),
        )
        // Number 1 was reused for A and C, so it is dropped for both.
        assertNull(rebuilt.idFor("https://example.com/a"))
        assertNull(rebuilt.idFor("https://example.com/c"))
        assertEquals(2, rebuilt.idFor("https://example.com/b"))
        assertEquals(3, rebuilt.nextNumber)
        assertEquals(3, rebuilt.register("https://example.com/a"))
        assertEquals(4, rebuilt.register("https://example.com/c"))
        assertEquals(2, rebuilt.register("https://example.com/b"))
        assertEquals(5, rebuilt.nextNumber)
    }

    @Test
    fun registryFromHistoryUsesLastUnambiguousNumberPerUrlAndKeepsOtherUrlsDistinct() {
        fun toolBlock(number: Int, url: String) =
            "[$number] Title\nURL: $url\nSnippet: s\n"

        val history = listOf(
            toolBlock(1, "https://example.com/a"),
            toolBlock(2, "https://example.com/b"),
            toolBlock(4, "https://www.example.com/a"),
            toolBlock(2, "https://example.com/c"),
        )
        val rebuilt = SearchSources.registryFromHistory(history)
        assertEquals(4, rebuilt.idFor("https://example.com/a"))
        assertNull(rebuilt.idFor("https://example.com/b"))
        assertNull(rebuilt.idFor("https://example.com/c"))
        assertEquals(5, rebuilt.nextNumber)
        assertEquals(5, rebuilt.register("https://example.com/b"))
        assertEquals(6, rebuilt.register("https://example.com/c"))
        assertEquals(4, rebuilt.register("https://example.com/a"))
    }

    @Test
    fun registryFromHistoryAdvancesNextNumberFromSourcesBlocksOnly() {
        val content = "Answer\n\n---\n**Sources**\n" +
            (1..8).joinToString("\n") { "$it. Title$it — example.com" }
        val rebuilt = SearchSources.registryFromHistory(listOf(content))
        assertEquals(9, rebuilt.nextNumber)
        assertTrue(rebuilt.snapshot().isEmpty())
        assertEquals(9, rebuilt.register("https://example.com/new"))
    }

    @Test
    fun withSourcesAppendixStripsOldBlocksAndIsIdempotent() {
        val registry = SearchSources.CitationRegistry()
        val first = listOf(
            result("First", "https://example.com/a"),
            result("Second", "https://example.com/b"),
        )
        val appended = SearchSources.withSourcesAppendix("Answer body.", first, registry)
        assertEquals(1, Regex("""\*\*Sources\*\*""").findAll(appended).count())
        assertTrue(
            appended.startsWith(
                "Answer body.\n\n---\n**Sources**\n" +
                    "1. First — example.com\n2. Second — example.com",
            ),
        )
        assertEquals(appended, SearchSources.withSourcesAppendix(appended, first, registry))

        val stacked = appended + SearchSources.appendix(first, registry)
        assertEquals(2, Regex("""\*\*Sources\*\*""").findAll(stacked).count())
        assertEquals(appended, SearchSources.withSourcesAppendix(stacked, first, registry))

        val second = listOf(
            result("Second again", "https://www.example.com/b"),
            result("Third", "https://example.com/c"),
        )
        val updated = SearchSources.withSourcesAppendix(appended, second, registry)
        assertEquals(1, Regex("""\*\*Sources\*\*""").findAll(updated).count())
        assertTrue(
            updated.startsWith(
                "Answer body.\n\n---\n**Sources**\n" +
                    "2. Second again — www.example.com\n3. Third — example.com",
            ),
        )
        assertEquals(updated, SearchSources.withSourcesAppendix(updated, second, registry))
    }

    @Test
    fun withSourcesAppendixWithoutRegistryUsesPerCallNumbersAndIsIdempotent() {
        val results = listOf(result("First", "https://example.com/a"))
        val once = SearchSources.withSourcesAppendix("Body", results)
        assertEquals("Body\n\n---\n**Sources**\n1. First — example.com", once)
        assertEquals(once, SearchSources.withSourcesAppendix(once, results))
    }

    @Test
    fun withSourcesAppendixRemovesStaleBlockWhenNoResults() {
        val results = listOf(result("First", "https://example.com/a"))
        val appended = SearchSources.withSourcesAppendix("Body", results)
        assertEquals("Body", SearchSources.withSourcesAppendix(appended, emptyList()))
    }

    @Test
    fun parseStripsRepeatedTrailingSourcesBlocksAndMergesSources() {
        val content = "Answer body.\n\n---\n**Sources**\n" +
            "1. First — example.com\n" +
            "2. Second — example.com\n\n" +
            "---\n**Sources**\n" +
            "2. Second — example.com\n" +
            "3. Third — example.org\n" +
            "1. First — EXAMPLE.com"
        val parsed = SearchSources.parse(content)
        assertEquals("Answer body.", parsed.body)
        assertEquals(
            listOf(
                SearchSources.Source(1, "First", "example.com"),
                SearchSources.Source(2, "Second", "example.com"),
                SearchSources.Source(3, "Third", "example.org"),
            ),
            parsed.sources,
        )
    }

    @Test
    fun parseMergesRepeatedLegacyBlocksAndDedupesWwwUrls() {
        val content = "Answer.\n---\n**Sources**\n" +
            "1. [Page](https://www.example.com/x) — www.example.com\n" +
            "2. [Other](https://example.com/y) — example.com\n" +
            "---\n**来源**\n" +
            "1. [Page again](https://example.com/x#frag) — example.com"
        val parsed = SearchSources.parse(content)
        assertEquals("Answer.", parsed.body)
        assertEquals(
            listOf(
                SearchSources.Source(1, "Page", "www.example.com"),
                SearchSources.Source(2, "Other", "example.com"),
            ),
            parsed.sources,
        )
    }

    @Test
    fun parseCapsMergedRepeatedBlocksAtTwentySources() {
        val firstBlock = (1..12).joinToString("\n") { "$it. Title$it — example.com" }
        val secondBlock = (13..22).joinToString("\n") { "$it. Title$it — example.org" }
        val content = "Body\n---\n**Sources**\n$firstBlock\n---\n**Sources**\n$secondBlock"
        val parsed = SearchSources.parse(content)
        assertEquals("Body", parsed.body)
        assertEquals(20, parsed.sources.size)
        assertEquals(12, parsed.sources.count { it.domain == "example.com" })
        assertEquals(8, parsed.sources.count { it.domain == "example.org" })
        assertEquals(20, parsed.sources.last().number)
    }

    @Test
    fun registryFromHistoryRestoresTitleDomainAliasesFromPersistedAppendix() {
        val registry = SearchSources.CitationRegistry()
        val appended = SearchSources.withSourcesAppendix(
            "Answer body.",
            listOf(result("Alpha report", "https://www.example.com/a")),
            registry,
        )
        val rebuilt = SearchSources.registryFromHistory(listOf(appended))
        assertEquals(2, rebuilt.nextNumber)
        // The URL is gone from the appendix, but title+domain resolves to the same ID.
        assertEquals(1, rebuilt.register("https://example.com/a", "Alpha report"))
        // A different URL must not inherit a number merely because title+domain match.
        assertEquals(2, rebuilt.register("https://example.com/other", "Alpha report"))
    }

    @Test
    fun registryFromHistoryDropsAmbiguousAliasNumbersButKeepsLastCleanAlias() {
        val ambiguous = SearchSources.registryFromHistory(
            listOf(
                "One.\n---\n**Sources**\n1. C — example.com",
                "Two.\n---\n**Sources**\n1. D — example.org",
            ),
        )
        assertEquals(2, ambiguous.register("https://example.com/c", "C"))
        assertEquals(3, ambiguous.register("https://example.org/d", "D"))

        val repeated = SearchSources.registryFromHistory(
            listOf(
                "One.\n---\n**Sources**\n1. C — example.com",
                "Two.\n---\n**Sources**\n2. C — example.com",
            ),
        )
        assertEquals(2, repeated.register("https://example.com/c", "C"))
    }
}
