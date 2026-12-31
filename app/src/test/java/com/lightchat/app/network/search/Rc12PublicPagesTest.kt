package com.lightchat.app.network.search

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class Rc12PublicPagesTest {
    @Test fun onlyAcceptPublicHttpsDocuments() {
        val req = PublicPages.request("https://example.org/article/12?utm_campaign=preview")!!
        assertEquals("https://example.org/article/12", req.url.toString())
        assertNull(req.header("Cookie"))
        assertNull(req.header("Referer"))
        for (raw in listOf("file:///etc/file", "http://example.com/", "https://localhost/",
            "https://127.1", "https://[::1]/", "https://169.254.169.254/", "https://10.0.0.1/",
            "https://printer.local", "https://private.internal", "https://user:pass@example.org",
            "https://example.org/download", "https://example.org/logout", "https://example.org/q?token=abc",
            "https://example.org:9443/", "https://example.org/file.pdf", "https://example.org/item?q=abc")) {
            assertNull(raw,PublicPages.request(raw))
        }
        assertFalse(PublicPages.client.followRedirects)
        assertFalse(PublicPages.client.followSslRedirects)
        assertTrue(PublicPages.client.interceptors.isEmpty())
    }

    @Test fun rejectsMixedDnsBeforeConnection() {
        val valid = InetAddress.getByName("8.8.8.8")
        assertTrue(PublicPages.publicAddress(valid))
        for (raw in listOf("0.0.0.0","10.0.0.7","127.0.0.1","100.64.0.1","169.254.169.254","172.28.0.1",
            "192.168.0.1","198.18.10.1","224.0.0.1","::1","fe80::1","fd00::1","2001:db8::1","2002:7f00:1::1")) {
            val unsafe = InetAddress.getByName(raw)
            assertFalse(raw,PublicPages.publicAddress(unsafe))
            val dns = PublicPages.publicDns(object : Dns {
                override fun lookup(hostname: String) = listOf(valid,unsafe)
            })
            assertThrows(UnknownHostException::class.java) { dns.lookup("example.org") }
        }
    }

    private val article = "<article><script>malicious()</script><p>" +
        "LightChat 7.3 details from an original article. ".repeat(25) + "</p><p hidden>concealed</p></article>"

    private fun read(html: String, mime: String = "text/html", code: Int = 200, file: Boolean = false): String? {
        val res = Response.Builder().request(PublicPages.request("https://example.org/story")!!)
            .protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .apply { if (file) header("Content-Disposition","attachment") }
            .body(html.toResponseBody(mime.toMediaType())).build()
        return res.use { PublicPages.extract(it, "LightChat 7.3") }
    }

    @Test fun extractsOnlyVisiblePageText() {
        val result = read("<nav>menu</nav>$article<footer>contact</footer>")!!
        assertTrue(result.contains("7.3"))
        assertTrue(result.length <= 700)
        assertTrue(listOf("malicious","menu","contact","concealed").none { it in result })
        assertNull(read("<meta name=robots content=nosnippet>$article"))
        assertNull(read("Unrelated site with no facts about the topic".repeat(5)))
    }

    @Test fun invalidDocumentsDoNotProduceEvidence() {
        assertNull(read(article,"application/octet-stream"))
        assertNull(read(article,code=302))
        assertNull(read(article,file=true))
        assertNull(read(article + "x".repeat(400_000)))
    }

    @Test fun privilegedEndpointsCannotBeSuppliedAsSearxAddresses() {
        assertEquals("https://search.example.org/search", SearchEndpoint.aggregateEndpoint("https://search.example.org/search"))
        for (raw in listOf("https://user:pwd@search.org/search","https://example.org/search?key=foo",
            "https://example.org/secret/search","https://127.0.0.1/search","http://search.example.org/search")) {
            assertNull(SearchEndpoint.aggregateEndpoint(raw))
        }
    }
}
