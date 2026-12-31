package com.lightchat.app.domain

import com.lightchat.app.data.document.DocumentKind
import com.lightchat.app.model.Attachment
import java.io.File

/**
 * Per-message attachment accounting used by the pre-usage context estimate.
 *
 * [attachmentMessageIds] records every message that has at least one stored
 * attachment row, even when its extracted document file is unavailable. That
 * lets [ChatUsageMath.estimateContextTokens] avoid falling back to charging an
 * unknown attachment as an image when the metadata was actually seen.
 */
data class AttachmentContextMetrics(
    val attachmentMessageIds: Set<String> = emptySet(),
    val imageCountByMessageId: Map<String, Int> = emptyMap(),
    val documentCountByMessageId: Map<String, Int> = emptyMap(),
    val documentTokenEstimatesByMessageId: Map<String, List<Int>> = emptyMap(),
) {
    fun merge(other: AttachmentContextMetrics): AttachmentContextMetrics {
        if (other.attachmentMessageIds.isEmpty() && other.imageCountByMessageId.isEmpty() &&
            other.documentCountByMessageId.isEmpty() && other.documentTokenEstimatesByMessageId.isEmpty()
        ) {
            return this
        }
        if (attachmentMessageIds.isEmpty() && imageCountByMessageId.isEmpty() &&
            documentCountByMessageId.isEmpty() && documentTokenEstimatesByMessageId.isEmpty()
        ) {
            return other
        }
        val images = HashMap(imageCountByMessageId)
        for ((id, count) in other.imageCountByMessageId) {
            images[id] = (images[id] ?: 0) + count
        }
        val docCounts = HashMap(documentCountByMessageId)
        for ((id, count) in other.documentCountByMessageId) {
            docCounts[id] = (docCounts[id] ?: 0) + count
        }
        val docEstimates = HashMap<String, MutableList<Int>>()
        for ((id, values) in documentTokenEstimatesByMessageId) {
            docEstimates[id] = values.toMutableList()
        }
        for ((id, values) in other.documentTokenEstimatesByMessageId) {
            docEstimates.getOrPut(id) { ArrayList() }.addAll(values)
        }
        return AttachmentContextMetrics(
            attachmentMessageIds = attachmentMessageIds + other.attachmentMessageIds,
            imageCountByMessageId = images,
            documentCountByMessageId = docCounts,
            documentTokenEstimatesByMessageId = docEstimates,
        )
    }

    companion object {
        val Empty = AttachmentContextMetrics()

        /**
         * Builds metrics from stored attachment rows. Document tokens reuse the
         * same UTF-8 byte heuristic (`bytes / 3`, rounded up) as the request
         * budget's first pass, without reading the document into memory.
         */
        fun from(rows: List<Attachment>): AttachmentContextMetrics {
            if (rows.isEmpty()) return Empty
            val messageIds = HashSet<String>()
            val images = HashMap<String, Int>()
            val docCounts = HashMap<String, Int>()
            val docEstimates = HashMap<String, MutableList<Int>>()
            for (row in rows) {
                if (row.messageId.isBlank()) continue
                messageIds.add(row.messageId)
                if (DocumentKind.fromMimeType(row.mimeType) != null) {
                    val length = try {
                        File(row.localPath).length()
                    } catch (_: SecurityException) {
                        0L
                    }
                    if (length > 0L) {
                        val estimate = ((length + 2L) / 3L)
                            .coerceAtMost(Int.MAX_VALUE.toLong())
                            .toInt()
                        docCounts[row.messageId] = (docCounts[row.messageId] ?: 0) + 1
                        docEstimates.getOrPut(row.messageId) { ArrayList() }.add(estimate)
                    }
                } else {
                    images[row.messageId] = (images[row.messageId] ?: 0) + 1
                }
            }
            return AttachmentContextMetrics(
                attachmentMessageIds = messageIds,
                imageCountByMessageId = images,
                documentCountByMessageId = docCounts,
                documentTokenEstimatesByMessageId = docEstimates,
            )
        }
    }
}
