package com.lightchat.app.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolFallbackPolicyTest {
    private fun allowed(
        code: Int? = 400,
        detail: String? = "The tools parameter is not supported",
        required: Boolean = false,
        emitted: Boolean = false,
        tried: Boolean = false,
        stopped: Boolean = false,
        hasTools: Boolean = true,
        invalidRequest: Boolean = true,
        interrupted: Boolean = false,
    ): Boolean = ToolFallbackPolicy.allows(
        hasTools = hasTools,
        required = required,
        attempted = tried,
        stopped = stopped,
        producedOutput = emitted,
        invalidRequest = invalidRequest,
        httpCode = code,
        detail = detail,
        interrupted = interrupted,
    )

    @Test fun allowsExplicitParameterRejectionOnce() {
        assertTrue(allowed())
        assertTrue(allowed(code = 422, detail = "Unknown field: 'tools'"))
        assertTrue(allowed(detail = "This model does not support tools"))
        assertTrue(allowed(detail = "Parameter 'tools' is not supported."))
        assertFalse(allowed(tried = true))
    }

    @Test fun refusesTransportAuthAndRateLimitRetriesEvenIfDetailMentionsTools() {
        for (code in listOf(null, 401, 403, 429, 500, 503)) {
            assertFalse(allowed(code = code))
        }
        assertFalse(allowed(invalidRequest = false))
    }

    @Test fun refusesUnrelatedInvalidRequestsAndInvalidToolSchema() {
        assertFalse(allowed(detail = "Invalid request"))
        assertFalse(allowed(detail = "Invalid tools schema"))
        assertFalse(allowed(detail = "tools[0].function.name is invalid"))
        assertFalse(allowed(detail = "Unsupported parameter: temperature; tools are enabled."))
        assertFalse(allowed(detail = "The input contains unsupported characters in tools"))
    }

    @Test fun refusesEvenExplicitParameterRejectionAfterTypedInterruption() {
        assertFalse(allowed(interrupted = true))
    }

    @Test fun refusesRetryAfterAnyOutputOrIfSearchIsRequired() {
        assertFalse(allowed(required = true))
        assertFalse(allowed(emitted = true))
        assertFalse(allowed(stopped = true))
        assertFalse(allowed(hasTools = false))
    }
}
