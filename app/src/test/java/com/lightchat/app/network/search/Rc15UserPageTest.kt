package com.lightchat.app.network.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parse and inspect requests only. No DNS, client execution or web access. */
class Rc15UserPageTest {
    private val page = "https://example.org/articles/42"

    @Test fun requiresOneExplicitCommandAndUsesOnlyItsLiteralUrl() {
        val cases = listOf(
            "读取 $page" to page,
            "请帮我打开这个网页：$page，查一下排名" to page,
            "请阅读并总结 $page" to page,
            "Read and summarize $page" to page,
            "总结一下$page。" to page,
            "阅读 $page/ 关注发布日期" to "$page/",
            "  Please READ this article: $page  " to page,
            "Open $page，GPT-6.3 Astra 指数" to page,
            "summarise $page release date?" to page,
            "Please summarize https://docs.python.org/3/whatsnew/3.14.html Python 3.14" to
                "https://docs.python.org/3/whatsnew/3.14.html",
            "请打开 https://artificialanalysis.ai/leaderboards/models，GPT-6.3 Astra 指数" to
                "https://artificialanalysis.ai/leaderboards/models",
        )
        for ((text, url) in cases) {
            assertTrue(text, UserPage.looksLikeCommand(text))
            val req = requireNotNull(UserPage.requested(text)) { text }
            assertEquals("GET", req.method)
            assertEquals(url, req.url.toString())
            assertNull(req.header("Authorization"))
            assertNull(req.header("Cookie"))
            assertNull(req.header("Referer"))
        }
    }

    @Test fun catchesRejectedUrlCommandsForRoutingWithoutAuthorizingThem() {
        for (text in listOf(
            "打开 http://example.org/path", "  读取 HTTPS://example.org/articles/42",
            "Please OPEN: hTtP://foo.invalid/test", "read hTtPs://example.org/news",
            "总结一下 https://", "Read $page?secret=abc", "Open $page $page",
            "read\t$page", "请打开\n$page", "read\u00a0$page",
            "Open $page " + "x".repeat(200), "打开 $page，别读取",
        )) {
            assertTrue(text, UserPage.looksLikeCommand(text))
            assertNull(text, UserPage.requested(text))
        }
        for (text in listOf(null, "", page, "Open something", "不要打开 $page",
            "搜索 $page", "Translate: Read $page", "“打开 $page”", "open ftp://example.org/file",
        )) assertFalse(text, UserPage.looksLikeCommand(text))
    }

    @Test fun noImplicitQuotedAmbiguousOrNegatedRequests() {
        for (text in listOf(null, "", page, "打开网站", "可以打开网站吗", "open example.org/story",
            "search $page", "open$page", "文章里说打开 $page", "Translate: read $page",
            "“请打开 $page”", "read \"$page\"", "open [$page]($page)", "> Read $page",
            "请不要打开 $page", "请打开 $page，但别访问", "读取 $page 不要联网",
            "Don't open $page", "Read $page do not visit", "Open $page as an example",
            "Open $page $page", "读取 $page，https://example.com/other", "open $page //other.org",
            "read $page www.example.com", "read $page example.com", "open $page http://example.org",
            "打开 $page，mailto:a@b.dev", "read $page https：//example.org", "read $page " + "a".repeat(200),
        )) assertNull(text, UserPage.requested(text))
    }

    @Test fun rejectsPrivateOrTransformedDestinationsBeforeAnyUrlCleanup() {
        for (raw in listOf("http://example.org/article", "https://example.org", "https://example.org/",
            "https://127.1/story", "https://[::1]/story", "https://printer.local/story",
            "https://server.internal/story", "https://169.254.169.254/latest", "https://localhost/story",
            "https://@example.org/story", "https://me:pwd@example.org/story", "https://example.org:443/story",
            "https://example.org:8080/story", "https://example.org./story", "https://ExAmPle.org/story",
            "https://ｅxample.org/story", "https://xn--bcher-kva.example/story", "https://example.org//story",
            "https://example.org/../story", "https://example.org/./story", "https://example.org\\story",
            "$page?id=1", "$page?utm_source=test", "$page?", "$page#fragment", "$page#",
            "$page/%2e%2e/story", "$page/%41", "$page/%252f", "$page;id=1", "$page//",
            "$page\u0000", "$page\n", "$page\u202E", "$page\u200B", "$page\t", "$page\u00a0score",
        )) assertNull(raw, UserPage.requested("open $raw"))
    }

    @Test fun rejectsSecretsPersonalDataAndActionPaths() {
        for (part in listOf(
            "token/value", "foo-access-token", "reset-password", "account/info", "log-out",
            "sign_in", "download", "admin/jobs", "subscribe", "callback", "share/value",
            "invite/code", "deleteAccount", "secret/value", "my-session", "file.pdf", "data.json",
            "accessToken/something", "magic-link/code", "aaBBccDDxxEeyyFf",
            "13812345678", "a8b7c6d5e4f3", "AbC123XyZ789", "sk-abcdefghijklmnopqrst",
            "a1234567-1234-1234-1234-123456789abc",
        )) assertNull(part, UserPage.requested("read $page/$part"))
        for (suffix in listOf("my.name@example.org", "电话 13812345678", "我的密码是abcd",
            "Bearer abcdefghijklm", "sk-abcdefghijklmnopqrst", "password=abcd", "验证码 1234",
            "a1234567-1234-1234-1234-123456789abc", "4000 1111 2222 3333",
        )) assertNull(suffix, UserPage.requested("打开 $page，$suffix"))
    }
}
