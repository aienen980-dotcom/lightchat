package com.lightchat.app.network

import java.io.IOException
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class BoundedModelResponseTest {
    @Test fun acceptsSmallUnknownLengthJson() {
        val body = Buffer().writeUtf8("{}").asResponseBody()
        assertEquals("{}", body.readBoundedModelJson())
    }

    @Test fun oversizedUnknownAndDeclaredBodiesAreRejectedBeforeParsing() {
        for (length in listOf(-1L, MAX_MODEL_JSON_BYTES + 1)) {
            val body = Buffer().write(ByteArray(MAX_MODEL_JSON_BYTES.toInt() + 1)).asResponseBody(null, length)
            assertThrows(IOException::class.java) { body.readBoundedModelJson() }
        }
    }
}
