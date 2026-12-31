package com.lightchat.app.ui.chat

internal enum class PresentationKind { ANSWER, REASONING }
internal enum class PresentationStage { BIND, DRAW }
internal data class PresentationEvidence(
    val streaming: Boolean, val holderCurrent: Boolean, val rowCurrent: Boolean,
    val hasContent: Boolean, val visible: Boolean,
)

/** Only real eligible visible bind/draw events can consume their independent slot. */
internal class FirstPresentationObservations {
    private val seen = LinkedHashMap<MessageHolderKey, Int>()
    private fun bit(kind: PresentationKind, stage: PresentationStage): Int =
        1 shl (kind.ordinal * PresentationStage.entries.size + stage.ordinal)

    fun reported(key: MessageHolderKey, kind: PresentationKind, stage: PresentationStage): Boolean =
        ((seen[key] ?: 0) and bit(kind, stage)) != 0

    fun record(
        key: MessageHolderKey, kind: PresentationKind, stage: PresentationStage, evidence: PresentationEvidence,
    ): Boolean {
        if (!evidence.streaming || !evidence.holderCurrent || !evidence.rowCurrent ||
            !evidence.hasContent || !evidence.visible || reported(key, kind, stage)) return false
        seen[key] = (seen[key] ?: 0) or bit(kind, stage)
        if (seen.size > 256) {
            val oldest = seen.entries.iterator()
            oldest.next()
            oldest.remove()
        }
        return true
    }

    fun clear() = seen.clear()
}
