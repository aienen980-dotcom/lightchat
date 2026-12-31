package com.lightchat.app.network.search

import com.lightchat.app.model.SearchAdapter
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchEndpointTest {

    private fun reject(
        raw: String,
        allowInsecureHttp: Boolean = false,
        messagePart: String,
    ): IllegalArgumentException {
        val error = assertThrows(IllegalArgumentException::class.java) {
            SearchEndpoint.normalize(raw, allowInsecureHttp)
        }
        assertTrue(
            "Expected message containing '$messagePart' but was '${error.message}'",
            error.message.orEmpty().contains(messagePart),
        )
        return error
    }

    @Test
    fun httpsEndpointIsNormalizedAndTrimmed() {
        assertEquals(
            "https://api.example.com/search",
            SearchEndpoint.normalize("https://api.example.com/search", false),
        )
        assertEquals(
            "https://api.example.com/search",
            SearchEndpoint.normalize("  https://api.example.com/search  ", false),
        )
        assertEquals(
            "https://api.example.com/",
            SearchEndpoint.normalize("https://api.example.com", false),
        )
        assertEquals(
            "https://api.example.com/search?q=x&lang=en",
            SearchEndpoint.normalize("HTTPS://API.EXAMPLE.COM/search?q=x&lang=en", false),
        )
        // Default ports and dot segments are canonicalized by HttpUrl.
        assertEquals(
            "https://example.com/search",
            SearchEndpoint.normalize("https://example.com:443/a/../search", false),
        )
    }

    @Test
    fun blankEndpointIsRejected() {
        reject("", messagePart = "required")
        reject("   \t\n ", messagePart = "required")
    }

    @Test
    fun spacesAndControlCharactersAreRejected() {
        reject("https://example.com/a b", messagePart = "spaces or control characters")
        reject("https://example.com/\tsearch", messagePart = "spaces or control characters")
        reject("https://example.com/search\u0000", messagePart = "spaces or control characters")
        reject("https://example.com/search\u007F", messagePart = "spaces or control characters")
    }

    @Test
    fun invalidSchemesAndRelativeUrlsAreRejectedAsInvalid() {
        reject("ftp://example.com/search", messagePart = "valid URL")
        reject("javascript:alert(1)", messagePart = "valid URL")
        reject("file:///etc/passwd", messagePart = "valid URL")
        reject("//example.com/search", messagePart = "valid URL")
        reject("example.com/search", messagePart = "valid URL")
    }

    @Test
    fun embeddedCredentialsAreRejected() {
        reject("https://user:pass@example.com/search", messagePart = "embedded credentials")
        reject("https://user@example.com/search", messagePart = "embedded credentials")
        reject("https://:pass@example.com/search", messagePart = "embedded credentials")
    }

    @Test
    fun fragmentsAreRejected() {
        reject("https://example.com/search#section", messagePart = "fragment")
        reject("https://example.com/search#", messagePart = "fragment")
    }

    @Test
    fun lengthLimitIsCappedAt2048Characters() {
        val prefix = "https://example.com/"
        val atLimit = prefix + "a".repeat(2048 - prefix.length)
        assertEquals(2048, atLimit.length)
        assertEquals(atLimit, SearchEndpoint.normalize(atLimit, false))

        val tooLong = prefix + "a".repeat(2049 - prefix.length)
        assertEquals(2049, tooLong.length)
        reject(tooLong, messagePart = "too long")
    }

    @Test
    fun plainHttpRequiresExplicitPermission() {
        reject("http://example.com/search", allowInsecureHttp = false, messagePart = "explicit permission")
        reject("HTTP://example.com/search", allowInsecureHttp = false, messagePart = "explicit permission")

        assertEquals(
            "http://example.com/search",
            SearchEndpoint.normalize("http://example.com/search", allowInsecureHttp = true),
        )
        assertEquals(
            "http://127.0.0.1:8080/search?q=1",
            SearchEndpoint.normalize(" http://127.0.0.1:8080/search?q=1 ", allowInsecureHttp = true),
        )
    }

    @Test
    fun validOrNullReturnsNullForUnusableStoredValuesInsteadOfThrowing() {
        assertNotNull(SearchEndpoint.validOrNull("https://example.com/search", false))
        assertNull(SearchEndpoint.validOrNull("", false))
        assertNull(SearchEndpoint.validOrNull("ftp://example.com/search", false))
        assertNull(SearchEndpoint.validOrNull("https://user:pass@example.com/search", false))
        assertNull(SearchEndpoint.validOrNull("https://example.com/search#frag", false))
        assertNull(SearchEndpoint.validOrNull("https://example.com/" + "a".repeat(2100), false))

        assertNull(SearchEndpoint.validOrNull("http://example.com/search", false))
        val insecure = SearchEndpoint.validOrNull("http://example.com/search", true)
        assertNotNull(insecure)
        assertEquals("http://example.com/search", insecure.toString())
    }

    @Test
    fun validOrNullProducesHttpUrlWithNoFragment() {
        val parsed = SearchEndpoint.validOrNull("  https://example.com/search?q=kotlin  ", false)
        assertNotNull(parsed)
        val url: HttpUrl = parsed!!
        assertEquals("https", url.scheme)
        assertEquals("example.com", url.host)
        assertEquals("/search", url.encodedPath)
        assertEquals("kotlin", url.queryParameter("q"))
        assertNull(url.fragment)
        // The returned value round-trips through the normalizer unchanged.
        assertEquals(url.toString(), SearchEndpoint.normalize(url.toString(), false))
        assertEquals(url, url.toString().toHttpUrl())
    }

    @Test
    fun everyAdapterDefaultEndpointIsValidHttpsOrExplicitlyEmpty() {
        for (adapter in SearchAdapter.entries) {
            val endpoint = adapter.defaultEndpoint
            if (adapter == SearchAdapter.CUSTOM_JSON) {
                assertEquals("", endpoint)
                assertNull(SearchEndpoint.validOrNull(endpoint, false))
                assertThrows(IllegalArgumentException::class.java) {
                    SearchEndpoint.normalize(endpoint, false)
                }
                continue
            }
            assertTrue("${adapter.name} default must be HTTPS", endpoint.startsWith("https://"))
            assertEquals(
                "${adapter.name} default must already be normalized",
                endpoint,
                SearchEndpoint.normalize(endpoint, false),
            )
            assertNotNull("${adapter.name} default must resolve", SearchEndpoint.validOrNull(endpoint, false))
            // HTTPS defaults remain valid even without the insecure-HTTP opt-in.
            assertNotNull(SearchEndpoint.validOrNull(endpoint, false))
        }
    }
}
