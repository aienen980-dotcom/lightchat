package com.lightchat.app.model

/**
 * Per-conversation requested reasoning effort.
 *
 * [AUTO] leaves the request untouched so providers that do not expose a
 * reasoning control keep their existing behavior. The other values are
 * mapped to each protocol's native parameter by the network client.
 */
enum class ThinkingLevel(
    val label: String,
    val openAiValue: String?,
    val anthropicValue: String?,
    val geminiLevel: String?,
    val geminiBudget: Int?,
) {
    AUTO("Default", null, null, null, null),
    LOW("Low", "low", "low", "low", 1024),
    MEDIUM("Medium", "medium", "medium", "medium", 8192),
    HIGH("High", "high", "high", "high", 16384),
    POWER("Power", "xhigh", "max", "high", 24576),
    ;

    val requested: Boolean get() = this != AUTO

    companion object {
        fun fromStoredName(value: String?): ThinkingLevel =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}
