package com.lightchat.app.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRedactionTest {
    @Test
    fun credentialBearingHeadersAreOmittedFromExports() {
        val exported = BackupRedaction.exportableHeaders(
            linkedMapOf(
                "Authorization" to "Bearer sk-secret",
                "Proxy-Authorization" to "Basic abc",
                "Cookie" to "session=abc",
                "X-Api-Key" to "key",
                "x-auth-token" to "token",
                "X-Goog-Api-Key" to "google-key",
                "X-Client-Secret" to "secret",
                "X-Request-Signature" to "sig",
                "X-Routing-Region" to "eu-west-1",
                "X-Client-Version" to "1.0",
                "anthropic-version" to "2023-06-01",
            ),
        )

        assertEquals(
            linkedMapOf(
                "X-Routing-Region" to "eu-west-1",
                "X-Client-Version" to "1.0",
                "anthropic-version" to "2023-06-01",
            ),
            exported,
        )
    }

    @Test
    fun headerNamesAreMatchedCaseInsensitivelyAndTrimmed() {
        assertTrue(BackupRedaction.isSensitiveHeader("  AUTHORIZATION "))
        assertTrue(BackupRedaction.isSensitiveHeader("x-api-key"))
        assertFalse(BackupRedaction.isSensitiveHeader("x-routing-region"))
    }

    @Test fun unknownHeadersAndUnexpectedValuesArePrivateByDefault() {
        val headers = mapOf("X-Api_Key" to "marker", "X-Subscription-Key" to "marker",
            "X-Client-Version" to "marker", "X-Routing-Region" to "marker", "Acme" to "marker",
            "Anthropic-Version" to "2023-06-01")
        assertEquals(mapOf("Anthropic-Version" to "2023-06-01"), BackupRedaction.exportableHeaders(headers))
    }
}
