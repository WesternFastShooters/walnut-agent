package ai.pieto.app.ui.chat

import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.model.MessageSegment
import ai.pieto.app.ui.theme.LocalPietoColors
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID

const val INLINE_OBJECT_CHAR: Char = '\uFFFC'

/**
 * 行内混排媒体输入框状态控制器：
 * - 通过单字符 `\uFFFC` 占位映射到有序 [attachments] 列表，兼容中文拼音 IME 组合态（Composing Region）；
 * - 光标处精准插入图片/文件芯片，Backspace 可一键整块删去芯片；
 * - [exportSegments] 原样按光标混排顺序导出 `List<MessageSegment>`。
 */
@Stable
class InlineMediaComposerController {
    var fieldValue by mutableStateOf(TextFieldValue(""))
        private set

    val attachments = mutableStateListOf<MessageSegment>()

    val canSend: Boolean
        get() = attachments.isNotEmpty() || fieldValue.text.replace(INLINE_OBJECT_CHAR.toString(), "").isNotBlank()

    fun insertImage(
        uri: String,
        mimeType: String = "image/jpeg",
        label: String = "图片",
        width: Int = 0,
        height: Int = 0,
    ) {
        val idx = attachments.count { it is MessageSegment.Image } + 1
        val cleanLabel = label.ifBlank { "图$idx" }
        insertSegmentAtCursor(
            MessageSegment.Image(
                id = "img-${UUID.randomUUID().toString().take(8)}",
                uri = uri,
                mimeType = mimeType,
                label = cleanLabel,
                width = width,
                height = height,
            ),
        )
    }

    fun insertFile(
        uri: String,
        name: String,
        mimeType: String = "application/octet-stream",
        sizeBytes: Long = 0L,
    ) {
        insertSegmentAtCursor(
            MessageSegment.File(
                id = "file-${UUID.randomUUID().toString().take(8)}",
                uri = uri,
                name = name.ifBlank { "文件" },
                mimeType = mimeType,
                sizeBytes = sizeBytes,
            ),
        )
    }

    fun insertSegmentAtCursor(segment: MessageSegment) {
        val text = fieldValue.text
        val start = fieldValue.selection.min.coerceIn(0, text.length)
        val end = fieldValue.selection.max.coerceIn(start, text.length)

        // If user selected a range containing existing chips, remove those chips first
        val chipsBeforeStart = countPlaceholders(text, 0, start)
        val chipsInSelection = countPlaceholders(text, start, end)
        repeat(chipsInSelection) {
            if (chipsBeforeStart < attachments.size) {
                attachments.removeAt(chipsBeforeStart)
            }
        }

        val insertIdx = chipsBeforeStart.coerceIn(0, attachments.size)
        attachments.add(insertIdx, segment)

        val newText = text.substring(0, start) + INLINE_OBJECT_CHAR + text.substring(end)
        val newCursor = start + 1
        fieldValue = TextFieldValue(
            text = newText,
            selection = TextRange(newCursor),
            composition = null,
        )
    }

    fun onValueChange(next: TextFieldValue) {
        val oldText = fieldValue.text
        val newText = next.text
        if (oldText == newText) {
            fieldValue = next
            return
        }

        val oldPositions = placeholderPositions(oldText)
        val newPositions = placeholderPositions(newText)

        if (newPositions.size == oldPositions.size) {
            fieldValue = next
            return
        }

        if (newPositions.size < oldPositions.size) {
            // Determine which placeholder indices survived via longest common prefix + suffix
            var prefix = 0
            val minLen = minOf(oldText.length, newText.length)
            while (prefix < minLen && oldText[prefix] == newText[prefix]) {
                prefix++
            }
            var suffix = 0
            while (
                suffix < (minLen - prefix) &&
                oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
            ) {
                suffix++
            }

            val removedStart = prefix
            val removedEnd = (oldText.length - suffix).coerceAtLeast(removedStart)
            val kept = ArrayList<MessageSegment>(newPositions.size)
            for ((idx, pos) in oldPositions.withIndex()) {
                if (idx >= attachments.size) break
                if (pos < removedStart || pos >= removedEnd) {
                    kept.add(attachments[idx])
                }
            }
            // Fallback alignment if counts still differ
            while (kept.size > newPositions.size) kept.removeAt(kept.lastIndex)
            attachments.clear()
            attachments.addAll(kept)
            fieldValue = next
            return
        }

        // User somehow pasted raw \uFFFC without attachments: strip stray \uFFFC chars cleanly
        val stripped = stripExtraPlaceholders(newText, attachments.size)
        val clampedStart = next.selection.start.coerceIn(0, stripped.length)
        val clampedEnd = next.selection.end.coerceIn(0, stripped.length)
        fieldValue = next.copy(
            text = stripped,
            selection = TextRange(clampedStart, clampedEnd),
            composition = null,
        )
    }

    fun removeAttachmentAt(attachmentIndex: Int) {
        if (attachmentIndex !in attachments.indices) return
        val positions = placeholderPositions(fieldValue.text)
        attachments.removeAt(attachmentIndex)
        if (attachmentIndex in positions.indices) {
            val pos = positions[attachmentIndex]
            val oldText = fieldValue.text
            val newText = oldText.removeRange(pos, pos + 1)
            val cur = fieldValue.selection.start
            val nextCur = (if (cur > pos) cur - 1 else cur).coerceIn(0, newText.length)
            fieldValue = TextFieldValue(
                text = newText,
                selection = TextRange(nextCur),
                composition = null,
            )
        }
    }

    fun exportSegments(): List<MessageSegment> {
        val text = fieldValue.text
        val out = mutableListOf<MessageSegment>()
        val buf = StringBuilder()
        var chipIdx = 0
        for (ch in text) {
            if (ch == INLINE_OBJECT_CHAR) {
                if (buf.isNotEmpty()) {
                    out.add(MessageSegment.Text(buf.toString()))
                    buf.setLength(0)
                }
                if (chipIdx < attachments.size) {
                    out.add(attachments[chipIdx])
                    chipIdx++
                }
            } else {
                buf.append(ch)
            }
        }
        if (buf.isNotEmpty()) {
            out.add(MessageSegment.Text(buf.toString()))
        }
        return out
    }

    fun exportPlainText(): String =
        fieldValue.text.replace(INLINE_OBJECT_CHAR.toString(), "").trim()

    fun clear() {
        fieldValue = TextFieldValue("")
        attachments.clear()
    }

    private fun countPlaceholders(text: String, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to.coerceAtMost(text.length)) {
            if (text[i] == INLINE_OBJECT_CHAR) c++
        }
        return c
    }

    private fun placeholderPositions(text: String): List<Int> {
        val out = ArrayList<Int>()
        for (i in text.indices) {
            if (text[i] == INLINE_OBJECT_CHAR) out.add(i)
        }
        return out
    }

    private fun stripExtraPlaceholders(text: String, maxPlaceholders: Int): String {
        val sb = StringBuilder(text.length)
        var seen = 0
        for (ch in text) {
            if (ch == INLINE_OBJECT_CHAR) {
                if (seen < maxPlaceholders) {
                    sb.append(ch)
                    seen++
                }
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}

@Composable
fun rememberInlineMediaComposerController(): InlineMediaComposerController =
    remember { InlineMediaComposerController() }

/**
 * 将输入框内单字符 `\uFFFC` 映射为句内紧凑彩色芯片文本（严格单调 OffsetMapping，不干扰中文 IME）。
 */
private class InlineChipVisualTransformation(
    private val attachments: List<MessageSegment>,
    private val imageBg: Color,
    private val imageFg: Color,
    private val fileBg: Color,
    private val fileFg: Color,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val orig = text.text
        if (!orig.contains(INLINE_OBJECT_CHAR)) {
            return TransformedText(text, OffsetMapping.Identity)
        }

        val origLen = orig.length
        val origToTrans = IntArray(origLen + 1)
        val transToOrigList = ArrayList<Int>(origLen + attachments.size * 12 + 4)

        var chipIdx = 0
        var transCursor = 0

        val built = buildAnnotatedString {
            for (i in 0 until origLen) {
                origToTrans[i] = transCursor
                val ch = orig[i]
                if (ch == INLINE_OBJECT_CHAR && chipIdx < attachments.size) {
                    val seg = attachments[chipIdx++]
                    val (label, bg, fg) = when (seg) {
                        is MessageSegment.Image -> Triple(
                            " ▣ ${seg.label.ifBlank { "图片" }.take(8)} ",
                            imageBg,
                            imageFg,
                        )
                        is MessageSegment.File -> Triple(
                            " ▤ ${middleEllipsizeFilename(seg.name.ifBlank { "文件" }, 10)} ",
                            fileBg,
                            fileFg,
                        )
                        is MessageSegment.Text -> Triple(" ", imageBg, imageFg)
                    }
                    withStyle(
                        SpanStyle(
                            color = fg,
                            background = bg,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    ) {
                        append(label)
                    }
                    val len = label.length
                    for (k in 0 until len) {
                        // First half maps before placeholder, second half maps after placeholder
                        transToOrigList.add(if (k == 0) i else i + 1)
                    }
                    transCursor += len
                } else {
                    append(ch)
                    transToOrigList.add(i)
                    transCursor += 1
                }
            }
        }

        origToTrans[origLen] = transCursor
        transToOrigList.add(origLen)
        val transLen = transCursor

        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                origToTrans[offset.coerceIn(0, origLen)]

            override fun transformedToOriginal(offset: Int): Int =
                transToOrigList[offset.coerceIn(0, transLen)]
        }

        return TransformedText(built, mapping)
    }
}

/**
 * 行内混排媒体输入框组件：
 * - 句内 `\uFFFC` 处渲染高亮行内芯片，支持 Backspace 整块删除与中文 IME；
 * - 当存在已插入媒体时，在输入上方自动展开一行极简 ~22dp 圆角微缩图芯片条（点击可预览大图 / 打开文件 / 点 × 移除）。
 */
@Composable
fun InlineMediaComposer(
    controller: InlineMediaComposerController,
    placeholder: String,
    onSend: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalPietoColors.current
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    var previewImage by remember { mutableStateOf<MessageSegment.Image?>(null) }

    val snapshotList = controller.attachments.toList()
    val visualTransformation = remember(snapshotList, c.accent.primary) {
        InlineChipVisualTransformation(
            attachments = snapshotList,
            imageBg = c.accent.primary.copy(alpha = 0.28f),
            imageFg = Color(0xFFEAF3FF),
            fileBg = Color(0xFF2B2F3A),
            fileFg = Color(0xFFE4E8F0),
        )
    }

    val style = TextStyle(
        color = c.textPrimary,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (controller.attachments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                controller.attachments.forEachIndexed { idx, seg ->
                    when (seg) {
                        is MessageSegment.Image -> ComposerImageChip(
                            segment = seg,
                            onPreview = { previewImage = seg },
                            onRemove = { controller.removeAttachmentAt(idx) },
                        )
                        is MessageSegment.File -> ComposerFileChip(
                            segment = seg,
                            onPreview = { openMediaFileExternally(context, seg.uri, seg.mimeType) },
                            onRemove = { controller.removeAttachmentAt(idx) },
                        )
                        is MessageSegment.Text -> Unit
                    }
                }
            }
        }

        BasicTextField(
            value = controller.fieldValue,
            onValueChange = { controller.onValueChange(it) },
            textStyle = style,
            cursorBrush = SolidColor(c.accent.light),
            visualTransformation = visualTransformation,
            singleLine = false,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 24.dp)
                .onFocusChanged { fs ->
                    focused = fs.isFocused
                    if (fs.isFocused) onFocused()
                },
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (controller.fieldValue.text.isEmpty() && !focused) {
                        Text(
                            text = placeholder,
                            style = style.copy(color = c.textPlaceholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )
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
private fun ComposerImageChip(
    segment: MessageSegment.Image,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    var thumb by remember(segment.uri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(segment.uri) {
        thumb = loadDecodedImageBitmap(context, segment.uri, segment.dataBase64, maxDim = 96)
    }

    Row(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF252832))
            .border(0.8.dp, Color(0xFF394050), RoundedCornerShape(8.dp))
            .clickable { onPreview() }
            .padding(start = 4.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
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
            PietoIcon(IconKind.Album, tint = Color(0xFF9FB7D9), size = 12.dp)
        }
        Text(
            text = segment.label.ifBlank { "图片" }.take(10),
            color = Color(0xFFE5EAF2),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3F4D))
                .clickable { onRemove() },
            contentAlignment = Alignment.Center,
        ) {
            PietoIcon(IconKind.Close, tint = Color(0xFFD4D8E0), size = 8.dp)
        }
    }
}

@Composable
private fun ComposerFileChip(
    segment: MessageSegment.File,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    val visual = remember(segment.name, segment.mimeType) {
        resolveFileTypeVisual(segment.name, segment.mimeType)
    }

    Row(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF252832))
            .border(0.8.dp, visual.color.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
            .clickable { onPreview() }
            .padding(start = 5.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = visual.badge.take(3),
            color = visual.color,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = middleEllipsizeFilename(segment.name.ifBlank { "文件" }, 12),
            color = Color(0xFFE5EAF2),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3F4D))
                .clickable { onRemove() },
            contentAlignment = Alignment.Center,
        ) {
            PietoIcon(IconKind.Close, tint = Color(0xFFD4D8E0), size = 8.dp)
        }
    }
}

/**
 * 从系统相册/文件选择器返回的 Uri 读取元数据（文件名、大小、MIME、图片宽高）。
 */
data class ResolvedMediaMeta(
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int = 0,
    val height: Int = 0,
)

fun resolvePickedUriMeta(context: Context, uri: Uri, isImage: Boolean): ResolvedMediaMeta {
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: if (isImage) "图片" else "文件"
    var size = 0L
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        ?: if (isImage) "image/jpeg" else "application/octet-stream"

    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val qName = cursor.getString(nameIdx)
                        if (!qName.isNullOrBlank()) name = qName
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
    }

    var w = 0
    var h = 0
    if (isImage) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            w = opts.outWidth.coerceAtLeast(0)
            h = opts.outHeight.coerceAtLeast(0)
        }
    }

    return ResolvedMediaMeta(
        displayName = name,
        mimeType = mime,
        sizeBytes = size,
        width = w,
        height = h,
    )
}
