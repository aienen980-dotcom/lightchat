package com.lightchat.app.data.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GcmPayloadCodecTest {

    private fun bytes(count: Int, start: Int = 1): ByteArray = ByteArray(count) { (start + it).toByte() }

    @Test
    fun `encode packs the iv followed by the ciphertext as base64`() {
        val iv = bytes(12, start = 10)
        val ciphertext = bytes(32, start = 100)
        val encoded = GcmPayloadCodec.encode(iv, ciphertext)

        val raw = Base64.getDecoder().decode(encoded)
        assertEquals(12 + 32, raw.size)
        assertArrayEquals(iv, raw.copyOfRange(0, 12))
        assertArrayEquals(ciphertext, raw.copyOfRange(12, raw.size))
        assertFalse(encoded.contains('\n'))
        assertFalse(encoded.contains('\r'))
    }

    @Test
    fun `decode returns the original iv and ciphertext`() {
        val iv = bytes(12, start = 7)
        val ciphertext = bytes(40, start = 90)
        val decoded = GcmPayloadCodec.decode(GcmPayloadCodec.encode(iv, ciphertext))
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertext, decoded.ciphertext)
        assertEquals(GcmPayload(iv, ciphertext), decoded)
    }

    @Test
    fun `decode accepts the shortest valid payload`() {
        val iv = bytes(12)
        val tagOnly = bytes(16)
        val decoded = GcmPayloadCodec.decode(GcmPayloadCodec.encode(iv, tagOnly))
        assertEquals(12, decoded.iv.size)
        assertEquals(16, decoded.ciphertext.size)
    }

    @Test
    fun `payload equality compares content`() {
        assertEquals(GcmPayload(bytes(12), bytes(32)), GcmPayload(bytes(12), bytes(32)))
        assertNotEquals(GcmPayload(bytes(12), bytes(32)), GcmPayload(bytes(12), bytes(32, start = 2)))
        assertNotEquals(GcmPayload(bytes(12), bytes(32)), GcmPayload(bytes(12, start = 2), bytes(32)))
    }

    @Test
    fun `encode rejects an iv that is not 12 bytes`() {
        assertThrows(IllegalArgumentException::class.java) {
            GcmPayloadCodec.encode(ByteArray(11), bytes(32))
        }
        assertThrows(IllegalArgumentException::class.java) {
            GcmPayloadCodec.encode(ByteArray(13), bytes(32))
        }
    }

    @Test
    fun `encode rejects ciphertext without a full authentication tag`() {
        assertThrows(IllegalArgumentException::class.java) {
            GcmPayloadCodec.encode(bytes(12), ByteArray(15))
        }
    }

    @Test
    fun `payload constructor validates its parts`() {
        assertThrows(IllegalArgumentException::class.java) { GcmPayload(ByteArray(11), bytes(16)) }
        assertThrows(IllegalArgumentException::class.java) { GcmPayload(bytes(12), ByteArray(15)) }
    }

    @Test
    fun `decode rejects blank payloads`() {
        assertThrows(MalformedSecretPayloadException::class.java) { GcmPayloadCodec.decode("") }
        assertThrows(MalformedSecretPayloadException::class.java) { GcmPayloadCodec.decode("   ") }
    }

    @Test
    fun `decode rejects invalid base64`() {
        assertThrows(MalformedSecretPayloadException::class.java) {
            GcmPayloadCodec.decode("***not-base64***")
        }
    }

    @Test
    fun `decode rejects payloads shorter than iv plus tag`() {
        val tooShort = Base64.getEncoder().encodeToString(bytes(27))
        assertThrows(MalformedSecretPayloadException::class.java) {
            GcmPayloadCodec.decode(tooShort)
        }
    }

    @Test
    fun `malformed payload is a secret cipher exception with a safe message`() {
        val error = assertThrows(SecretCipherException::class.java) {
            GcmPayloadCodec.decode("@@@@")
        }
        assertTrue(error is SecretDecryptionException)
        assertTrue(error is MalformedSecretPayloadException)
        assertFalse(error.message.isNullOrBlank())
    }

    @Test
    fun `payload toString reports sizes without printing bytes`() {
        val payload = GcmPayload(bytes(12), bytes(32))
        val text = payload.toString()
        assertTrue(text.contains("12"))
        assertTrue(text.contains("32"))
        assertFalse(text.contains(Base64.getEncoder().encodeToString(payload.ciphertext)))
    }
}
