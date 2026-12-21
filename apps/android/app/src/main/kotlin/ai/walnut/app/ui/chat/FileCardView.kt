package ai.walnut.app.ui.chat

import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.i18n.WalnutStrings

import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.model.MessageSegment
import ai.walnut.app.ui.theme.LocalWalnutColors
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.LruCache
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import android.content.ClipboardManager
import kotlin.math.abs
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private object ImageBitmapCache {
    private const val MAX_BYTES = 24 * 1024 * 1024 // 24 MB
    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) {
        if (bmp.allocationByteCount <= MAX_BYTES) {
            cache.put(key, bmp)
        }
    }
}

private val fallbackAttachmentApiClient: WalnutApiClient by lazy { WalnutApiClient() }

private fun downloadAttachmentToCache(
    context: Context,
    attachmentId: String,
    preferredName: String? = null,
    mimeType: String? = null,
    api: WalnutApiClient? = null,
): File? {
    val cleanId = attachmentId.trim()
    if (cleanId.isEmpty()) return null
    val safeId = cleanId.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val dir = File(context.cacheDir, "attachments").apply { mkdirs() }
    val extFromName = preferredName?.substringAfterLast('.', "")
        ?.takeIf { it.isNotEmpty() && it.length <= 10 && it.all(Char::isLetterOrDigit) }
    val extFromMime = mimeType?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it.lowercase(Locale.ROOT)) }
    val ext = extFromName ?: extFromMime
    val targetFile = File(dir, if (!ext.isNullOrBlank()) "$safeId.$ext" else safeId)
    if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L) {
        return targetFile
    }
    val client = api ?: fallbackAttachmentApiClient
    return if (client.downloadAttachmentToFile(cleanId, targetFile)) targetFile else null
}

suspend fun loadDecodedImageBitmap(
    context: Context,
    uriStr: String,
    dataBase64: String? = null,
    maxDim: Int = 720,
    storedPath: String? = null,
    attachmentId: String? = null,
    api: WalnutApiClient? = null,
): ImageBitmap? = withContext(Dispatchers.IO) {
    val keyBase = imageCacheKeyBase(uriStr, dataBase64, storedPath, attachmentId)
    val cacheKey = "$keyBase@$maxDim"
    ImageBitmapCache.get(cacheKey)?.let { return@withContext it.asImageBitmap() }

    val bmp: Bitmap? = runCatching {
        if (uriStr.isNotBlank()) {
            decodeFromUri(context, uriStr, maxDim)
        } else {
            null
        }
    }.getOrNull() ?: runCatching {
        val path = storedPath?.trim().orEmpty()
        if (path.isNotEmpty()) {
            val f = File(path)
            if (f.exists() && f.isFile) decodeFromUri(context, f.absolutePath, maxDim) else null
        } else {
            null
        }
    }.getOrNull() ?: runCatching {
        val attId = attachmentId?.trim().orEmpty()
        if (attId.isNotEmpty()) {
            val cached = downloadAttachmentToCache(context, attId, api = api)
            if (cached != null && cached.exists() && cached.isFile) {
                decodeFromUri(context, cached.absolutePath, maxDim)
            } else {
                null
            }
        } else {
            null
        }
    }.getOrNull() ?: runCatching {
        if (!dataBase64.isNullOrBlank()) {
            val clean = dataBase64.substringAfter("base64,", dataBase64)
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            decodeFromBytes(bytes, maxDim)
        } else {
            null
        }
    }.getOrNull()

    if (bmp != null) {
        ImageBitmapCache.put(cacheKey, bmp)
        bmp.asImageBitmap()
    } else {
        null
    }
}

private fun imageCacheKeyBase(
    uriStr: String,
    dataBase64: String?,
    storedPath: String?,
    attachmentId: String?,
): String = uriStr.ifBlank {
    storedPath?.takeIf { it.isNotBlank() }
        ?: attachmentId?.takeIf { it.isNotBlank() }
        ?: dataBase64?.take(32).orEmpty()
}

/** 同步偷看内存缓存：优先拿最清晰的一档，用来在大图打开瞬间先铺底图。 */
private fun peekCachedImageBitmap(
    uriStr: String,
    dataBase64: String?,
    storedPath: String?,
    attachmentId: String?,
    dims: List<Int> = listOf(2048, 720, 640, 96),
): ImageBitmap? {
    val keyBase = imageCacheKeyBase(uriStr, dataBase64, storedPath, attachmentId)
    if (keyBase.isBlank()) return null
    return dims.firstNotNullOfOrNull { ImageBitmapCache.get("$keyBase@$it") }?.asImageBitmap()
}

/** 图片真实格式：扩展名（不带点）+ MIME。 */
private data class ImageFormat(val ext: String, val mime: String)

private fun formatFromMime(mime: String?): ImageFormat? {
    val m = mime?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.startsWith("image/") } ?: return null
    val ext = when (m) {
        "image/jpeg", "image/jpg", "image/pjpeg" -> "jpg"
        "image/heif", "image/heic" -> "heic"
        "image/x-ms-bmp", "image/bmp" -> "bmp"
        else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(m) ?: m.substringAfter('/')
    }
    return ImageFormat(ext, if (m == "image/jpg" || m == "image/pjpeg") "image/jpeg" else m)
}

/** 按文件头魔数判断，覆盖常见格式；判断不出返回 null。 */
private fun formatFromMagic(h: ByteArray): ImageFormat? {
    fun ascii(from: Int, len: Int) =
        if (h.size >= from + len) String(h, from, len, Charsets.US_ASCII) else ""
    return when {
        h.size >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte() ->
            ImageFormat("jpg", "image/jpeg")
        h.size >= 8 && h[0] == 0x89.toByte() && ascii(1, 3) == "PNG" -> ImageFormat("png", "image/png")
        ascii(0, 4) == "GIF8" -> ImageFormat("gif", "image/gif")
        ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP" -> ImageFormat("webp", "image/webp")
        ascii(0, 2) == "BM" -> ImageFormat("bmp", "image/bmp")
        ascii(4, 4) == "ftyp" -> when (ascii(8, 4)) {
            "avif", "avis" -> ImageFormat("avif", "image/avif")
            else -> ImageFormat("heic", "image/heic")
        }
        else -> null
    }
}

/**
 * 识别图片真实格式，不信文件名：
 * 文件头魔数 → 系统解码器判定 → 现有扩展名 → 兄底 jpg。
 */
private fun detectImageFormat(file: File): ImageFormat {
    val head = runCatching {
        file.inputStream().use { s -> ByteArray(16).let { b -> b.copyOf(s.read(b).coerceAtLeast(0)) } }
    }.getOrDefault(ByteArray(0))
    formatFromMagic(head)?.let { return it }
    runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        formatFromMime(opts.outMimeType)
    }.getOrNull()?.let { return it }
    val ext = file.extension.lowercase(Locale.ROOT)
    formatFromMime(MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext))?.let { return it }
    return ImageFormat("jpg", "image/jpeg")
}

/** 扩展名和真实格式不一致时，复制一份正确命名的副本（不动原缓存，避免影响附件缓存命中）。 */
private fun withCorrectImageExt(file: File): File {
    val fmt = detectImageFormat(file)
    if (file.extension.equals(fmt.ext, ignoreCase = true)) return file
    val fixed = File(file.parentFile, "${file.nameWithoutExtension}.${fmt.ext}")
    if (fixed.exists() && fixed.length() == file.length()) return fixed
    return runCatching { file.copyTo(fixed, overwrite = true) }.getOrDefault(file)
}

/**
 * 把任意来源（content uri / 本地路径 / 附件 id / base64）的原图落到 cacheDir/attachments 下，
 * 保证 FileProvider 可分享、可写入相册。用原始字节，不用解码后的缩略图，避免画质损失。
 */
private suspend fun resolveOriginalImageFile(
    context: Context,
    uriStr: String,
    dataBase64: String?,
    storedPath: String?,
    attachmentId: String?,
    api: WalnutApiClient?,
): File? = withContext(Dispatchers.IO) {
    resolveOriginalImageFileRaw(context, uriStr, dataBase64, storedPath, attachmentId, api)
        ?.let(::withCorrectImageExt)
}

private fun resolveOriginalImageFileRaw(
    context: Context,
    uriStr: String,
    dataBase64: String?,
    storedPath: String?,
    attachmentId: String?,
    api: WalnutApiClient?,
): File? = run {
    val dir = File(context.cacheDir, "attachments").apply { mkdirs() }
    val keyBase = imageCacheKeyBase(uriStr, dataBase64, storedPath, attachmentId)
    val stem = "img_" + Integer.toHexString(keyBase.hashCode())

    fun inAttachments(f: File) = f.canonicalPath.startsWith(dir.canonicalPath)

    fun copyIn(open: () -> java.io.InputStream?): File? = runCatching {
        val tmp = File(dir, "$stem.tmp")
        open()?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return@runCatching null
        val out = File(dir, "$stem.${detectImageFormat(tmp).ext}")
        if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        out.takeIf { it.length() > 0L }
    }.getOrNull()

    fun fromLocal(f: File): File? =
        if (!f.exists() || !f.isFile) null
        else if (inAttachments(f)) f
        else copyIn { f.inputStream() }

    val clean = uriStr.trim()
    if (clean.isNotEmpty()) {
        val parsed = Uri.parse(clean)
        val local = when {
            clean.startsWith("/") -> File(clean)
            parsed.scheme.equals("file", true) -> parsed.path?.let { File(it) }
            else -> null
        }
        val hit = if (local != null) fromLocal(local)
        else copyIn { runCatching { context.contentResolver.openInputStream(parsed) }.getOrNull() }
        if (hit != null) return@run hit
    }
    storedPath?.trim()?.takeIf { it.isNotEmpty() }?.let { fromLocal(File(it)) }?.let { return@run it }
    attachmentId?.trim()?.takeIf { it.isNotEmpty() }?.let {
        downloadAttachmentToCache(context, it, api = api)
    }?.let { return@run it }
    if (!dataBase64.isNullOrBlank()) {
        val bytes = runCatching {
            Base64.decode(dataBase64.substringAfter("base64,", dataBase64), Base64.DEFAULT)
        }.getOrNull()
        if (bytes != null && bytes.isNotEmpty()) {
            return@run copyIn { bytes.inputStream() }
        }
    }
    null
}

/** Android 10+ 走 MediaStore，免存储权限；写入 Pictures/Walnut。 */
private suspend fun saveImageToGallery(context: Context, file: File): Boolean = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext false
    val resolver = context.contentResolver
    val fmt = detectImageFormat(file)
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "Walnut_${System.currentTimeMillis()}.${fmt.ext}")
        put(MediaStore.Images.Media.MIME_TYPE, fmt.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Walnut")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val item = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
    val ok = runCatching {
        resolver.openOutputStream(item)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null
    }.getOrDefault(false)
    if (ok) {
        resolver.update(item, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    } else {
        runCatching { resolver.delete(item, null, null) }
    }
    ok
}

private fun shareImageFile(context: Context, file: File): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = detectImageFormat(file).mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
}.getOrDefault(false)

private fun decodeFromUri(context: Context, uriStr: String, maxDim: Int): Bitmap? {
    val uri = Uri.parse(uriStr)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openStreamForUri(context, uri, uriStr)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return openStreamForUri(context, uri, uriStr)?.use { BitmapFactory.decodeStream(it, null, opts) }
}

private fun openStreamForUri(context: Context, uri: Uri, raw: String) =
    if (uri.scheme == "content" || uri.scheme == "file" || uri.scheme == "android.resource") {
        context.contentResolver.openInputStream(uri)
    } else {
        val f = File(raw)
        if (f.exists() && f.isFile) f.inputStream() else null
    }

private fun decodeFromBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

private fun computeInSampleSize(w: Int, h: Int, maxDim: Int): Int {
    if (w <= 0 || h <= 0 || maxDim <= 0) return 1
    var sample = 1
    var curW = w
    var curH = h
    while (curW > maxDim * 2 || curH > maxDim * 2) {
        sample *= 2
        curW /= 2
        curH /= 2
    }
    return sample.coerceAtLeast(1)
}

data class FileTypeVisual(
    val badge: String,
    val typeLabel: String,
    val color: Color,
    val bgColor: Color,
)

fun resolveFileTypeVisual(
    fileName: String,
    mimeType: String = "",
    strings: WalnutStrings = WalnutStrings.ZH_HANS,
): FileTypeVisual {
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = mimeType.lowercase(Locale.ROOT)
    return when {
        ext == "pdf" || mime.contains("pdf") ->
            FileTypeVisual("PDF", strings.fileTypePdf, Color(0xFFF87171), Color(0x2AEF4444))
        ext in setOf("doc", "docx", "rtf", "pages") || mime.contains("word") ->
            FileTypeVisual("DOC", strings.fileTypeWord, Color(0xFF60A5FA), Color(0x2A3B82F6))
        ext in setOf("xls", "xlsx", "csv", "numbers") || mime.contains("spreadsheet") || mime.contains("csv") ->
            FileTypeVisual("XLS", strings.fileTypeSpreadsheet, Color(0xFF34D399), Color(0x2A10B981))
        ext in setOf("ppt", "pptx", "key") ->
            FileTypeVisual("PPT", strings.fileTypePresentation, Color(0xFFFB923C), Color(0x2AF97316))
        ext in setOf("md", "markdown", "txt", "log") || mime.startsWith("text/plain") ->
            FileTypeVisual("MD", if (ext == "md") "Markdown" else strings.fileTypePlainText, Color(0xFF93C5FD), Color(0x2660A5FA))
        ext in setOf("kt", "java", "ts", "tsx", "js", "mjs", "cjs", "py", "go", "rs", "c", "cpp", "h", "swift", "json", "yaml", "yml", "xml", "html", "css", "sql", "sh") ->
            FileTypeVisual(ext.uppercase(Locale.ROOT).take(4), strings.fileTypeCode, Color(0xFFC084FC), Color(0x2AA855F7))
        ext in setOf("zip", "tar", "gz", "tgz", "7z", "rar", "bz2") || mime.contains("zip") ->
            FileTypeVisual("ZIP", strings.fileTypeArchive, Color(0xFFFBBF24), Color(0x2AF59E0B))
        ext in setOf("mp3", "wav", "m4a", "aac", "ogg", "flac") || mime.startsWith("audio/") ->
            FileTypeVisual("AUD", strings.fileTypeAudio, Color(0xFF38BDF8), Color(0x2A0EA5E9))
        ext in setOf("mp4", "mov", "mkv", "webm", "avi") || mime.startsWith("video/") ->
            FileTypeVisual("VID", strings.fileTypeVideo, Color(0xFF818CF8), Color(0x2A6366F1))
        ext in setOf("png", "jpg", "jpeg", "webp", "gif", "heic") || mime.startsWith("image/") ->
            FileTypeVisual("IMG", strings.fileTypeImage, Color(0xFF2DD4BF), Color(0x2A14B8A6))
        else ->
            FileTypeVisual(
                badge = if (ext.isNotBlank()) ext.uppercase(Locale.ROOT).take(4) else "FILE",
                typeLabel = strings.fileTypeLocal,
                color = Color(0xFFA1A1AA),
                bgColor = Color(0x2671717A),
            )
    }
}

fun middleEllipsizeFilename(name: String, maxChars: Int = 24): String {
    if (name.length <= maxChars) return name
    val dotIdx = name.lastIndexOf('.')
    return if (dotIdx in 1 until name.length - 1 && name.length - dotIdx <= 8) {
        val ext = name.substring(dotIdx)
        val stemBudget = (maxChars - ext.length - 1).coerceAtLeast(6)
        val head = (stemBudget * 0.65f).toInt().coerceAtLeast(3)
        val tail = (stemBudget - head).coerceAtLeast(2)
        val stem = name.substring(0, dotIdx)
        if (stem.length <= head + tail) name
        else "${stem.take(head)}…${stem.takeLast(tail)}$ext"
    } else {
        val head = (maxChars * 0.6f).toInt().coerceAtLeast(6)
        val tail = (maxChars - head - 1).coerceAtLeast(4)
        "${name.take(head)}…${name.takeLast(tail)}"
    }
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}

private fun showFileOpenToast(context: Context, message: String) {
    val appCtx = context.applicationContext ?: context
    if (Looper.myLooper() == Looper.getMainLooper()) {
        Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
    } else {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
        }
    }
}

private fun resolveMimeType(fileNameOrUri: String, mimeType: String?): String? {
    val explicit = mimeType?.trim()?.takeIf {
        it.isNotEmpty() && !it.equals("application/octet-stream", ignoreCase = true)
    }
    if (explicit != null) return explicit
    val cleanPath = fileNameOrUri.substringBefore('?').substringBefore('#')
    val ext = cleanPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext.isNotEmpty() && ext.length <= 10) {
        val guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (!guessed.isNullOrBlank()) return guessed
    }
    return mimeType?.trim()?.takeIf { it.isNotEmpty() }
}

private data class ResolvedContentMeta(
    val uri: Uri? = null,
    val displayName: String? = null,
    val sizeBytes: Long = 0L,
    val mimeType: String? = null,
)

private fun queryContentUriMetadata(context: Context, uri: Uri): ResolvedContentMeta? = runCatching {
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        ?.trim()?.takeIf { it.isNotEmpty() }
    var displayName: String? = null
    var sizeBytes = 0L
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                displayName = cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }
            }
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
            }
        }
    }
    if (displayName == null && sizeBytes <= 0L && mime == null) null
    else ResolvedContentMeta(uri = uri, displayName = displayName, sizeBytes = sizeBytes, mimeType = mime)
}.getOrNull()

private fun resolveExportedArtifactFallback(context: Context, rawPath: String): Pair<Uri?, File?> {
    val trimmed = rawPath.trim().removePrefix("./")
    if (trimmed.isEmpty()) return null to null
    val lowered = trimmed.lowercase(Locale.ROOT)
    val isExportRelative = lowered.startsWith("download/walnut/") ||
        lowered.startsWith("downloads/walnut/") ||
        lowered.startsWith("android/data/${context.packageName.lowercase(Locale.ROOT)}/files/download/walnut/")
    if (!isExportRelative) return null to null
    val fileName = trimmed.substringAfterLast('/').trim()
    if (fileName.isEmpty()) return null to null

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val foundUri = runCatching {
            val resolver = context.contentResolver
            val selection =
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf(fileName, "%${Environment.DIRECTORY_DOWNLOADS}/Walnut%")
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                args,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                } else null
            }
        }.getOrNull()
        if (foundUri != null) return foundUri to null
    }

    val candidates = listOfNotNull(
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(File(it, "Walnut"), fileName) },
        File(File(context.filesDir, Environment.DIRECTORY_DOWNLOADS), "Walnut/$fileName"),
        runCatching {
            @Suppress("DEPRECATION")
            File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Walnut"), fileName)
        }.getOrNull(),
    )
    return null to candidates.firstOrNull { it.exists() && it.isFile }
}

private fun resolveShareableUriForFile(context: Context, localFile: File): Uri? {
    val authority = "${context.packageName}.fileprovider"
    return try {
        FileProvider.getUriForFile(context, authority, localFile)
    } catch (_: IllegalArgumentException) {
        val cacheDir = File(context.cacheDir, "attachments").apply { mkdirs() }
        val copied = File(cacheDir, localFile.name)
        val ok = runCatching {
            if (copied.absolutePath != localFile.absolutePath) {
                localFile.copyTo(copied, overwrite = true)
            }
            true
        }.getOrDefault(false)
        if (!ok) return null
        runCatching { FileProvider.getUriForFile(context, authority, copied) }.getOrNull()
    }
}

private fun launchExternalViewForFile(
    context: Context,
    localFile: File,
    mimeType: String?,
): Boolean {
    val s = WalnutStrings.forContext(context)
    val targetUri = resolveShareableUriForFile(context, localFile)
    if (targetUri == null) {
        showFileOpenToast(context, s.toastFileShareFailed)
        return false
    }

    val resolvedMime = resolveMimeType(localFile.name, mimeType)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        if (!resolvedMime.isNullOrBlank()) {
            setDataAndType(targetUri, resolvedMime)
        } else {
            data = targetUri
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        showFileOpenToast(context, s.toastFileNoApp)
        false
    } catch (e: Exception) {
        showFileOpenToast(context, s.toastFileOpenFailed(e.message ?: s.unknownError))
        false
    }
}

private fun launchExternalViewForContentUri(
    context: Context,
    uri: Uri,
    mimeType: String?,
    fileName: String?,
): Boolean {
    val meta = queryContentUriMetadata(context, uri)
    val resolvedMime = resolveMimeType(
        meta?.displayName ?: fileName ?: uri.toString(),
        mimeType?.takeIf { !it.equals("application/octet-stream", ignoreCase = true) } ?: meta?.mimeType,
    )
    val intent = Intent(Intent.ACTION_VIEW).apply {
        if (!resolvedMime.isNullOrBlank()) {
            setDataAndType(uri, resolvedMime)
        } else {
            data = uri
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
    return true
}

private fun launchExternalShareForUri(
    context: Context,
    targetUri: Uri,
    mimeType: String?,
    fileName: String?,
): Boolean {
    val s = WalnutStrings.forContext(context)
    val meta = if (targetUri.scheme.equals("content", ignoreCase = true)) {
        queryContentUriMetadata(context, targetUri)
    } else null
    val effectiveName = meta?.displayName ?: fileName
    val resolvedMime = resolveMimeType(
        effectiveName ?: targetUri.toString(),
        mimeType?.takeIf { !it.equals("application/octet-stream", ignoreCase = true) } ?: meta?.mimeType,
    ) ?: "*/*"
    val send = Intent(Intent.ACTION_SEND).apply {
        type = resolvedMime
        putExtra(Intent.EXTRA_STREAM, targetUri)
        if (!effectiveName.isNullOrBlank()) {
            putExtra(Intent.EXTRA_TITLE, effectiveName)
        }
        clipData = ClipData.newRawUri(effectiveName, targetUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        context.startActivity(
            Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (_: ActivityNotFoundException) {
        showFileOpenToast(context, s.toastFileNoApp)
        false
    } catch (_: Exception) {
        showFileOpenToast(context, s.toastFileShareFailed)
        false
    }
}

private fun launchExternalShareForFile(
    context: Context,
    localFile: File,
    mimeType: String?,
): Boolean {
    val s = WalnutStrings.forContext(context)
    val targetUri = resolveShareableUriForFile(context, localFile)
    if (targetUri == null) {
        showFileOpenToast(context, s.toastFileShareFailed)
        return false
    }
    return launchExternalShareForUri(context, targetUri, mimeType, localFile.name)
}

private fun isContentUriReadable(context: Context, uri: Uri): Boolean = runCatching {
    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
}.getOrDefault(false)

fun openMediaFileExternally(
    context: Context,
    uriStr: String,
    mimeType: String? = null,
    storedPath: String? = null,
    attachmentId: String? = null,
    fileName: String? = null,
    api: WalnutApiClient? = null,
): Boolean {
    val s = WalnutStrings.forContext(context)
    val cleanUri = uriStr.trim()
    val cleanStored = storedPath?.trim().orEmpty()
    val cleanAttId = attachmentId?.trim().orEmpty()
    if (cleanUri.isEmpty() && cleanStored.isEmpty() && cleanAttId.isEmpty()) {
        showFileOpenToast(context, s.toastFileInvalidPath)
        return false
    }

    return try {
        // 1. Try primary uriStr if present and valid
        if (cleanUri.isNotEmpty()) {
            val parsed = Uri.parse(cleanUri)
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            val localFile: File? = when {
                cleanUri.startsWith("/") -> File(cleanUri)
                scheme == "file" -> parsed.path?.let { File(it) }
                else -> null
            }
            if (localFile != null) {
                if (localFile.exists() && localFile.isFile) {
                    return launchExternalViewForFile(context, localFile, mimeType)
                }
            } else if (scheme == "content") {
                val hasFallback = cleanStored.isNotEmpty() || cleanAttId.isNotEmpty()
                if (!hasFallback || isContentUriReadable(context, parsed)) {
                    return launchExternalViewForContentUri(context, parsed, mimeType, fileName)
                }
            } else if (scheme == "http" || scheme == "https") {
                val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return true
            } else {
                val (fallbackUri, fallbackFile) = resolveExportedArtifactFallback(context, cleanUri)
                if (fallbackUri != null && isContentUriReadable(context, fallbackUri)) {
                    return launchExternalViewForContentUri(context, fallbackUri, mimeType, fileName)
                }
                if (fallbackFile != null) {
                    return launchExternalViewForFile(context, fallbackFile, mimeType)
                }
            }
        }

        // 2. Fallback to storedPath if local file exists
        if (cleanStored.isNotEmpty()) {
            val storedFile = File(cleanStored)
            if (storedFile.exists() && storedFile.isFile) {
                return launchExternalViewForFile(context, storedFile, mimeType)
            }
        }

        // 3. Fallback to downloading from local engine via attachmentId
        if (cleanAttId.isNotEmpty()) {
            val appCtx = context.applicationContext ?: context
            if (Looper.myLooper() == Looper.getMainLooper()) {
                CoroutineScope(Dispatchers.IO).launch {
                    val cached = downloadAttachmentToCache(
                        context = appCtx,
                        attachmentId = cleanAttId,
                        preferredName = fileName,
                        mimeType = mimeType,
                        api = api,
                    )
                    withContext(Dispatchers.Main) {
                        if (cached != null && cached.exists() && cached.isFile) {
                            launchExternalViewForFile(appCtx, cached, mimeType)
                        } else {
                            showFileOpenToast(appCtx, s.toastFileDownloadFailed)
                        }
                    }
                }
                return true
            } else {
                val cached = downloadAttachmentToCache(
                    context = appCtx,
                    attachmentId = cleanAttId,
                    preferredName = fileName,
                    mimeType = mimeType,
                    api = api,
                )
                if (cached != null && cached.exists() && cached.isFile) {
                    return launchExternalViewForFile(appCtx, cached, mimeType)
                }
            }
        }

        showFileOpenToast(context, s.toastFileNotFound)
        false
    } catch (_: ActivityNotFoundException) {
        showFileOpenToast(context, s.toastFileNoApp)
        false
    } catch (e: Exception) {
        showFileOpenToast(context, s.toastFileOpenFailed(e.message ?: s.unknownError))
        false
    }
}

fun shareMediaFileExternally(
    context: Context,
    uriStr: String,
    mimeType: String? = null,
    storedPath: String? = null,
    attachmentId: String? = null,
    fileName: String? = null,
    api: WalnutApiClient? = null,
): Boolean {
    val s = WalnutStrings.forContext(context)
    val cleanUri = uriStr.trim()
    val cleanStored = storedPath?.trim().orEmpty()
    val cleanAttId = attachmentId?.trim().orEmpty()
    if (cleanUri.isEmpty() && cleanStored.isEmpty() && cleanAttId.isEmpty()) {
        showFileOpenToast(context, s.toastFileInvalidPath)
        return false
    }

    return try {
        if (cleanUri.isNotEmpty()) {
            val parsed = Uri.parse(cleanUri)
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            val localFile: File? = when {
                cleanUri.startsWith("/") -> File(cleanUri)
                scheme == "file" -> parsed.path?.let { File(it) }
                else -> null
            }
            if (localFile != null) {
                if (localFile.exists() && localFile.isFile) {
                    return launchExternalShareForFile(context, localFile, mimeType)
                }
            } else if (scheme == "content") {
                val hasFallback = cleanStored.isNotEmpty() || cleanAttId.isNotEmpty()
                if (!hasFallback || isContentUriReadable(context, parsed)) {
                    return launchExternalShareForUri(context, parsed, mimeType, fileName)
                }
            } else if (scheme == "http" || scheme == "https") {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, cleanUri)
                }
                context.startActivity(
                    Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return true
            } else {
                val (fallbackUri, fallbackFile) = resolveExportedArtifactFallback(context, cleanUri)
                if (fallbackUri != null && isContentUriReadable(context, fallbackUri)) {
                    return launchExternalShareForUri(context, fallbackUri, mimeType, fileName)
                }
                if (fallbackFile != null) {
                    return launchExternalShareForFile(context, fallbackFile, mimeType)
                }
            }
        }

        if (cleanStored.isNotEmpty()) {
            val storedFile = File(cleanStored)
            if (storedFile.exists() && storedFile.isFile) {
                return launchExternalShareForFile(context, storedFile, mimeType)
            }
        }

        if (cleanAttId.isNotEmpty()) {
            val appCtx = context.applicationContext ?: context
            if (Looper.myLooper() == Looper.getMainLooper()) {
                CoroutineScope(Dispatchers.IO).launch {
                    val cached = downloadAttachmentToCache(
                        context = appCtx,
                        attachmentId = cleanAttId,
                        preferredName = fileName,
                        mimeType = mimeType,
                        api = api,
                    )
                    withContext(Dispatchers.Main) {
                        if (cached != null && cached.exists() && cached.isFile) {
                            launchExternalShareForFile(appCtx, cached, mimeType)
                        } else {
                            showFileOpenToast(appCtx, s.toastFileDownloadFailed)
                        }
                    }
                }
                return true
            } else {
                val cached = downloadAttachmentToCache(
                    context = appCtx,
                    attachmentId = cleanAttId,
                    preferredName = fileName,
                    mimeType = mimeType,
                    api = api,
                )
                if (cached != null && cached.exists() && cached.isFile) {
                    return launchExternalShareForFile(appCtx, cached, mimeType)
                }
            }
        }

        showFileOpenToast(context, s.toastFileNotFound)
        false
    } catch (_: ActivityNotFoundException) {
        showFileOpenToast(context, s.toastFileNoApp)
        false
    } catch (_: Exception) {
        showFileOpenToast(context, s.toastFileShareFailed)
        false
    }
}

/**
 * 通用文件卡片组件（对标 Ant Design X FileCard）：
 * - 按扩展名自动匹配分色类型图标徽章；
 * - 文件名超长中间截断保留扩展名；
 * - 文件大小与类型副标题；
 * - 点击调系统预览打开，编辑态支持右上角移除钮。
 */
@Composable
fun FileCardView(
    name: String,
    uri: String,
    mimeType: String = "application/octet-stream",
    sizeBytes: Long = 0L,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    storedPath: String? = null,
    attachmentId: String? = null,
    api: WalnutApiClient? = null,
    showShareButton: Boolean = true,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    var resolvedMeta by remember(uri, name, sizeBytes, mimeType) { mutableStateOf<ResolvedContentMeta?>(null) }

    LaunchedEffect(uri, name, sizeBytes, mimeType) {
        val cleanUri = uri.trim()
        if (cleanUri.isEmpty()) return@LaunchedEffect
        val parsed = Uri.parse(cleanUri)
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        val meta = withContext(Dispatchers.IO) {
            when {
                scheme == "content" -> queryContentUriMetadata(context, parsed)
                scheme == null && !cleanUri.startsWith("/") -> {
                    val (fallbackUri, fallbackFile) = resolveExportedArtifactFallback(context, cleanUri)
                    when {
                        fallbackUri != null -> queryContentUriMetadata(context, fallbackUri)
                        fallbackFile != null -> ResolvedContentMeta(
                            displayName = fallbackFile.name,
                            sizeBytes = fallbackFile.length(),
                        )
                        else -> null
                    }
                }
                else -> null
            }
        }
        resolvedMeta = meta
    }

    val effectiveUri = resolvedMeta?.uri?.toString() ?: uri
    val rawNameIsOpaque = name.isBlank() ||
        name == uri ||
        (uri.startsWith("content://", ignoreCase = true) && name.all(Char::isDigit))
    val effectiveName = if (rawNameIsOpaque && !resolvedMeta?.displayName.isNullOrBlank()) {
        resolvedMeta!!.displayName!!
    } else {
        name.ifBlank { resolvedMeta?.displayName.orEmpty() }
    }
    val effectiveMimeType = if (mimeType.isBlank() || mimeType.equals("application/octet-stream", ignoreCase = true)) {
        resolvedMeta?.mimeType ?: mimeType
    } else {
        mimeType
    }
    val effectiveSizeBytes = if (sizeBytes > 0L) sizeBytes else (resolvedMeta?.sizeBytes ?: 0L)

    val visual = remember(effectiveName, effectiveMimeType, s) {
        resolveFileTypeVisual(effectiveName, effectiveMimeType, s)
    }
    val displayName = remember(effectiveName, s) {
        middleEllipsizeFilename(effectiveName.ifBlank { s.chatUnnamedFile }, 24)
    }
    val subtitle = remember(effectiveSizeBytes, visual.typeLabel) {
        val sz = formatFileSize(effectiveSizeBytes)
        if (sz.isNotEmpty()) "$sz · ${visual.typeLabel}" else visual.typeLabel
    }
    val canShare = showShareButton && onRemove == null &&
        (effectiveUri.isNotBlank() || !storedPath.isNullOrBlank() || !attachmentId.isNullOrBlank())

    Row(
        modifier = modifier
            .widthIn(min = 176.dp, max = 280.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF17191E))
            .border(1.dp, Color(0xFF282C36), RoundedCornerShape(14.dp))
            .clickable {
                if (onClick != null) {
                    onClick()
                } else {
                    openMediaFileExternally(
                        context = context,
                        uriStr = effectiveUri,
                        mimeType = effectiveMimeType,
                        storedPath = storedPath,
                        attachmentId = attachmentId,
                        fileName = effectiveName,
                        api = api,
                    )
                }
            }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(visual.bgColor)
                .border(1.dp, visual.color.copy(alpha = 0.28f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = visual.badge,
                color = visual.color,
                fontSize = if (visual.badge.length > 3) 9.sp else 10.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayName,
                color = Color(0xFFF2F4F8),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = c.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (onRemove != null) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF262A33))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center,
            ) {
                WalnutIcon(IconKind.Close, tint = c.textSecondary, size = 11.dp)
            }
        } else if (canShare) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF232730))
                    .clickable {
                        shareMediaFileExternally(
                            context = context,
                            uriStr = effectiveUri,
                            mimeType = effectiveMimeType,
                            storedPath = storedPath,
                            attachmentId = attachmentId,
                            fileName = effectiveName,
                            api = api,
                        )
                    }
                    .semantics { contentDescription = s.chatImageShare },
                contentAlignment = Alignment.Center,
            ) {
                WalnutIcon(IconKind.Share, tint = c.textSecondary, size = 14.dp)
            }
        }
    }
}

@Composable
fun FileCardView(
    segment: MessageSegment.File,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    api: WalnutApiClient? = null,
) {
    FileCardView(
        name = segment.name,
        uri = segment.uri,
        mimeType = segment.mimeType,
        sizeBytes = segment.sizeBytes,
        modifier = modifier,
        onRemove = onRemove,
        onClick = onClick,
        storedPath = segment.storedPath,
        attachmentId = segment.attachmentId,
        api = api,
    )
}

/**
 * 圆角图片缩略预览卡（点击全屏查看大图，编辑态可选右上角移除钮）。
 */
@Composable
fun ImageThumbCardView(
    segment: MessageSegment.Image,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    api: WalnutApiClient? = null,
) {
    val context = LocalContext.current
    var bitmap by remember(segment.uri, segment.storedPath, segment.attachmentId, segment.dataBase64) {
        mutableStateOf<ImageBitmap?>(null)
    }
    var showFullScreen by remember { mutableStateOf(false) }

    LaunchedEffect(segment.uri, segment.storedPath, segment.attachmentId, segment.dataBase64, api) {
        bitmap = loadDecodedImageBitmap(
            context = context,
            uriStr = segment.uri,
            dataBase64 = segment.dataBase64,
            maxDim = 640,
            storedPath = segment.storedPath,
            attachmentId = segment.attachmentId,
            api = api,
        )
    }

    val aspect = remember(segment.width, segment.height) {
        if (segment.width > 0 && segment.height > 0) {
            (segment.width.toFloat() / segment.height.toFloat()).coerceIn(0.65f, 1.85f)
        } else {
            1.25f
        }
    }

    Box(
        modifier = modifier
            .widthIn(min = 124.dp, max = 220.dp)
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF17191E))
            .border(1.dp, Color(0xFF2B303B), RoundedCornerShape(14.dp))
            .clickable {
                if (onClick != null) onClick() else showFullScreen = true
            },
    ) {
        val img = bitmap
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = segment.label,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                WalnutIcon(IconKind.Album, tint = Color(0xFF7D8595), size = 24.dp)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = segment.label.ifBlank { LocalWalnutStrings.current.chatPhoto },
                    color = Color(0xFFA8B0BF),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (segment.label.isNotBlank() && img != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.56f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = segment.label,
                    color = Color.White,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (onRemove != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.68f))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center,
            ) {
                WalnutIcon(IconKind.Close, tint = Color.White, size = 11.dp)
            }
        }
    }

    if (showFullScreen) {
        FullScreenImageDialog(
            uri = segment.uri,
            label = segment.label.ifBlank { LocalWalnutStrings.current.chatImagePreview },
            dataBase64 = segment.dataBase64,
            storedPath = segment.storedPath,
            attachmentId = segment.attachmentId,
            api = api,
            onDismiss = { showFullScreen = false },
        )
    }
}

@Composable
fun FullScreenImageDialog(
    uri: String,
    label: String,
    dataBase64: String? = null,
    storedPath: String? = null,
    attachmentId: String? = null,
    api: WalnutApiClient? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val s = LocalWalnutStrings.current
    val scope = rememberCoroutineScope()
    // 打开瞬间先用气泡里已解码的缩略图铺底（对标 Claude/微信：永远不先闪错误态）
    var bitmap by remember(uri, storedPath, attachmentId, dataBase64) {
        mutableStateOf(peekCachedImageBitmap(uri, dataBase64, storedPath, attachmentId))
    }
    var loading by remember(uri, storedPath, attachmentId, dataBase64) { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    // 手势状态：手指按着时跟手（snap），松手后弹簧回位
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var gestureActive by remember { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }
    val spec: AnimationSpec<Float> = if (gestureActive) snap() else spring(stiffness = Spring.StiffnessMediumLow)
    val shownScale by animateFloatAsState(scale, spec, label = "viewerScale")
    val shownX by animateFloatAsState(offset.x, spec, label = "viewerX")
    val shownY by animateFloatAsState(offset.y, spec, label = "viewerY")
    val shownDragY by animateFloatAsState(dragY, spec, label = "viewerDragY")
    val dragProgress = (abs(shownDragY) / 900f).coerceIn(0f, 1f)

    LaunchedEffect(uri, storedPath, attachmentId, dataBase64, api) {
        val hd = loadDecodedImageBitmap(
            context = context,
            uriStr = uri,
            dataBase64 = dataBase64,
            maxDim = 2048,
            storedPath = storedPath,
            attachmentId = attachmentId,
            api = api,
        )
        if (hd != null) bitmap = hd
        loading = false
    }

    fun runImageAction(action: suspend (File) -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val file = resolveOriginalImageFile(context, uri, dataBase64, storedPath, attachmentId, api)
            if (file == null) showFileOpenToast(context, s.chatImageLoadFailed) else action(file)
            busy = false
        }
    }
    val onShare = {
        runImageAction { file ->
            if (!shareImageFile(context, file)) showFileOpenToast(context, s.toastFileShareFailed)
        }
    }
    val onSave = {
        runImageAction { file ->
            when {
                saveImageToGallery(context, file) -> showFileOpenToast(context, s.toastImageSaved)
                // Android 8/9 无存储权限：退化为系统分享面板，用户可选「保存到相册/文件」
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && shareImageFile(context, file) -> Unit
                else -> showFileOpenToast(context, s.toastImageSaveFailed)
            }
        }
    }
    val onCopy = {
        runImageAction { file ->
            when {
                !copyImageToClipboard(context, file) -> showFileOpenToast(context, s.toastImageCopyFailed)
                // Android 13+ 系统自带「已复制」提示，不重复弹
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> showFileOpenToast(context, s.toastImageCopied)
            }
        }
    }

    Dialog(
        onDismissRequest = { if (showSheet) showSheet = false else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 下拉时背景逐渐变透明，露出聊天页，用户直觉知道「松手就关了」
                .background(Color.Black.copy(alpha = 0.96f * (1f - dragProgress)))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        ) {
            val img = bitmap
            if (img != null) {
                Image(
                    bitmap = img,
                    contentDescription = label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        // 单击关闭、双击在点击处放大/还原、长按弹操作菜单
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { onDismiss() },
                                onDoubleTap = { tap ->
                                    if (scale > 1.05f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        val target = 2.5f
                                        val center = Offset(size.width / 2f, size.height / 2f)
                                        scale = target
                                        offset = clampViewerOffset((center - tap) * (target - 1f), target, size)
                                    }
                                },
                                onLongPress = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showSheet = true
                                },
                            )
                        }
                        // 双指缩放 / 放大后拖动（不出边界）/ 原尺寸时上下滑关闭
                        .pointerInput(Unit) {
                            val slop = viewConfiguration.touchSlop
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                var dismissing = false
                                var transforming = false
                                var acc = Offset.Zero
                                do {
                                    val event = awaitPointerEvent()
                                    val pressed = event.changes.count { it.pressed }
                                    val zoom = event.calculateZoom()
                                    val pan = event.calculatePan()
                                    if (!dismissing && (pressed >= 2 || scale > 1f)) {
                                        transforming = true
                                        gestureActive = true
                                        val next = (scale * zoom).coerceIn(1f, 5f)
                                        scale = next
                                        offset = if (next > 1f) clampViewerOffset(offset + pan, next, size) else Offset.Zero
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    } else if (!transforming && pressed == 1) {
                                        acc += pan
                                        if (!dismissing && abs(acc.y) > slop && abs(acc.y) > abs(acc.x)) {
                                            dismissing = true
                                            gestureActive = true
                                        }
                                        if (dismissing) {
                                            dragY += pan.y
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                                gestureActive = false
                                if (dismissing) {
                                    if (abs(dragY) > size.height * 0.12f) onDismiss() else dragY = 0f
                                }
                                if (scale < 1.02f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                }
                            }
                        }
                        .graphicsLayer {
                            // 下拉时图片跟手并轻微缩小（微信 / iOS 相册同款手感）
                            val shrink = 1f - 0.25f * dragProgress
                            scaleX = shownScale * shrink
                            scaleY = shownScale * shrink
                            translationX = shownX
                            translationY = shownY + shownDragY
                        },
                )
            } else if (!loading) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WalnutIcon(IconKind.Album, tint = Color(0xFF9CA3AF), size = 36.dp)
                    Text(label, color = Color(0xFFE5E7EB), fontSize = 14.sp)
                    Text(s.chatImageLoadFailed, color = Color(0xFF9CA3AF), fontSize = 12.sp)
                }
            }

            // 加载中：没底图时居中转圈；有底图时不打扰，高清图到了直接替换
            if ((loading && bitmap == null) || busy) {
                CircularProgressIndicator(
                    color = Color.White.copy(alpha = 0.85f),
                    strokeWidth = 2.dp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(28.dp),
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .graphicsLayer { alpha = (1f - dragProgress * 3f).coerceIn(0f, 1f) }
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                val actionsEnabled = bitmap != null && !busy
                ViewerActionButton(IconKind.Share, s.chatImageShare, actionsEnabled, onShare)
                Spacer(Modifier.width(10.dp))
                ViewerActionButton(IconKind.Download, s.chatImageSave, actionsEnabled, onSave)
                Spacer(Modifier.width(10.dp))
                ViewerActionButton(IconKind.Close, null, true, onDismiss)
            }

            // 长按操作菜单：底部弹出，点空白或返回键收起
            AnimatedVisibility(visible = showSheet, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { showSheet = false },
                )
            }
            AnimatedVisibility(
                visible = showSheet,
                enter = slideInVertically { it },
                exit = slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                        .background(Color(0xFF1C1E24))
                        .navigationBarsPadding()
                        .padding(vertical = 6.dp),
                ) {
                    val enabled = bitmap != null && !busy
                    ViewerSheetRow(IconKind.Share, s.chatImageShare, enabled) { showSheet = false; onShare() }
                    ViewerSheetRow(IconKind.Download, s.chatImageSave, enabled) { showSheet = false; onSave() }
                    ViewerSheetRow(IconKind.Copy, s.chatImageCopy, enabled) { showSheet = false; onCopy() }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(Color(0xFF14161B)),
                    )
                    Text(
                        text = s.cancel,
                        color = Color(0xFFE5E7EB),
                        fontSize = 15.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSheet = false }
                            .padding(vertical = 15.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

private fun clampViewerOffset(o: Offset, s: Float, size: IntSize): Offset {
    val maxX = size.width * (s - 1f) / 2f
    val maxY = size.height * (s - 1f) / 2f
    return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
}

private fun copyImageToClipboard(context: Context, file: File): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
    cm.setPrimaryClip(ClipData.newUri(context.contentResolver, "image", uri))
    true
}.getOrDefault(false)

@Composable
private fun ViewerSheetRow(icon: IconKind, text: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        val tint = if (enabled) Color(0xFFF2F4F8) else Color(0xFFF2F4F8).copy(alpha = 0.35f)
        WalnutIcon(icon, tint = tint, size = 19.dp)
        Text(text, color = tint, fontSize = 15.sp)
    }
}

@Composable
private fun ViewerActionButton(
    icon: IconKind,
    description: String?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Color(0xFF22252D))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { if (description != null) contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        WalnutIcon(
            icon,
            tint = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
            size = if (icon == IconKind.Close) 15.dp else 17.dp,
        )
    }
}

/**
 * 聊天气泡内的有序行内混排媒体渲染：
 * - 若消息仅包含媒体（无正文文字），直接展示圆角图片预览卡 / FileCardView；
 * - 若为图文/文件句内混排（如「你看这个 [图1]，和 [PDF] 对比」），使用 Compose InlineTextContent
 *   按原 segments 顺序渲染 ~22dp 行内缩略芯片（点击可全屏看图或打开文件）。
 */
@Composable
fun InlineSegmentsBubbleContent(
    segments: List<MessageSegment>,
    textColor: Color = Color.White,
    modifier: Modifier = Modifier,
    api: WalnutApiClient? = null,
) {
    val context = LocalContext.current
    val s = LocalWalnutStrings.current
    var previewImage by remember { mutableStateOf<MessageSegment.Image?>(null) }

    val hasText = remember(segments) { segments.any { it is MessageSegment.Text && it.text.isNotBlank() } }
    val mediaOnly = remember(segments) { segments.filter { it !is MessageSegment.Text } }

    if (!hasText && mediaOnly.isNotEmpty()) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            mediaOnly.forEach { seg ->
                when (seg) {
                    is MessageSegment.Image -> ImageThumbCardView(
                        segment = seg,
                        onClick = { previewImage = seg },
                        api = api,
                    )
                    is MessageSegment.File -> FileCardView(segment = seg, api = api)
                    is MessageSegment.Text -> Unit
                }
            }
        }
    } else {
        val inlineMap = remember(segments, s, api) { mutableMapOf<String, InlineTextContent>() }
        val annotated = remember(segments, s, api) {
            buildAnnotatedString {
                segments.forEachIndexed { idx, seg ->
                    when (seg) {
                        is MessageSegment.Text -> append(seg.text)
                        is MessageSegment.Image -> {
                            val key = "seg_img_$idx"
                            val label = seg.label.ifBlank { s.chatPhoto }.take(10)
                            val approxSp = (34 + label.length * 10).coerceIn(58, 136).sp
                            inlineMap[key] = InlineTextContent(
                                placeholder = Placeholder(
                                    width = approxSp,
                                    height = 23.sp,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                            ) {
                                InlineImagePillChip(
                                    segment = seg,
                                    api = api,
                                    onClick = { previewImage = seg },
                                )
                            }
                            appendInlineContent(key, "[${s.chatPhoto}]")
                        }
                        is MessageSegment.File -> {
                            val key = "seg_file_$idx"
                            val shortName = middleEllipsizeFilename(seg.name.ifBlank { s.chatFile }, 12)
                            val approxSp = (40 + shortName.length * 8.5f).toInt().coerceIn(68, 152).sp
                            inlineMap[key] = InlineTextContent(
                                placeholder = Placeholder(
                                    width = approxSp,
                                    height = 23.sp,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                            ) {
                                InlineFilePillChip(
                                    segment = seg,
                                    onClick = {
                                        openMediaFileExternally(
                                            context = context,
                                            uriStr = seg.uri,
                                            mimeType = seg.mimeType,
                                            storedPath = seg.storedPath,
                                            attachmentId = seg.attachmentId,
                                            fileName = seg.name,
                                            api = api,
                                        )
                                    },
                                )
                            }
                            appendInlineContent(key, "[${s.chatFile}]")
                        }
                    }
                }
            }
        }

        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = annotated,
                inlineContent = inlineMap,
                style = TextStyle(
                    color = textColor,
                    fontSize = 15.sp,
                    lineHeight = 25.sp,
                ),
            )
        }
    }

    val activeImg = previewImage
    if (activeImg != null) {
        FullScreenImageDialog(
            uri = activeImg.uri,
            label = activeImg.label.ifBlank { s.chatImagePreview },
            dataBase64 = activeImg.dataBase64,
            storedPath = activeImg.storedPath,
            attachmentId = activeImg.attachmentId,
            api = api,
            onDismiss = { previewImage = null },
        )
    }
}

@Composable
private fun InlineImagePillChip(
    segment: MessageSegment.Image,
    api: WalnutApiClient? = null,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    var thumb by remember(segment.uri, segment.storedPath, segment.attachmentId, segment.dataBase64) {
        mutableStateOf<ImageBitmap?>(null)
    }
    LaunchedEffect(segment.uri, segment.storedPath, segment.attachmentId, segment.dataBase64, api) {
        thumb = loadDecodedImageBitmap(
            context = context,
            uriStr = segment.uri,
            dataBase64 = segment.dataBase64,
            maxDim = 96,
            storedPath = segment.storedPath,
            attachmentId = segment.attachmentId,
            api = api,
        )
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 2.dp, vertical = 0.5.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color.Black.copy(alpha = 0.28f))
            .border(0.8.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(7.dp))
            .clickable { onClick() }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val bmp = thumb
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = segment.label,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(16.dp)
                    .clip(RoundedCornerShape(4.dp)),
            )
        } else {
            WalnutIcon(IconKind.Album, tint = Color.White.copy(alpha = 0.85f), size = 12.dp)
        }
        Text(
            text = segment.label.ifBlank { LocalWalnutStrings.current.chatPhoto },
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun InlineFilePillChip(
    segment: MessageSegment.File,
    onClick: () -> Unit,
) {
    val s = LocalWalnutStrings.current
    val visual = remember(segment.name, segment.mimeType, s) {
        resolveFileTypeVisual(segment.name, segment.mimeType, s)
    }
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 2.dp, vertical = 0.5.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color.Black.copy(alpha = 0.28f))
            .border(0.8.dp, visual.color.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
            .clickable { onClick() }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(visual.bgColor)
                .padding(horizontal = 3.dp, vertical = 0.5.dp),
        ) {
            Text(
                text = visual.badge.take(3),
                color = visual.color,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        Text(
            text = middleEllipsizeFilename(segment.name.ifBlank { s.chatFile }, 12),
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
