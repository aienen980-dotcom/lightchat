package com.lightchat.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.lightchat.app.data.document.DocumentExtraction
import com.lightchat.app.data.document.DocumentKind
import com.lightchat.app.data.document.DocumentTextExtractor
import com.lightchat.app.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Turns a picked content URI into a private, re-encoded JPEG attachment.
 *
 * The imported file lives only under `filesDir/attachments/`; no original
 * bytes are persisted and no base64 payload ever reaches the database.
 */
class AttachmentStore(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val directory: File = File(appContext.filesDir, AttachmentLimits.ATTACHMENTS_DIR)

    /** Classifies [uri] without importing bytes. */
    suspend fun inspect(uri: Uri): AttachmentCandidate = withContext(Dispatchers.IO) {
        inspectInternal(uri)
    }

    /** Imports and re-encodes an image, or extracts and stores document text. */
    suspend fun import(uri: Uri): Attachment = withContext(Dispatchers.IO) {
        val candidate = inspectInternal(uri)
        when (candidate.kind) {
            AttachmentKind.IMAGE -> importImage(uri, candidate)
            AttachmentKind.DOCUMENT -> importDocument(uri, candidate)
        }
    }

    private fun inspectInternal(uri: Uri): AttachmentCandidate {
        val declaredType = try {
            resolver.getType(uri)
        } catch (e: SecurityException) {
            null
        } catch (e: IOException) {
            null
        }
        val rawName = queryDisplayName(uri)
        val imageMime = AttachmentPolicy.normalizeMimeType(declaredType)
        if (imageMime != null) {
            return AttachmentCandidate(AttachmentKind.IMAGE, imageMime, null, rawName)
        }
        val documentKind = DocumentKind.fromMimeType(declaredType)
            ?: DocumentKind.fromFileName(rawName)
        if (documentKind != null) {
            return AttachmentCandidate(
                kind = AttachmentKind.DOCUMENT,
                mimeType = DocumentAttachmentPolicy.canonicalMimeType(documentKind),
                documentKind = documentKind,
                displayName = rawName,
            )
        }
        throw AttachmentException(AttachmentError.UNSUPPORTED_TYPE)
    }

    private fun ensureDirectory() {
        if (!directory.exists() && !directory.mkdirs()) {
            throw AttachmentException(AttachmentError.IO_FAILURE)
        }
    }

    private fun importImage(uri: Uri, candidate: AttachmentCandidate): Attachment {
        ensureDirectory()
        val id = UUID.randomUUID().toString()
        val temp = File(directory, "$id.tmp")
        val target = File(directory, "$id.jpg")
        try {
            val total = copyToTemp(uri, temp)
            if (total <= 0L) throw AttachmentException(AttachmentError.CORRUPT_IMAGE)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw AttachmentException(AttachmentError.CORRUPT_IMAGE)
            }

            val sample = AttachmentPolicy.computeInSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                AttachmentLimits.MAX_DIMENSION,
            )
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = try {
                BitmapFactory.decodeFile(temp.absolutePath, decodeOptions)
            } catch (e: OutOfMemoryError) {
                throw AttachmentException(AttachmentError.CORRUPT_IMAGE)
            } ?: throw AttachmentException(AttachmentError.CORRUPT_IMAGE)

            val oriented = try {
                applyOrientation(decoded, temp.absolutePath)
            } catch (error: AttachmentException) {
                decoded.recycle()
                throw error
            }
            val bytes = try {
                val fitted = AttachmentPolicy.fitWithin(
                    oriented.width,
                    oriented.height,
                    AttachmentLimits.MAX_DIMENSION,
                ) ?: throw AttachmentException(AttachmentError.CORRUPT_IMAGE)
                val scaled = if (fitted.first == oriented.width && fitted.second == oriented.height) {
                    oriented
                } else {
                    Bitmap.createScaledBitmap(oriented, fitted.first, fitted.second, true)
                }
                try {
                    recompress(scaled)
                } finally {
                    if (scaled !== oriented && scaled !== decoded) scaled.recycle()
                }
            } finally {
                if (oriented !== decoded) oriented.recycle()
                decoded.recycle()
            }
            if (bytes.size.toLong() > AttachmentLimits.MAX_STORED_BYTES) {
                throw AttachmentException(AttachmentError.OUTPUT_TOO_LARGE)
            }
            if (!target.createNewFile()) throw AttachmentException(AttachmentError.IO_FAILURE)
            try {
                target.outputStream().use { it.write(bytes) }
            } catch (e: IOException) {
                target.delete()
                throw AttachmentException(AttachmentError.IO_FAILURE, e.message ?: "write failed", e)
            }
            return Attachment(
                id = id,
                conversationId = "",
                messageId = "",
                displayName = AttachmentPolicy.displayNameFrom(candidate.displayName),
                mimeType = AttachmentLimits.STORED_MIME_TYPE,
                sizeBytes = bytes.size.toLong(),
                localPath = target.absolutePath,
                createdAt = System.currentTimeMillis(),
            )
        } catch (t: Throwable) {
            temp.delete()
            target.delete()
            throw t
        } finally {
            temp.delete()
        }
    }

    private fun importDocument(uri: Uri, candidate: AttachmentCandidate): Attachment {
        val kind = candidate.documentKind
            ?: throw AttachmentException(AttachmentError.UNSUPPORTED_TYPE)
        ensureDirectory()
        val id = UUID.randomUUID().toString()
        val temp = File(directory, "$id.tmp")
        val target = File(directory, "$id.doctext")
        try {
            val total = copyToTemp(uri, temp)
            if (total <= 0L) throw AttachmentException(AttachmentError.DOCUMENT_EMPTY)
            val extraction = temp.inputStream().use {
                DocumentTextExtractor.extract(it, kind)
            }
            val text = when (extraction) {
                is DocumentExtraction.Text -> extraction.text
                is DocumentExtraction.Failure ->
                    throw AttachmentException(DocumentAttachmentPolicy.attachmentError(extraction.error))
            }
            if (text.isBlank()) throw AttachmentException(AttachmentError.DOCUMENT_EMPTY)
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size.toLong() > AttachmentLimits.MAX_STORED_BYTES) {
                throw AttachmentException(AttachmentError.OUTPUT_TOO_LARGE)
            }
            if (!target.createNewFile()) throw AttachmentException(AttachmentError.IO_FAILURE)
            try {
                target.outputStream().use { it.write(bytes) }
            } catch (e: IOException) {
                target.delete()
                throw AttachmentException(AttachmentError.IO_FAILURE, e.message ?: "write failed", e)
            }
            return Attachment(
                id = id,
                conversationId = "",
                messageId = "",
                displayName = DocumentAttachmentPolicy.displayNameFrom(candidate.displayName, kind),
                mimeType = DocumentAttachmentPolicy.canonicalMimeType(kind),
                sizeBytes = total,
                localPath = target.absolutePath,
                createdAt = System.currentTimeMillis(),
            )
        } catch (t: Throwable) {
            temp.delete()
            target.delete()
            throw t
        } finally {
            temp.delete()
        }
    }

    private fun applyOrientation(bitmap: Bitmap, path: String): Bitmap {
        val orientation = try {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val transform = AttachmentPolicy.orientationTransform(orientation)
        if (transform.isIdentity) return bitmap
        val matrix = Matrix()
        if (transform.rotationDegrees != 0) matrix.postRotate(transform.rotationDegrees.toFloat())
        if (transform.flipHorizontal) matrix.postScale(-1f, 1f)
        if (transform.flipVertical) matrix.postScale(1f, -1f)
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: OutOfMemoryError) {
            throw AttachmentException(AttachmentError.CORRUPT_IMAGE)
        }
    }

    /** Reads an imported file and returns base64 for a wire request, or null when unavailable. */
    suspend fun readBase64(localPath: String): String? = withContext(Dispatchers.IO) {
        val file = fileUnderStore(localPath) ?: return@withContext null
        if (!file.isFile || file.length() > AttachmentLimits.MAX_STORED_BYTES) return@withContext null
        try {
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    /** Reads extracted document text stored by [import], or null when unavailable. */
    suspend fun readDocumentText(localPath: String?): String? = withContext(Dispatchers.IO) {
        val file = fileUnderStore(localPath) ?: return@withContext null
        if (!file.isFile || file.length() > AttachmentLimits.MAX_STORED_BYTES) return@withContext null
        try {
            String(file.readBytes(), Charsets.UTF_8).ifBlank { null }
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    /** Deletes an imported file, refusing paths outside the attachments directory. */
    fun delete(localPath: String?) {
        deleteIfPresent(localPath)
    }

    internal fun deleteIfPresent(localPath: String?): Boolean = try {
        val file = fileUnderStore(localPath)
        file != null && (!file.exists() || (file.isFile && file.delete()))
    } catch (_: SecurityException) {
        false
    }

    /** Imported pictures and edited siblings share a private JPEG. Never
     * interpret an arbitrary attachment path as a readable preview file. */
    internal fun previewFile(localPath: String): File? =
        fileUnderStore(localPath)?.takeIf {
            it.extension.equals("jpg", ignoreCase = true) &&
                it.isFile && it.length() in 1..AttachmentLimits.MAX_STORED_BYTES
        }

    private fun fileUnderStore(localPath: String?): File? {
        if (localPath.isNullOrBlank()) return null
        return try {
            val root = directory.canonicalFile
            val file = File(localPath).canonicalFile
            if (file.parentFile == root) file else null
        } catch (e: IOException) {
            null
        }
    }

    private fun copyToTemp(uri: Uri, temp: File): Long {
        try {
            val input = resolver.openInputStream(uri)
                ?: throw AttachmentException(AttachmentError.IO_FAILURE)
            input.use { stream ->
                temp.outputStream().use { output ->
                    return AttachmentPolicy.copyCapped(stream, output, AttachmentLimits.MAX_INPUT_BYTES)
                }
            }
        } catch (e: AttachmentException) {
            throw e
        } catch (e: IOException) {
            throw AttachmentException(AttachmentError.IO_FAILURE, e.message ?: "read failed", e)
        } catch (e: SecurityException) {
            throw AttachmentException(AttachmentError.IO_FAILURE, e.message ?: "permission denied", e)
        }
    }

    private fun recompress(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, AttachmentLimits.JPEG_QUALITY, output)
        if (!ok) throw AttachmentException(AttachmentError.IO_FAILURE)
        val bytes = output.toByteArray()
        if (bytes.isEmpty()) throw AttachmentException(AttachmentError.IO_FAILURE)
        return bytes
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            }
        } catch (e: Exception) {
            null
        }
    }
}
