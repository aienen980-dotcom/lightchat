package com.lightchat.app.data

import com.lightchat.app.data.document.DocumentError
import com.lightchat.app.data.document.DocumentKind
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/** Fixed limits for attachments. Shared by the store, ViewModel and UI. */
object AttachmentLimits {
    const val MAX_PENDING_IMAGES = 4
    const val MAX_INPUT_BYTES = 25L * 1024L * 1024L
    const val MAX_STORED_BYTES = 5L * 1024L * 1024L
    const val MAX_DIMENSION = 2048
    const val JPEG_QUALITY = 85
    const val ATTACHMENTS_DIR = "attachments"
    const val STORED_MIME_TYPE = "image/jpeg"
}

enum class AttachmentError {
    TOO_MANY,
    UNSUPPORTED_TYPE,
    INPUT_TOO_LARGE,
    OUTPUT_TOO_LARGE,
    CORRUPT_IMAGE,
    MISSING_FILE,
    DOCUMENT_UNSUPPORTED,
    DOCUMENT_EMPTY,
    CORRUPT_DOCUMENT,
    IO_FAILURE,
}

enum class AttachmentKind {
    IMAGE,
    DOCUMENT,
}

/** What a picked URI contains, decided before importing any bytes. */
data class AttachmentCandidate(
    val kind: AttachmentKind,
    val mimeType: String,
    val documentKind: DocumentKind? = null,
    val displayName: String?,
)

class AttachmentException(
    val error: AttachmentError,
    message: String = error.name,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Pure processing rules for image attachment import. Kept free of Android
 * framework types so they can be unit tested on a plain JVM.
 */
object AttachmentPolicy {
    private const val COPY_BUFFER_SIZE = 16 * 1024
    private val EXCLUDED_MIME_TYPES = setOf("image/svg+xml")

    /** Rotation and mirror needed to display an EXIF orientation upright. */
    data class OrientationTransform(
        val rotationDegrees: Int = 0,
        val flipHorizontal: Boolean = false,
        val flipVertical: Boolean = false,
    ) {
        val isIdentity: Boolean
            get() = rotationDegrees == 0 && !flipHorizontal && !flipVertical
    }

    /** Maps EXIF orientation values (1..8) to a rotation and possible mirror flip. */
    fun orientationTransform(orientation: Int): OrientationTransform = when (orientation) {
        EXIF_FLIP_HORIZONTAL -> OrientationTransform(flipHorizontal = true)
        EXIF_ROTATE_180 -> OrientationTransform(rotationDegrees = 180)
        EXIF_FLIP_VERTICAL -> OrientationTransform(flipVertical = true)
        EXIF_TRANSPOSE -> OrientationTransform(rotationDegrees = 90, flipHorizontal = true)
        EXIF_ROTATE_90 -> OrientationTransform(rotationDegrees = 90)
        EXIF_TRANSVERSE -> OrientationTransform(rotationDegrees = 270, flipHorizontal = true)
        EXIF_ROTATE_270 -> OrientationTransform(rotationDegrees = 270)
        else -> OrientationTransform()
    }

    private const val EXIF_FLIP_HORIZONTAL = 2
    private const val EXIF_ROTATE_180 = 3
    private const val EXIF_FLIP_VERTICAL = 4
    private const val EXIF_TRANSPOSE = 5
    private const val EXIF_ROTATE_90 = 6
    private const val EXIF_TRANSVERSE = 7
    private const val EXIF_ROTATE_270 = 8

    /** Returns the normalized MIME type when it is an accepted image type, else null. */
    fun normalizeMimeType(raw: String?): String? {
        val normalized = raw
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?: return null
        if (!normalized.startsWith("image/")) return null
        if (normalized.length <= "image/".length) return null
        if (normalized in EXCLUDED_MIME_TYPES) return null
        return normalized
    }

    fun isSupportedMimeType(raw: String?): Boolean = normalizeMimeType(raw) != null

    /**
     * Power-of-two sample size for BitmapFactory such that the decoded longest
     * side stays at or above [maxDimension]; an exact final scale then brings
     * the bitmap down to the limit without ever upscaling.
     */
    fun computeInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        if (maxDimension <= 0 || width <= 0 || height <= 0) return 1
        val longest = maxOf(width, height)
        var sample = 1
        while (longest / (sample * 2) >= maxDimension) sample *= 2
        return sample
    }

    /** Fits a bitmap of the given size inside a square of [maxDimension] without upscaling. */
    fun fitWithin(width: Int, height: Int, maxDimension: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || maxDimension <= 0) return null
        val longest = maxOf(width, height)
        if (longest <= maxDimension) return width to height
        val scale = maxDimension.toDouble() / longest.toDouble()
        val targetWidth = (width * scale).roundToInt().coerceIn(1, maxDimension)
        val targetHeight = (height * scale).roundToInt().coerceIn(1, maxDimension)
        return targetWidth to targetHeight
    }

    /** Derives a safe display name from a provider-supplied display name or URI tail. */
    fun displayNameFrom(raw: String?): String = sanitizeDisplayName(raw, "image.jpg")

    /**
     * Copies [input] to [output] while enforcing [maxBytes]. Exceeding the cap
     * throws [AttachmentError.INPUT_TOO_LARGE] and stops reading immediately.
     */
    @Throws(IOException::class)
    fun copyCapped(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw AttachmentException(AttachmentError.INPUT_TOO_LARGE)
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }
}

private const val MAX_DISPLAY_NAME_LENGTH = 120

private fun sanitizeDisplayName(raw: String?, fallback: String): String {
    val base = raw.orEmpty()
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filter { it.code >= 0x20 && it.code != 0x7f }
        .trim()
    val clipped = if (base.length > MAX_DISPLAY_NAME_LENGTH) base.take(MAX_DISPLAY_NAME_LENGTH) else base
    return clipped.ifBlank { fallback }
}

/**
 * Pure rules for text/document attachments. PDF is recognized so the UI can
 * explain that it is not extractable yet, instead of calling it unsupported.
 */
object DocumentAttachmentPolicy {
    fun isExtractable(kind: DocumentKind): Boolean = true

    fun canonicalMimeType(kind: DocumentKind): String = kind.mimeType

    fun displayNameFrom(raw: String?, kind: DocumentKind): String {
        val fallback = when (kind) {
            DocumentKind.TXT -> "document.txt"
            DocumentKind.MARKDOWN -> "document.md"
            DocumentKind.DOCX -> "document.docx"
            DocumentKind.PDF -> "document.pdf"
        }
        return sanitizeDisplayName(raw, fallback)
    }

    fun attachmentError(error: DocumentError): AttachmentError = when (error) {
        DocumentError.UNSUPPORTED_TYPE -> AttachmentError.DOCUMENT_UNSUPPORTED
        DocumentError.TOO_LARGE -> AttachmentError.INPUT_TOO_LARGE
        DocumentError.EMPTY, DocumentError.SCANNED_NO_TEXT -> AttachmentError.DOCUMENT_EMPTY
        DocumentError.ENCRYPTED, DocumentError.CORRUPT, DocumentError.IO_FAILURE ->
            AttachmentError.CORRUPT_DOCUMENT
    }
}
