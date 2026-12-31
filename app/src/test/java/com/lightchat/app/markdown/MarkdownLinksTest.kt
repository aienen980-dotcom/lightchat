package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkdownLinksTest {

    @Test
    fun acceptsPlainHttpAndHttpsUrls() {
        assertEquals("https://example.com", MarkdownLinks.normalizeHttpUrl("https://example.com"))
        assertEquals("http://example.com", MarkdownLinks.normalizeHttpUrl("http://example.com"))
        assertEquals(
            "https://example.com/path?x=1&y=2#frag",
            MarkdownLinks.normalizeHttpUrl("https://example.com/path?x=1&y=2#frag"),
        )
        assertEquals("https://localhost:8080/x", MarkdownLinks.normalizeHttpUrl("https://localhost:8080/x"))
        assertEquals("http://127.0.0.1:8080/x", MarkdownLinks.normalizeHttpUrl("http://127.0.0.1:8080/x"))
        assertEquals("https://e.com?", MarkdownLinks.normalizeHttpUrl("https://e.com?"))
        assertEquals("https://e.com#", MarkdownLinks.normalizeHttpUrl("https://e.com#"))
    }

    @Test
    fun acceptsUnicodeHosts() {
        assertEquals(
            "https://例子.测试/path",
            MarkdownLinks.normalizeHttpUrl("https://例子.测试/path"),
        )
    }

    @Test
    fun lowercasesOnlyTheScheme() {
        assertEquals(
            "https://Example.COM/Path?Q=A",
            MarkdownLinks.normalizeHttpUrl("HTTPS://Example.COM/Path?Q=A"),
        )
        assertEquals("http://E.com", MarkdownLinks.normalizeHttpUrl("HtTp://E.com"))
    }

    @Test
    fun trimsSurroundingWhitespaceAndAngleBrackets() {
        assertEquals("https://e.com/a", MarkdownLinks.normalizeHttpUrl("  https://e.com/a  "))
        assertEquals("https://e.com/a", MarkdownLinks.normalizeHttpUrl("<https://e.com/a>"))
        assertEquals("https://e.com/a", MarkdownLinks.normalizeHttpUrl(" < https://e.com/a > "))
    }

    @Test
    fun rejectsNullBlankAndNonHttpSchemes() {
        assertNull(MarkdownLinks.normalizeHttpUrl(null))
        assertNull(MarkdownLinks.normalizeHttpUrl(""))
        assertNull(MarkdownLinks.normalizeHttpUrl("   "))
        assertNull(MarkdownLinks.normalizeHttpUrl("<>"))
        assertNull(MarkdownLinks.normalizeHttpUrl("javascript:alert(1)"))
        assertNull(MarkdownLinks.normalizeHttpUrl("JaVaScRiPt:alert(1)"))
        assertNull(MarkdownLinks.normalizeHttpUrl("data:text/html;base64,PHNjcmlwdD4="))
        assertNull(MarkdownLinks.normalizeHttpUrl("file:///etc/passwd"))
        assertNull(MarkdownLinks.normalizeHttpUrl("ftp://e.com/file"))
        assertNull(MarkdownLinks.normalizeHttpUrl("mailto:user@example.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("vbscript:msgbox(1)"))
        assertNull(MarkdownLinks.normalizeHttpUrl("content://com.lightchat.app/x"))
        assertNull(MarkdownLinks.normalizeHttpUrl("//example.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("/relative/path"))
        assertNull(MarkdownLinks.normalizeHttpUrl("example.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https:/example.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https:example.com"))
    }

    @Test
    fun rejectsWhitespaceAndControlCharactersAnywhere() {
        assertNull(MarkdownLinks.normalizeHttpUrl("https://exa mple.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com/a b"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com/a\tb"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com/a\nb"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com/a\u0000b"))
        assertNull(MarkdownLinks.normalizeHttpUrl(" https://e.com/\u0007"))
    }

    @Test
    fun rejectsMissingOrMalformedHost() {
        assertNull(MarkdownLinks.normalizeHttpUrl("https://"))
        assertNull(MarkdownLinks.normalizeHttpUrl("http://"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https:///path"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://?x=1"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://#frag"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://:8080"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://."))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://..."))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://-.-"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://@e.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://user:pass@e.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com@evil.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com\\@evil.com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com\\path"))
    }

    @Test
    fun allowsAtSignOutsideAuthority() {
        assertEquals(
            "https://e.com/u@x",
            MarkdownLinks.normalizeHttpUrl("https://e.com/u@x"),
        )
        assertEquals(
            "https://e.com/?a=b@c",
            MarkdownLinks.normalizeHttpUrl("https://e.com/?a=b@c"),
        )
    }

    @Test
    fun validatesPorts() {
        assertEquals("https://e.com:1", MarkdownLinks.normalizeHttpUrl("https://e.com:1"))
        assertEquals("https://e.com:80", MarkdownLinks.normalizeHttpUrl("https://e.com:80"))
        assertEquals("https://e.com:443/x", MarkdownLinks.normalizeHttpUrl("https://e.com:443/x"))
        assertEquals("https://e.com:65535", MarkdownLinks.normalizeHttpUrl("https://e.com:65535"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:0"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:65536"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:99999"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:123456"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:abc"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:-1"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com:80:90"))
    }

    @Test
    fun validatesBracketedIpv6Hosts() {
        assertEquals("https://[::1]/", MarkdownLinks.normalizeHttpUrl("https://[::1]/"))
        assertEquals(
            "https://[2001:db8::1]:8443/x",
            MarkdownLinks.normalizeHttpUrl("https://[2001:db8::1]:8443/x"),
        )
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]x"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]x:80"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[]"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::]"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]:"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]:0"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]:70000"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://[::1]:abc"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com[1]"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e[1].com"))
        assertNull(MarkdownLinks.normalizeHttpUrl("https://e.com]"))
    }

    @Test
    fun enforcesMaximumUrlLength() {
        val prefix = "https://e.com/"
        val atLimit = prefix + "a".repeat(2048 - prefix.length)
        assertEquals(2048, atLimit.length)
        assertEquals(atLimit, MarkdownLinks.normalizeHttpUrl(atLimit))

        val tooLong = prefix + "a".repeat(2049 - prefix.length)
        assertEquals(2049, tooLong.length)
        assertNull(MarkdownLinks.normalizeHttpUrl(tooLong))
    }

    @Test
    fun preservesEncodedAndSpecialPathCharacters() {
        val url = "https://e.com/a%20b?q=%D0%BF&r=1+2#s"
        assertEquals(url, MarkdownLinks.normalizeHttpUrl(url))
        assertEquals("https://e.com/(x)", MarkdownLinks.normalizeHttpUrl("https://e.com/(x)"))
    }
}
