package ai.pieto.app.ui.chat

import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.model.MessageSegment
import ai.pieto.app.ui.theme.LocalPietoColors
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private object ImageBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(24) {}

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) {
        cache.put(key, bmp)
    }
}

suspend fun loadDecodedImageBitmap(
    context: Context,
    uriStr: String,
    dataBase64: String? = null,
    maxDim: Int = 720,
): ImageBitmap? = withContext(Dispatchers.IO) {
    val cacheKey = "${uriStr.ifBlank { dataBase64?.take(32).orEmpty() }}@$maxDim"
    ImageBitmapCache.get(cacheKey)?.let { return@withContext it.asImageBitmap() }

    val bmp: Bitmap? = runCatching {
        if (uriStr.isNotBlank()) {
            decodeFromUri(context, uriStr, maxDim)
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

fun resolveFileTypeVisual(fileName: String, mimeType: String = ""): FileTypeVisual {
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = mimeType.lowercase(Locale.ROOT)
    return when {
        ext == "pdf" || mime.contains("pdf") ->
            FileTypeVisual("PDF", "PDF 文档", Color(0xFFF87171), Color(0x2AEF4444))
        ext in setOf("doc", "docx", "rtf", "pages") || mime.contains("word") ->
            FileTypeVisual("DOC", "Word 文档", Color(0xFF60A5FA), Color(0x2A3B82F6))
        ext in setOf("xls", "xlsx", "csv", "numbers") || mime.contains("spreadsheet") || mime.contains("csv") ->
            FileTypeVisual("XLS", "表格文件", Color(0xFF34D399), Color(0x2A10B981))
        ext in setOf("ppt", "pptx", "key") ->
            FileTypeVisual("PPT", "演示文稿", Color(0xFFFB923C), Color(0x2AF97316))
        ext in setOf("md", "markdown", "txt", "log") || mime.startsWith("text/plain") ->
            FileTypeVisual("MD", if (ext == "md") "Markdown" else "纯文本", Color(0xFF93C5FD), Color(0x2660A5FA))
        ext in setOf("kt", "java", "ts", "tsx", "js", "mjs", "cjs", "py", "go", "rs", "c", "cpp", "h", "swift", "json", "yaml", "yml", "xml", "html", "css", "sql", "sh") ->
            FileTypeVisual(ext.uppercase(Locale.ROOT).take(4), "代码文件", Color(0xFFC084FC), Color(0x2AA855F7))
        ext in setOf("zip", "tar", "gz", "tgz", "7z", "rar", "bz2") || mime.contains("zip") ->
            FileTypeVisual("ZIP", "压缩包", Color(0xFFFBBF24), Color(0x2AF59E0B))
        ext in setOf("mp3", "wav", "m4a", "aac", "ogg", "flac") || mime.startsWith("audio/") ->
            FileTypeVisual("AUD", "音频文件", Color(0xFF38BDF8), Color(0x2A0EA5E9))
        ext in setOf("mp4", "mov", "mkv", "webm", "avi") || mime.startsWith("video/") ->
            FileTypeVisual("VID", "视频文件", Color(0xFF818CF8), Color(0x2A6366F1))
        ext in setOf("png", "jpg", "jpeg", "webp", "gif", "heic") || mime.startsWith("image/") ->
            FileTypeVisual("IMG", "图片文件", Color(0xFF2DD4BF), Color(0x2A14B8A6))
        else ->
            FileTypeVisual(
                badge = if (ext.isNotBlank()) ext.uppercase(Locale.ROOT).take(4) else "FILE",
                typeLabel = "本地文件",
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

fun openMediaFileExternally(context: Context, uriStr: String, mimeType: String? = null): Boolean {
    if (uriStr.isBlank()) return false
    return runCatching {
        val uri = Uri.parse(uriStr)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (!mimeType.isNullOrBlank()) {
                setDataAndType(uri, mimeType)
            } else {
                data = uri
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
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
) {
    val c = LocalPietoColors.current
    val context = LocalContext.current
    val visual = remember(name, mimeType) { resolveFileTypeVisual(name, mimeType) }
    val displayName = remember(name) { middleEllipsizeFilename(name.ifBlank { "未命名文件" }, 24) }
    val subtitle = remember(sizeBytes, visual.typeLabel) {
        val sz = formatFileSize(sizeBytes)
        if (sz.isNotEmpty()) "$sz · ${visual.typeLabel}" else visual.typeLabel
    }

    Row(
        modifier = modifier
            .widthIn(min = 176.dp, max = 264.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF17191E))
            .border(1.dp, Color(0xFF282C36), RoundedCornerShape(14.dp))
            .clickable {
                if (onClick != null) {
                    onClick()
                } else {
                    openMediaFileExternally(context, uri, mimeType)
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
                PietoIcon(IconKind.Close, tint = c.textSecondary, size = 11.dp)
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
) {
    FileCardView(
        name = segment.name,
        uri = segment.uri,
        mimeType = segment.mimeType,
        sizeBytes = segment.sizeBytes,
        modifier = modifier,
        onRemove = onRemove,
        onClick = onClick,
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
) {
    val context = LocalContext.current
    var bitmap by remember(segment.uri, segment.dataBase64) { mutableStateOf<ImageBitmap?>(null) }
    var showFullScreen by remember { mutableStateOf(false) }

    LaunchedEffect(segment.uri, segment.dataBase64) {
        bitmap = loadDecodedImageBitmap(context, segment.uri, segment.dataBase64, maxDim = 640)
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
                PietoIcon(IconKind.Album, tint = Color(0xFF7D8595), size = 24.dp)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = segment.label.ifBlank { "图片" },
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
                PietoIcon(IconKind.Close, tint = Color.White, size = 11.dp)
            }
        }
    }

    if (showFullScreen) {
        FullScreenImageDialog(
            uri = segment.uri,
            label = segment.label.ifBlank { "图片预览" },
            dataBase64 = segment.dataBase64,
            onDismiss = { showFullScreen = false },
        )
    }
}

@Composable
fun FullScreenImageDialog(
    uri: String,
    label: String,
    dataBase64: String? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var bitmap by remember(uri, dataBase64) { mutableStateOf<ImageBitmap?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(uri, dataBase64) {
        bitmap = loadDecodedImageBitmap(context, uri, dataBase64, maxDim = 2048)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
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
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                scale = nextScale
                                offset = if (nextScale > 1f) offset + pan else Offset.Zero
                            }
                        }
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y,
                        ),
                )
            } else {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PietoIcon(IconKind.Album, tint = Color(0xFF9CA3AF), size = 36.dp)
                    Text(label, color = Color(0xFFE5E7EB), fontSize = 14.sp)
                    Text("无法加载原图（可能已移出本地相册）", color = Color(0xFF9CA3AF), fontSize = 12.sp)
                }
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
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
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF22252D))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Close, tint = Color.White, size = 15.dp)
                }
            }
        }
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
) {
    val context = LocalContext.current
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
                    )
                    is MessageSegment.File -> FileCardView(segment = seg)
                    is MessageSegment.Text -> Unit
                }
            }
        }
    } else {
        val inlineMap = remember(segments) { mutableMapOf<String, InlineTextContent>() }
        val annotated = remember(segments) {
            buildAnnotatedString {
                segments.forEachIndexed { idx, seg ->
                    when (seg) {
                        is MessageSegment.Text -> append(seg.text)
                        is MessageSegment.Image -> {
                            val key = "seg_img_$idx"
                            val label = seg.label.ifBlank { "图片" }.take(10)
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
                                    onClick = { previewImage = seg },
                                )
                            }
                            appendInlineContent(key, "[图片]")
                        }
                        is MessageSegment.File -> {
                            val key = "seg_file_$idx"
                            val shortName = middleEllipsizeFilename(seg.name.ifBlank { "文件" }, 12)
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
                                    onClick = { openMediaFileExternally(context, seg.uri, seg.mimeType) },
                                )
                            }
                            appendInlineContent(key, "[文件]")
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
            label = activeImg.label.ifBlank { "图片预览" },
            dataBase64 = activeImg.dataBase64,
            onDismiss = { previewImage = null },
        )
    }
}

@Composable
private fun InlineImagePillChip(
    segment: MessageSegment.Image,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    var thumb by remember(segment.uri, segment.dataBase64) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(segment.uri, segment.dataBase64) {
        thumb = loadDecodedImageBitmap(context, segment.uri, segment.dataBase64, maxDim = 96)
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
            PietoIcon(IconKind.Album, tint = Color.White.copy(alpha = 0.85f), size = 12.dp)
        }
        Text(
            text = segment.label.ifBlank { "图片" },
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
    val visual = remember(segment.name, segment.mimeType) {
        resolveFileTypeVisual(segment.name, segment.mimeType)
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
            text = middleEllipsizeFilename(segment.name.ifBlank { "文件" }, 12),
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
