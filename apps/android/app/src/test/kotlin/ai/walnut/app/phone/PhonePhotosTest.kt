package ai.walnut.app.phone

import android.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class PhonePhotosTest {
    @Test
    fun parsePhotoIdAcceptsOnlyPositiveNumericMediaStoreIds() {
        assertEquals(1L, PhonePhotos.parsePhotoId("1"))
        assertEquals(420987654321L, PhonePhotos.parsePhotoId("420987654321"))

        val invalid = listOf(
            null,
            "",
            "   ",
            "0",
            "-1",
            "-42",
            "12.34",
            "abc",
            "12/34",
            "../123",
            "..%2F123",
            "123/../456",
            "content://media/external/images/media/1",
            "123 ",
            " 123",
            "123\n456",
            "99999999999999999999999",
        )
        for (candidate in invalid) {
            assertNull("Expected invalid id to be rejected: $candidate", PhonePhotos.parsePhotoId(candidate))
        }
    }

    @Test
    fun clampLimitAndMaxEdgeEnforceBounds() {
        assertEquals(1, PhonePhotos.clampLimit(-5))
        assertEquals(1, PhonePhotos.clampLimit(0))
        assertEquals(20, PhonePhotos.clampLimit(20))
        assertEquals(50, PhonePhotos.clampLimit(50))
        assertEquals(50, PhonePhotos.clampLimit(999))

        assertEquals(64, PhonePhotos.clampMaxEdge(10))
        assertEquals(1280, PhonePhotos.clampMaxEdge(1280))
        assertEquals(2048, PhonePhotos.clampMaxEdge(4096))
    }

    @Test
    fun computeSampleSizeHalvesUntilWithinTargetEdge() {
        assertEquals(1, PhonePhotos.computeSampleSize(800, 600, 1280))
        assertEquals(2, PhonePhotos.computeSampleSize(3000, 2000, 1280))
        assertEquals(4, PhonePhotos.computeSampleSize(6000, 4000, 1280))
    }

    @Test
    fun uprightForExifHandlesAllStandardAndMirroredOrientations() {
        assertEquals(PhonePhotos.Companion.Upright(0, false), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(PhonePhotos.Companion.Upright(90, false), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(PhonePhotos.Companion.Upright(180, false), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(PhonePhotos.Companion.Upright(270, false), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(PhonePhotos.Companion.Upright(0, true), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(PhonePhotos.Companion.Upright(180, true), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_FLIP_VERTICAL))
        assertEquals(PhonePhotos.Companion.Upright(90, true), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(PhonePhotos.Companion.Upright(270, true), PhonePhotos.uprightForExif(ExifInterface.ORIENTATION_TRANSVERSE))
    }

    @Test
    fun formatTakenAtUsesProvidedTimezoneAndHandlesNonPositiveTimestamps() {
        assertEquals("", PhonePhotos.formatTakenAt(0L, ZoneId.of("UTC")))
        assertEquals("", PhonePhotos.formatTakenAt(-1000L, ZoneId.of("UTC")))
        // 2026-01-15T08:30:00Z = 1768465800000L
        assertEquals("2026-01-15T08:30", PhonePhotos.formatTakenAt(1768465800000L, ZoneId.of("UTC")))
        assertEquals("2026-01-15T16:30", PhonePhotos.formatTakenAt(1768465800000L, ZoneId.of("Asia/Shanghai")))
    }

    @Test
    fun photoMetaAndResultsSerializeCleanJson() {
        val meta = PhonePhotos.PhotoMeta(
            id = "42",
            name = "IMG_0042.jpg",
            takenAt = "2026-05-01T10:15",
            album = "Camera",
            width = 1280,
            height = 960,
        )
        val recentJson = PhonePhotos.RecentResult.Ok(listOf(meta)).toJson()
        val arr = recentJson.getJSONArray("photos")
        assertEquals(1, arr.length())
        assertEquals("42", arr.getJSONObject(0).getString("id"))
        assertEquals("Camera", arr.getJSONObject(0).getString("album"))

        val readOk = PhonePhotos.ReadResult.Ok(
            id = "42",
            name = "IMG_0042.jpg",
            takenAt = "2026-05-01T10:15",
            album = "Camera",
            width = 1280,
            height = 960,
            mimeType = "image/jpeg",
            jpegBytes = byteArrayOf(1, 2, 3),
            imageBase64 = "AQID",
        )
        val metaOnly = readOk.toMetadataJson()
        assertFalse(metaOnly.has("image_base64"))
        assertEquals("image/jpeg", metaOnly.getString("mime_type"))
        val full = readOk.toFullJson()
        assertTrue(full.has("image_base64"))
        assertEquals("AQID", full.getString("image_base64"))
    }
}
