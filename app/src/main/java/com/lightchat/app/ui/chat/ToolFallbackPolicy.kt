package com.lightchat.app.ui.chat

/**
 * Fail closed: a transport failure or an ambiguous 4xx response is not permission
 * to duplicate a possibly billable request. Only an explicit rejection of the
 * tools feature/parameter on an otherwise empty round permits a single retry.
 */
internal object ToolFallbackPolicy {
    private val explicitRejections = listOf(
        Regex("""\b(?:unknown|unrecognized|unsupported|unexpected)\s+(?:request\s+)?(?:parameter|field|argument)\s*[:=]?\s*["'`]?tools["'`]?(?=\s|[.,;:]|$)""", RegexOption.IGNORE_CASE),
        Regex("""["'`]?\btools["'`]?(?:\s+(?:parameter|field|argument))?\s+(?:is|are)\s+(?:not supported|unsupported|not recognized|not allowed)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:does not|doesn't|do not)\s+support\s+(?:the\s+)?tools(?:\s+parameter)?(?=\s|[.,;:]|$)""", RegexOption.IGNORE_CASE),
    )

    fun allows(
        hasTools: Boolean,
        required: Boolean,
        attempted: Boolean,
        stopped: Boolean,
        producedOutput: Boolean,
        invalidRequest: Boolean,
        httpCode: Int?,
        detail: String?,
        interrupted: Boolean = false,
    ): Boolean =
        hasTools && !required && !attempted && !stopped && !producedOutput && !interrupted &&
            invalidRequest && (httpCode == 400 || httpCode == 422) &&
            detail != null && explicitRejections.any { it.containsMatchIn(detail) }
}
