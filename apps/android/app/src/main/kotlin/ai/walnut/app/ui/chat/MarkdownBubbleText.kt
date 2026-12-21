package ai.walnut.app.ui.chat

import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.NativeSelectableText
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import androidx.compose.ui.graphics.toArgb
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.theme.LocalWalnutColors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
    data class CodeFence(val language: String, val code: String) : MdBlock()
    data class BlockQuote(val text: String) : MdBlock()
    data class BulletList(val items: List<MdListItem>) : MdBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock()
    data object Divider : MdBlock()
}

private data class MdListItem(
    val marker: String,
    val text: String,
    val checked: Boolean? = null,
)

private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.+)$")
private val DIVIDER_REGEX = Regex("^(\\s*[-*_]\\s*){3,}$")
private val TASK_ITEM_REGEX = Regex("^\\s*[-*+]\\s+\\[([ xX])]\\s+(.*)$")
private val UNORDERED_ITEM_REGEX = Regex("^\\s*[-*+•]\\s+(.*)$")
private val ORDERED_ITEM_REGEX = Regex("^\\s*(\\d+\\.)\\s+(.*)$")
private val TABLE_SEP_REGEX = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")

private fun splitTableCells(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
    if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length - 1)
    return trimmed.split("|").map { it.trim() }
}

private fun parseMarkdownBlocks(markdown: String): List<MdBlock> {
    val lines = markdown.replace("\r\n", "\n").split("\n")
    val blocks = mutableListOf<MdBlock>()
    var i = 0
    val n = lines.size

    while (i < n) {
        val raw = lines[i]
        val trimmed = raw.trim()

        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // 1. Fenced code block (```lang ... ```)
        if (trimmed.startsWith("```")) {
            val lang = trimmed.removePrefix("```").trim()
            i++
            val buf = StringBuilder()
            while (i < n && !lines[i].trim().startsWith("```")) {
                if (buf.isNotEmpty()) buf.append('\n')
                buf.append(lines[i])
                i++
            }
            if (i < n) i++ // consume closing ```
            blocks.add(MdBlock.CodeFence(language = lang, code = buf.toString()))
            continue
        }

        // 2. Divider (--- / *** / ___)
        if (DIVIDER_REGEX.matches(trimmed)) {
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        // 3. Heading (# .. ######)
        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            blocks.add(MdBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
            i++
            continue
        }

        // 4. Table (header | sep | rows)
        if (trimmed.contains("|") && i + 1 < n && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
            val headers = splitTableCells(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < n) {
                val rLine = lines[i].trim()
                if (rLine.isEmpty() || !rLine.contains("|")) break
                rows.add(splitTableCells(rLine))
                i++
            }
            blocks.add(MdBlock.Table(headers = headers, rows = rows))
            continue
        }

        // 5. Blockquote (> ...)
        if (trimmed.startsWith(">")) {
            val qLines = mutableListOf<String>()
            while (i < n && lines[i].trim().startsWith(">")) {
                qLines.add(lines[i].trim().removePrefix(">").trimStart())
                i++
            }
            blocks.add(MdBlock.BlockQuote(qLines.joinToString("\n")))
            continue
        }

        // 6. Lists (task checklist / unordered / ordered)
        if (TASK_ITEM_REGEX.matches(raw) || UNORDERED_ITEM_REGEX.matches(raw) || ORDERED_ITEM_REGEX.matches(raw)) {
            val items = mutableListOf<MdListItem>()
            while (i < n) {
                val line = lines[i]
                val taskM = TASK_ITEM_REGEX.matchEntire(line)
                val ulM = if (taskM == null) UNORDERED_ITEM_REGEX.matchEntire(line) else null
                val olM = if (taskM == null && ulM == null) ORDERED_ITEM_REGEX.matchEntire(line) else null
                when {
                    taskM != null -> {
                        val isChecked = taskM.groupValues[1].equals("x", ignoreCase = true)
                        items.add(MdListItem(marker = "", text = taskM.groupValues[2], checked = isChecked))
                        i++
                    }
                    ulM != null -> {
                        items.add(MdListItem(marker = "•", text = ulM.groupValues[1], checked = null))
                        i++
                    }
                    olM != null -> {
                        items.add(MdListItem(marker = olM.groupValues[1], text = olM.groupValues[2], checked = null))
                        i++
                    }
                    else -> break
                }
            }
            blocks.add(MdBlock.BulletList(items))
            continue
        }

        // 7. Paragraph
        val pLines = mutableListOf<String>()
        while (i < n) {
            val l = lines[i]
            val lt = l.trim()
            if (lt.isEmpty()) break
            if (lt.startsWith("```") || lt.startsWith(">") || HEADING_REGEX.matches(lt) || DIVIDER_REGEX.matches(lt)) break
            if (TASK_ITEM_REGEX.matches(l) || UNORDERED_ITEM_REGEX.matches(l) || ORDERED_ITEM_REGEX.matches(l)) break
            if (lt.contains("|") && i + 1 < n && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) break
            pLines.add(l)
            i++
        }
        if (pLines.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(pLines.joinToString("\n")))
        } else {
            i++
        }
    }
    return blocks
}

private val INLINE_TOKEN_REGEX = Regex(
    """(`[^`\n]+`)|(\[([^\]\n]+)\]\((https?://[^\s)]+)\))|(\*\*\*([^*\n]+)\*\*\*)|(\*\*([^*\n]+)\*\*)|(__([^_\n]+)__)|(~~([^~\n]+)~~)|(\*([^*\n]+)\*)|(https?://[^\s<>"')\]\u3000-\u303F\uFF00-\uFFEF]+)""",
)

private fun parseInlineMarkdown(
    text: String,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeColor: Color,
    boldColor: Color,
    strikeColor: Color,
): AnnotatedString {
    return buildAnnotatedString {
        var cursor = 0
        for (match in INLINE_TOKEN_REGEX.findAll(text)) {
            val range = match.range
            if (range.first > cursor) {
                append(text.substring(cursor, range.first))
            }

            val codeGroup = match.groups[1]?.value
            val mdLinkLabel = match.groups[3]?.value
            val mdLinkUrl = match.groups[4]?.value
            val boldItalic = match.groups[6]?.value
            val boldStar = match.groups[8]?.value
            val boldUnder = match.groups[10]?.value
            val strike = match.groups[12]?.value
            val italic = match.groups[14]?.value
            val bareUrl = match.groups[15]?.value

            when {
                codeGroup != null -> {
                    val inner = codeGroup.removePrefix("`").removeSuffix("`")
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = inlineCodeColor,
                            background = inlineCodeBg,
                        ),
                    ) {
                        append(" $inner ")
                    }
                }
                mdLinkLabel != null && mdLinkUrl != null -> {
                    withLink(
                        LinkAnnotation.Url(
                            url = mdLinkUrl,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                    fontWeight = FontWeight.Medium,
                                ),
                            ),
                        ),
                    ) {
                        append(mdLinkLabel)
                    }
                }
                boldItalic != null -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                        append(boldItalic)
                    }
                }
                boldStar != null -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor)) {
                        append(boldStar)
                    }
                }
                boldUnder != null -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor)) {
                        append(boldUnder)
                    }
                }
                strike != null -> {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = strikeColor)) {
                        append(strike)
                    }
                }
                italic != null -> {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(italic)
                    }
                }
                bareUrl != null -> {
                    withLink(
                        LinkAnnotation.Url(
                            url = bareUrl,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ),
                        ),
                    ) {
                        append(bareUrl)
                    }
                }
                else -> append(match.value)
            }

            cursor = range.last + 1
        }
        if (cursor < text.length) {
            append(text.substring(cursor))
        }
    }
}

/**
 * 完整纯 Compose Markdown 渲染组件：
 * - 支持 H1–H6、段落、加粗/斜体/删除线/行内代码/可点击链接、无序/有序/任务清单、引用块、分割线、横向可滚表格；
 * - 围栏代码块自动分发：
 *   - `mermaid` -> [MermaidBubbleCard]
 *   - `html` / `html-widget` / `generative-ui` -> [HtmlWidgetBubbleCard]
 *   - 其他语言 -> [CodeHighlighterBlock]
 */
@Composable
fun MarkdownBubbleText(
    markdown: String,
    textColor: Color = LocalWalnutColors.current.textBubble,
    modifier: Modifier = Modifier,
    selectable: Boolean = true,
) {
    val c = LocalWalnutColors.current
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val headingColor = if (textColor == c.textBubble) c.textPrimary else textColor
    val boldColor = headingColor
    val strikeColor = if (c.isDark) Color(0xFF9096A4) else c.textMuted
    val linkColor = c.blueHighlight
    val inlineCodeBg = if (c.isDark) Color(0xFF151820) else c.surfaceElevated
    val inlineCodeFg = if (c.isDark) Color(0xFF9CD1FF) else c.blueHighlight
    val dividerColor = if (c.isDark) Color(0xFF333742) else c.hairlineStrong
    val quoteBg = if (c.isDark) Color(0xFF1A1D24) else c.surfaceCard
    val quoteTextColor = if (c.isDark) Color(0xFFC8CDD8) else c.textSecondary
    val quoteBoldColor = if (c.isDark) Color.White else c.textPrimary
    val quoteAccent = if (c.isDark) c.accent.light.copy(alpha = 0.8f) else c.accent.primary.copy(alpha = 0.85f)
    val bulletColor = if (c.isDark) c.accent.light else c.accent.primary
    val checkboxBorder = if (c.isDark) Color(0xFF5A6170) else c.textMuted

    val renderBlocks: @Composable () -> Unit = {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> {
                        val (size, weight) = when (block.level) {
                            1 -> 18.sp to FontWeight.Bold
                            2 -> 16.5.sp to FontWeight.SemiBold
                            3 -> 15.5.sp to FontWeight.SemiBold
                            else -> 14.5.sp to FontWeight.SemiBold
                        }
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg, boldColor, strikeColor) {
                            parseInlineMarkdown(block.text, linkColor, inlineCodeBg, inlineCodeFg, boldColor, strikeColor)
                        }
                        Text(
                            text = annotated,
                            color = headingColor,
                            fontSize = size,
                            lineHeight = (size.value + 7f).sp,
                            fontWeight = weight,
                            modifier = Modifier.padding(top = if (block.level <= 2) 2.dp else 0.dp),
                        )
                    }

                    is MdBlock.Paragraph -> {
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg, boldColor, strikeColor) {
                            parseInlineMarkdown(block.text, linkColor, inlineCodeBg, inlineCodeFg, boldColor, strikeColor)
                        }
                        Text(
                            text = annotated,
                            color = textColor,
                            fontSize = 15.sp,
                            lineHeight = 23.sp,
                        )
                    }

                    is MdBlock.Divider -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                                .height(1.dp)
                                .background(dividerColor),
                        )
                    }

                    is MdBlock.BlockQuote -> {
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg, quoteBoldColor, strikeColor) {
                            parseInlineMarkdown(block.text, linkColor, inlineCodeBg, inlineCodeFg, quoteBoldColor, strikeColor)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .clip(RoundedCornerShape(10.dp))
                                .background(quoteBg),
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(3.dp)
                                    .fillMaxHeight()
                                    .background(quoteAccent),
                            )
                            Text(
                                text = annotated,
                                color = quoteTextColor,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    is MdBlock.BulletList -> {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            block.items.forEach { item ->
                                val itemBoldColor = if (item.checked == true) strikeColor else boldColor
                                val annotated = remember(item.text, linkColor, inlineCodeBg, inlineCodeFg, itemBoldColor, strikeColor) {
                                    parseInlineMarkdown(item.text, linkColor, inlineCodeBg, inlineCodeFg, itemBoldColor, strikeColor)
                                }
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    DisableSelection {
                                        if (item.checked != null) {
                                            Box(
                                                modifier = Modifier
                                                    .padding(top = 4.dp)
                                                    .size(15.dp)
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(if (item.checked) c.emerald.copy(alpha = 0.22f) else Color.Transparent)
                                                    .border(
                                                        1.2.dp,
                                                        if (item.checked) c.emerald else checkboxBorder,
                                                        RoundedCornerShape(4.dp),
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                if (item.checked) {
                                                    WalnutIcon(IconKind.Check, tint = c.emerald, size = 10.dp, strokeWidth = 2.dp)
                                                }
                                            }
                                        } else {
                                            Text(
                                                text = item.marker,
                                                color = bulletColor,
                                                fontSize = 14.5.sp,
                                                lineHeight = 22.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                    }
                                    Text(
                                        text = annotated,
                                        color = if (item.checked == true) strikeColor else textColor,
                                        fontSize = 14.5.sp,
                                        lineHeight = 22.sp,
                                        textDecoration = if (item.checked == true) TextDecoration.LineThrough else TextDecoration.None,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    is MdBlock.Table -> {
                        MarkdownTableView(
                            headers = block.headers,
                            rows = block.rows,
                            linkColor = linkColor,
                            inlineCodeBg = inlineCodeBg,
                            inlineCodeFg = inlineCodeFg,
                            strikeColor = strikeColor,
                        )
                    }

                    is MdBlock.CodeFence -> {
                        DisableSelection {
                            val lang = block.language.trim().lowercase(Locale.ROOT)
                            when (lang) {
                                "mermaid" -> MermaidBubbleCard(code = block.code)
                                "html", "html-widget", "generative-ui" -> HtmlWidgetBubbleCard(htmlCode = block.code)
                                else -> CodeHighlighterBlock(code = block.code, language = block.language)
                            }
                        }
                    }
                }
            }
        }
    }

    if (selectable) {
        SelectionContainer { renderBlocks() }
    } else {
        renderBlocks()
    }
}

/**
 * 选取文字模式：把 Markdown 内容整理成带样式的整段文字，交给系统原生 TextView 显示并整段选中。
 */
@Composable
fun MarkdownSelectableTextView(
    markdown: String,
    textColor: Color = LocalWalnutColors.current.textBubble,
    onTapDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val headingColor = if (textColor == c.textBubble) c.textPrimary else textColor
    val strikeColor = if (c.isDark) Color(0xFF9096A4) else c.textMuted
    val linkColor = c.blueHighlight
    val inlineCodeBg = if (c.isDark) Color(0xFF151820) else c.surfaceElevated
    val inlineCodeFg = if (c.isDark) Color(0xFF9CD1FF) else c.blueHighlight
    val dividerColor = if (c.isDark) Color(0xFF333742) else c.hairlineStrong
    val quoteColor = if (c.isDark) Color(0xFFC8CDD8) else c.textSecondary
    val boldColor = if (c.isDark) Color.White else c.textPrimary
    val quoteAccent = if (c.isDark) c.accent.light.copy(alpha = 0.8f) else c.accent.primary.copy(alpha = 0.85f)
    val bulletColor = if (c.isDark) c.accent.light else c.accent.primary

    val spannable = remember(
        markdown, textColor, headingColor, boldColor, strikeColor, linkColor,
        inlineCodeBg, inlineCodeFg, dividerColor, quoteColor, quoteAccent, bulletColor,
    ) {
        buildSelectableMarkdown(
            markdown = markdown,
            textColor = textColor,
            headingColor = headingColor,
            boldColor = boldColor,
            strikeColor = strikeColor,
            linkColor = linkColor,
            inlineCodeBg = inlineCodeBg,
            inlineCodeFg = inlineCodeFg,
            dividerColor = dividerColor,
            quoteColor = quoteColor,
            quoteAccent = quoteAccent,
            bulletColor = bulletColor,
        )
    }
    NativeSelectableText(
        text = spannable,
        textColor = textColor,
        fontSizeSp = 15f,
        extraLineSpacingSp = 6f,
        onTapDismiss = onTapDismiss,
        modifier = modifier,
    )
}

private fun SpannableStringBuilder.appendInlineMarkdown(
    text: String,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    boldColor: Color,
    strikeColor: Color,
) {
    fun appendStyled(content: String, vararg spans: Any) {
        val start = length
        append(content)
        val end = length
        spans.forEach { setSpan(it, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }

    var cursor = 0
    for (match in INLINE_TOKEN_REGEX.findAll(text)) {
        val range = match.range
        if (range.first > cursor) {
            append(text.substring(cursor, range.first))
        }
        val codeGroup = match.groups[1]?.value
        val mdLinkLabel = match.groups[3]?.value
        val mdLinkUrl = match.groups[4]?.value
        val boldItalic = match.groups[6]?.value
        val boldStar = match.groups[8]?.value
        val boldUnder = match.groups[10]?.value
        val strike = match.groups[12]?.value
        val italic = match.groups[14]?.value
        val bareUrl = match.groups[15]?.value

        when {
            codeGroup != null -> {
                val inner = codeGroup.removePrefix("`").removeSuffix("`")
                appendStyled(
                    " $inner ",
                    BackgroundColorSpan(inlineCodeBg.toArgb()),
                    ForegroundColorSpan(inlineCodeFg.toArgb()),
                    TypefaceSpan("monospace"),
                    AbsoluteSizeSpan(13, true),
                )
            }
            mdLinkLabel != null && mdLinkUrl != null -> appendStyled(
                mdLinkLabel,
                ForegroundColorSpan(linkColor.toArgb()),
                UnderlineSpan(),
            )
            boldItalic != null -> appendStyled(boldItalic, StyleSpan(Typeface.BOLD_ITALIC))
            boldStar != null -> appendStyled(
                boldStar,
                StyleSpan(Typeface.BOLD),
                ForegroundColorSpan(boldColor.toArgb()),
            )
            boldUnder != null -> appendStyled(
                boldUnder,
                StyleSpan(Typeface.BOLD),
                ForegroundColorSpan(boldColor.toArgb()),
            )
            strike != null -> appendStyled(
                strike,
                StrikethroughSpan(),
                ForegroundColorSpan(strikeColor.toArgb()),
            )
            italic != null -> appendStyled(italic, StyleSpan(Typeface.ITALIC))
            bareUrl != null -> appendStyled(
                bareUrl,
                ForegroundColorSpan(linkColor.toArgb()),
                UnderlineSpan(),
            )
            else -> append(match.value)
        }
        cursor = range.last + 1
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}

private fun buildSelectableMarkdown(
    markdown: String,
    textColor: Color,
    headingColor: Color,
    boldColor: Color,
    strikeColor: Color,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    dividerColor: Color,
    quoteColor: Color,
    quoteAccent: Color,
    bulletColor: Color,
): SpannableStringBuilder {
    val blocks = parseMarkdownBlocks(markdown)
    val sb = SpannableStringBuilder()
    fun separate() {
        if (sb.isNotEmpty()) sb.append("\n\n")
    }
    fun SpannableStringBuilder.appendInline(text: String, bold: Color = boldColor) {
        appendInlineMarkdown(text, linkColor, inlineCodeBg, inlineCodeFg, bold, strikeColor)
    }
    blocks.forEach { block ->
        when (block) {
            is MdBlock.Heading -> {
                separate()
                val size = when (block.level) {
                    1 -> 18
                    2 -> 16.5f
                    3 -> 15.5f
                    else -> 14.5f
                }
                val start = sb.length
                sb.appendInline(block.text, bold = headingColor)
                val end = sb.length
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(headingColor.toArgb()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (block.level <= 3) {
                    sb.setSpan(
                        AbsoluteSizeSpan(size.toInt(), true),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }

            is MdBlock.Paragraph -> {
                separate()
                sb.appendInline(block.text)
            }

            is MdBlock.BlockQuote -> {
                separate()
                run {
                    val start = sb.length
                    sb.append("▎ ")
                    sb.setSpan(
                        ForegroundColorSpan(quoteAccent.toArgb()),
                        start,
                        sb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                val start = sb.length
                sb.appendInline(block.text, bold = quoteColor)
                sb.setSpan(
                    ForegroundColorSpan(quoteColor.toArgb()),
                    start,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }

            is MdBlock.BulletList -> {
                separate()
                block.items.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append("\n")
                    val marker = when (item.checked) {
                        true -> "☑ "
                        false -> "☐ "
                        null -> (item.marker.ifBlank { "•" }) + " "
                    }
                    run {
                        val start = sb.length
                        sb.append(marker)
                        sb.setSpan(
                            ForegroundColorSpan(if (item.checked == true) strikeColor.toArgb() else bulletColor.toArgb()),
                            start,
                            sb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    val start = sb.length
                    sb.appendInline(
                        item.text,
                        bold = if (item.checked == true) strikeColor else boldColor,
                    )
                    if (item.checked == true) {
                        sb.setSpan(
                            StrikethroughSpan(),
                            start,
                            sb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
            }

            is MdBlock.Table -> {
                separate()
                run {
                    val start = sb.length
                    sb.appendInline(block.headers.joinToString("  |  "), bold = headingColor)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                block.rows.forEach { row ->
                    sb.append("\n")
                    sb.appendInline(row.joinToString("  |  "))
                }
            }

            is MdBlock.Divider -> {
                separate()
                val start = sb.length
                sb.append("────────")
                sb.setSpan(
                    ForegroundColorSpan(dividerColor.toArgb()),
                    start,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }

            is MdBlock.CodeFence -> {
                separate()
                val start = sb.length
                sb.append(block.code)
                val end = sb.length
                sb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(AbsoluteSizeSpan(13, true), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(
                    BackgroundColorSpan(inlineCodeBg.toArgb()),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                sb.setSpan(
                    ForegroundColorSpan(inlineCodeFg.toArgb()),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }
    return sb
}

@Composable
private fun MarkdownTableView(
    headers: List<String>,
    rows: List<List<String>>,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    strikeColor: Color,
) {
    val c = LocalWalnutColors.current
    val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    if (colCount <= 0) return

    val tableBg = if (c.isDark) Color(0xFF14171D) else c.surfaceCard
    val tableBorder = if (c.isDark) Color(0xFF282D38) else c.hairlineStrong
    val headerBg = if (c.isDark) Color(0xFF1D222C) else c.surfaceElevated
    val headerTextColor = if (c.isDark) Color.White else c.textPrimary
    val rowDividerColor = if (c.isDark) Color(0xFF272C37) else c.hairline
    val zebraBg = if (c.isDark) Color(0xFF171A22) else c.surfaceInner
    val cellTextColor = if (c.isDark) Color(0xFFDCE1EC) else c.textBubble
    val cellBoldColor = if (c.isDark) Color.White else c.textPrimary

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(tableBg)
            .border(1.dp, tableBorder, RoundedCornerShape(12.dp))
            .horizontalScroll(rememberScrollState()),
    ) {
        Column {
            // Header row
            Row(
                modifier = Modifier
                    .background(headerBg)
                    .padding(vertical = 8.dp),
            ) {
                for (col in 0 until colCount) {
                    val cellText = headers.getOrElse(col) { "" }
                    val annotated = remember(cellText, linkColor, inlineCodeBg, inlineCodeFg, headerTextColor, strikeColor) {
                        parseInlineMarkdown(cellText, linkColor, inlineCodeBg, inlineCodeFg, headerTextColor, strikeColor)
                    }
                    Text(
                        text = annotated,
                        color = headerTextColor,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .widthIn(min = 84.dp, max = 180.dp)
                            .padding(horizontal = 10.dp),
                    )
                }
            }

            rows.forEachIndexed { rowIdx, row ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.8.dp)
                        .background(rowDividerColor),
                )
                Row(
                    modifier = Modifier
                        .background(if (rowIdx % 2 == 1) zebraBg else Color.Transparent)
                        .padding(vertical = 7.dp),
                ) {
                    for (col in 0 until colCount) {
                        val cellText = row.getOrElse(col) { "" }
                        val annotated = remember(cellText, linkColor, inlineCodeBg, inlineCodeFg, cellBoldColor, strikeColor) {
                            parseInlineMarkdown(cellText, linkColor, inlineCodeBg, inlineCodeFg, cellBoldColor, strikeColor)
                        }
                        Text(
                            text = annotated,
                            color = cellTextColor,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier
                                .widthIn(min = 84.dp, max = 180.dp)
                                .padding(horizontal = 10.dp),
                        )
                    }
                }
            }
        }
    }
}
