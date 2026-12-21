package ai.walnut.app.phone

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Clean Android Kotlin MediaStore photo album reader for Walnut (`photos_recent` / `photo_view`),
 * ported from DSH-Go's `MediaPlugin.kt` + `ShareImages.kt` EXIF upright logic without Flutter glue.
 */
class PhonePhotos(
    private val context: Context,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {
    data class PhotoMeta(
        val id: String,
        val name: String,
        val takenAt: String,
        val album: String,
        val width: Int,
        val height: Int,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("taken_at", takenAt)
            put("album", album)
            put("width", width)
            put("height", height)
        }
    }

    sealed interface RecentResult {
        data class Ok(val photos: List<PhotoMeta>) : RecentResult {
            fun toJson(): JSONObject = JSONObject().apply {
                put("photos", JSONArray().apply {
                    for (photo in photos) put(photo.toJson())
                })
            }
        }

        data class Err(val code: String, val message: String) : RecentResult {
            fun toJson(): JSONObject = JSONObject().apply {
                put("code", code)
                put("message", message)
            }
        }
    }

    sealed interface ReadResult {
        data class Ok(
            val id: String,
            val name: String,
            val takenAt: String,
            val album: String,
            val width: Int,
            val height: Int,
            val mimeType: String,
            val jpegBytes: ByteArray,
            val imageBase64: String,
        ) : ReadResult {
            fun toMetadataJson(): JSONObject = JSONObject().apply {
                put("id", id)
                put("name", name)
                put("taken_at", takenAt)
                put("album", album)
                put("width", width)
                put("height", height)
                put("mime_type", mimeType)
            }

            fun toFullJson(): JSONObject = toMetadataJson().apply {
                put("image_base64", imageBase64)
            }
        }

        data class Err(val code: String, val message: String) : ReadResult {
            fun toJson(): JSONObject = JSONObject().apply {
                put("code", code)
                put("message", message)
            }
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 50
        const val DEFAULT_MAX_EDGE = 1280
        const val MIN_EDGE = 64
        const val MAX_EDGE = 2048
        private const val JPEG_QUALITY = 85

        private val NUMERIC_ID_REGEX = Regex("^[0-9]{1,19}$")
        private val TAKEN_AT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

        internal fun clampLimit(limit: Int): Int = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)

        internal fun clampMaxEdge(maxEdge: Int): Int = maxEdge.coerceIn(MIN_EDGE, MAX_EDGE)

        /**
         * Strictly parses a MediaStore numeric row ID, rejecting non-numeric strings,
         * negative numbers, whitespace, and any path-traversal attempts (e.g. `../12`).
         */
        internal fun parsePhotoId(raw: String?): Long? {
            if (raw.isNullOrEmpty()) return null
            if (!NUMERIC_ID_REGEX.matches(raw)) return null
            return raw.toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun formatTakenAt(takenAtMs: Long, zone: ZoneId): String {
            if (takenAtMs <= 0L) return ""
            return runCatching {
                Instant.ofEpochMilli(takenAtMs).atZone(zone).format(TAKEN_AT_FORMATTER)
            }.getOrDefault("")
        }

        internal data class Upright(val degrees: Int, val mirror: Boolean)

        internal fun uprightForExif(orientation: Int): Upright = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> Upright(90, false)
            ExifInterface.ORIENTATION_ROTATE_180 -> Upright(180, false)
            ExifInterface.ORIENTATION_ROTATE_270 -> Upright(270, false)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Upright(0, true)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Upright(180, true)
            ExifInterface.ORIENTATION_TRANSPOSE -> Upright(90, true)
            ExifInterface.ORIENTATION_TRANSVERSE -> Upright(270, true)
            else -> Upright(0, false)
        }

        internal fun applyUpright(matrix: Matrix, orientation: Int): Matrix = matrix.apply {
            val turn = uprightForExif(orientation)
            if (turn.degrees != 0) postRotate(turn.degrees.toFloat())
            if (turn.mirror) postScale(-1f, 1f)
        }

        internal fun computeSampleSize(width: Int, height: Int, targetEdge: Int): Int {
            var sample = 1
            val longest = maxOf(width, height)
            while (longest / (sample * 2) >= targetEdge) sample *= 2
            return sample
        }
    }

    fun hasPhotoPermission(): Boolean {
        val app = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun recentPhotos(limit: Int = DEFAULT_LIMIT): RecentResult {
        if (!hasPhotoPermission()) {
            return RecentResult.Err(
                code = "photos_permission_denied",
                message = "还没有相册读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「照片和视频」后再试。",
            )
        }
        val wanted = clampLimit(limit)
        val zone = zoneProvider()
        val columns = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
        )
        return try {
            val cursor = context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                columns,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC",
            ) ?: return RecentResult.Err("photos_unavailable", "系统相册服务（MediaStore）当前不可用。")

            val photos = ArrayList<PhotoMeta>(wanted)
            cursor.use {
                while (photos.size < wanted && it.moveToNext()) {
                    val rowId = it.getLong(0)
                    val name = it.getString(1).orEmpty()
                    val takenMs = it.getLong(2).takeIf { t -> t > 0L } ?: (it.getLong(3) * 1000L)
                    val album = it.getString(4).orEmpty()
                    val width = it.getInt(5)
                    val height = it.getInt(6)
                    photos += PhotoMeta(
                        id = rowId.toString(),
                        name = name,
                        takenAt = formatTakenAt(takenMs, zone),
                        album = album,
                        width = width,
                        height = height,
                    )
                }
            }
            RecentResult.Ok(photos)
        } catch (_: SecurityException) {
            RecentResult.Err(
                code = "photos_permission_denied",
                message = "系统拒绝了相册读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「照片和视频」后再试。",
            )
        } catch (e: Throwable) {
            RecentResult.Err("photos_failed", "读取相册列表失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun readPhoto(id: String, maxEdge: Int = DEFAULT_MAX_EDGE): ReadResult {
        val numericId = parsePhotoId(id)
            ?: return ReadResult.Err("invalid_photo_id", "照片编号无效，请先使用 phone_photos_recent 获取纯数字编号。")
        if (!hasPhotoPermission()) {
            return ReadResult.Err(
                code = "photos_permission_denied",
                message = "还没有相册读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「照片和视频」后再试。",
            )
        }

        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, numericId)
        val resolver = context.contentResolver
        val meta = queryMeta(resolver, uri, numericId.toString())
            ?: return ReadResult.Err("photo_missing", "这张照片已不存在于相册中，请重新调用 phone_photos_recent。")

        val edge = clampMaxEdge(maxEdge)
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    ?: return ReadResult.Err("photo_missing", "无法打开该照片文件。")
            } catch (_: FileNotFoundException) {
                return ReadResult.Err("photo_missing", "这张照片已不存在于相册中，请重新调用 phone_photos_recent。")
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return ReadResult.Err("photo_unreadable", "该照片格式不受支持或内容已损坏。")
            }

            val sample = computeSampleSize(bounds.outWidth, bounds.outHeight, edge)
            val decoded = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return ReadResult.Err("photo_unreadable", "无法解码该照片，请换一张试试。")

            var scaled: Bitmap = decoded
            var upright: Bitmap = decoded
            try {
                val scale = minOf(1.0, edge.toDouble() / maxOf(decoded.width, decoded.height))
                val targetW = maxOf(1, (decoded.width * scale).toInt())
                val targetH = maxOf(1, (decoded.height * scale).toInt())
                scaled = if (scale < 1.0) {
                    Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                } else {
                    decoded
                }

                val orientation = readExifOrientation(resolver, uri)
                val turn = applyUpright(Matrix(), orientation)
                upright = if (turn.isIdentity) {
                    scaled
                } else {
                    Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, turn, true)
                }

                val jpegBytes = ByteArrayOutputStream().use { out ->
                    upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    out.toByteArray()
                }
                if (jpegBytes.isEmpty()) {
                    return ReadResult.Err("photo_unreadable", "编码照片 JPEG 失败。")
                }
                val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                ReadResult.Ok(
                    id = meta.id,
                    name = meta.name,
                    takenAt = meta.takenAt,
                    album = meta.album,
                    width = upright.width,
                    height = upright.height,
                    mimeType = "image/jpeg",
                    jpegBytes = jpegBytes,
                    imageBase64 = b64,
                )
            } finally {
                if (upright !== scaled && upright !== decoded) upright.recycle()
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
            }
        } catch (_: SecurityException) {
            ReadResult.Err(
                code = "photos_permission_denied",
                message = "系统拒绝读取该照片，请确认已授予「照片和视频」权限。",
            )
        } catch (e: Throwable) {
            ReadResult.Err("photo_unreadable", "读取照片失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun queryMeta(resolver: ContentResolver, uri: Uri, idStr: String): PhotoMeta? {
        val zone = zoneProvider()
        val columns = arrayOf(
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
        )
        return runCatching {
            resolver.query(uri, columns, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val name = c.getString(0).orEmpty()
                val takenMs = c.getLong(1).takeIf { it > 0L } ?: (c.getLong(2) * 1000L)
                val album = c.getString(3).orEmpty()
                val width = c.getInt(4)
                val height = c.getInt(5)
                PhotoMeta(idStr, name, formatTakenAt(takenMs, zone), album, width, height)
            }
        }.getOrNull()
    }

    private fun readExifOrientation(resolver: ContentResolver, uri: Uri): Int = runCatching {
        resolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
}
