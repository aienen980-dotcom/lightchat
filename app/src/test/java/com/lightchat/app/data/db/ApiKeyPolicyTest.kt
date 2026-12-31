package com.lightchat.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ApiKeyPolicyTest {

    private val encrypt: (String) -> String = { "enc:$it" }

    @Test
    fun `a new key replaces the existing ciphertext`() {
        assertEquals("enc:sk-new", ApiKeyPolicy.resolveCiphertext("old", "sk-new", false, encrypt))
        assertEquals("enc:sk-new", ApiKeyPolicy.resolveCiphertext(null, "sk-new", false, encrypt))
    }

    @Test
    fun `a new key wins over the clear flag`() {
        assertEquals("enc:sk-new", ApiKeyPolicy.resolveCiphertext("old", "sk-new", true, encrypt))
    }

    @Test
    fun `a non-null new key always replaces the stored ciphertext`() {
        assertEquals("enc:", ApiKeyPolicy.resolveCiphertext("old", "", false, encrypt))
        assertEquals("enc:   ", ApiKeyPolicy.resolveCiphertext("old", "   ", false, encrypt))
        assertEquals("enc:sk", ApiKeyPolicy.resolveCiphertext("old", "sk", false, encrypt))
    }

    @Test
    fun `clear removes the stored key when no new key is given`() {
        assertNull(ApiKeyPolicy.resolveCiphertext("old", null, true, encrypt))
        assertNull(ApiKeyPolicy.resolveCiphertext(null, null, true, encrypt))
    }

    @Test
    fun `null new key without clear keeps the existing ciphertext`() {
        assertEquals("old", ApiKeyPolicy.resolveCiphertext("old", null, false, encrypt))
    }

    @Test
    fun `a missing or blank existing key is normalised to null`() {
        assertNull(ApiKeyPolicy.resolveCiphertext(null, null, false, encrypt))
        assertNull(ApiKeyPolicy.resolveCiphertext("", null, false, encrypt))
        assertNull(ApiKeyPolicy.resolveCiphertext("   ", null, false, encrypt))
    }

    @Test
    fun `encrypt is invoked exactly for non-null new keys`() {
        var calls = 0
        val counting: (String) -> String = { value ->
            calls += 1
            "enc:$value"
        }
        ApiKeyPolicy.resolveCiphertext("old", null, false, counting)
        ApiKeyPolicy.resolveCiphertext("old", null, true, counting)
        assertEquals(0, calls)

        ApiKeyPolicy.resolveCiphertext("old", "sk", true, counting)
        ApiKeyPolicy.resolveCiphertext(null, "", false, counting)
        assertEquals(2, calls)
    }

    @Test
    fun `key text is encrypted without trimming`() {
        assertEquals(
            "enc: sk with spaces ",
            ApiKeyPolicy.resolveCiphertext(null, " sk with spaces ", false, encrypt),
        )
    }

    @Test
    fun `encryption failures propagate`() {
        val error = assertThrows(IllegalStateException::class.java) {
            ApiKeyPolicy.resolveCiphertext(null, "sk", false) { throw IllegalStateException("keystore down") }
        }
        assertEquals("keystore down", error.message)
    }
}
