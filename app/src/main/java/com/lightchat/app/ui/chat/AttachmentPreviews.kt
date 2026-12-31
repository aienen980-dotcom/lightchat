package com.lightchat.app.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lightchat.app.data.AttachmentLimits
import com.lightchat.app.data.AttachmentStore
import kotlinx.coroutines.Dispatchers

/** One decoder across message rows, composer and activity recreation. */
internal object AttachmentPreviews {
    val worker = Dispatchers.IO.limitedParallelism(1)

    /** Reads the orientation-correct private copy. A null target is reserved
     * for one enlarged viewer. No original URI or remote fetch is needed. */
    fun decode(store: AttachmentStore, path: String, thumbnailPx: Int?): Bitmap? {
        return try {
            val file = store.previewFile(path) ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            val limit = AttachmentLimits.MAX_DIMENSION
            if (bounds.outWidth !in 1..limit || bounds.outHeight !in 1..limit ||
                bounds.outMimeType != AttachmentLimits.STORED_MIME_TYPE) return null
            val sample = if (thumbnailPx == null) {
                if (maxOf(bounds.outWidth, bounds.outHeight) > 1536) 2 else 1
            } else PendingThumbnailPolicy.sampleSize(bounds.outWidth, bounds.outHeight, thumbnailPx)
                ?: return null
            val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }) ?: return null
            val valid = if (thumbnailPx == null) {
                bitmap.width in 1..1536 && bitmap.height in 1..1536 &&
                    bitmap.allocationByteCount in 1..(1536 * 1536 * 4)
            } else PendingThumbnailPolicy.acceptsDecoded(bitmap.width, bitmap.height, bitmap.allocationByteCount)
            if (valid) bitmap else {
                bitmap.recycle()
                null
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}
