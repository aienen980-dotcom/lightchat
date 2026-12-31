package com.lightchat.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AttachmentProcessingTest {

    @Test
    fun `mime normalization accepts raster images and rejects non images`() {
        assertEquals("image/png", AttachmentPolicy.normalizeMimeType("IMAGE/PNG"))
        assertEquals("image/jpeg", AttachmentPolicy.normalizeMimeType(" image/jpeg ; charset=binary"))
        assertTrue(AttachmentPolicy.isSupportedMimeType("image/webp"))
        assertNull(AttachmentPolicy.normalizeMimeType(null))
        assertNull(AttachmentPolicy.normalizeMimeType("image/"))
        assertNull(AttachmentPolicy.normalizeMimeType("image/svg+xml"))
        assertNull(AttachmentPolicy.normalizeMimeType("application/pdf"))
        assertNull(AttachmentPolicy.normalizeMimeType("text/plain"))
        assertFalse(AttachmentPolicy.isSupportedMimeType("video/mp4"))
    }

    @Test
    fun `in sample size keeps the longer side at or above the target`() {
        assertEquals(1, AttachmentPolicy.computeInSampleSize(2048, 1536, 2048))
        assertEquals(1, AttachmentPolicy.computeInSampleSize(2049, 1000, 2048))
        assertEquals(2, AttachmentPolicy.computeInSampleSize(4096, 3072, 2048))
        assertEquals(2, AttachmentPolicy.computeInSampleSize(4097, 100, 2048))
        assertEquals(4, AttachmentPolicy.computeInSampleSize(8192, 8192, 2048))
        assertEquals(1, AttachmentPolicy.computeInSampleSize(0, 100, 2048))
        assertEquals(1, AttachmentPolicy.computeInSampleSize(100, 100, 0))
    }

    @Test
    fun `fit within scales the longest side without upscaling`() {
        assertEquals(2048 to 1536, AttachmentPolicy.fitWithin(2048, 1536, 2048))
        assertEquals(2048 to 1024, AttachmentPolicy.fitWithin(4096, 2048, 2048))
        assertEquals(1 to 2048, AttachmentPolicy.fitWithin(1, 5000, 2048))
        assertEquals(500 to 500, AttachmentPolicy.fitWithin(500, 500, 2048))
        assertNull(AttachmentPolicy.fitWithin(0, 10, 2048))
        assertNull(AttachmentPolicy.fitWithin(10, 10, 0))
    }

    @Test
    fun `display name strips paths controls and clips length`() {
        assertEquals("photo.jpg", AttachmentPolicy.displayNameFrom("photo.jpg"))
        assertEquals("photo.jpg", AttachmentPolicy.displayNameFrom("content/photo.jpg"))
        assertEquals("photo.jpg", AttachmentPolicy.displayNameFrom("content\\photo\u0000.jpg"))
        assertEquals("image.jpg", AttachmentPolicy.displayNameFrom("   "))
        assertEquals("image.jpg", AttachmentPolicy.displayNameFrom(null))
        assertEquals(120, AttachmentPolicy.displayNameFrom("a".repeat(200)).length)
    }

    @Test
    fun `copy capped passes data under the cap and rejects oversized input`() {
        val output = ByteArrayOutputStream()
        val read = AttachmentPolicy.copyCapped(ByteArrayInputStream(ByteArray(10) { 7 }), output, 10)
        assertEquals(10L, read)
        assertEquals(10, output.size())

        val error = assertThrows(AttachmentException::class.java) {
            AttachmentPolicy.copyCapped(ByteArrayInputStream(ByteArray(11)), ByteArrayOutputStream(), 10)
        }
        assertEquals(AttachmentError.INPUT_TOO_LARGE, error.error)
    }

    @Test
    fun `exif orientation maps to rotation and mirror transforms`() {
        val normal = AttachmentPolicy.orientationTransform(1)
        assertTrue(normal.isIdentity)
        assertEquals(AttachmentPolicy.OrientationTransform(), normal)
        assertEquals(
            AttachmentPolicy.OrientationTransform(flipHorizontal = true),
            AttachmentPolicy.orientationTransform(2),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(rotationDegrees = 180),
            AttachmentPolicy.orientationTransform(3),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(flipVertical = true),
            AttachmentPolicy.orientationTransform(4),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(rotationDegrees = 90, flipHorizontal = true),
            AttachmentPolicy.orientationTransform(5),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(rotationDegrees = 90),
            AttachmentPolicy.orientationTransform(6),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(rotationDegrees = 270, flipHorizontal = true),
            AttachmentPolicy.orientationTransform(7),
        )
        assertEquals(
            AttachmentPolicy.OrientationTransform(rotationDegrees = 270),
            AttachmentPolicy.orientationTransform(8),
        )
        assertEquals(AttachmentPolicy.OrientationTransform(), AttachmentPolicy.orientationTransform(99))
        assertFalse(AttachmentPolicy.orientationTransform(6).isIdentity)
    }
}
