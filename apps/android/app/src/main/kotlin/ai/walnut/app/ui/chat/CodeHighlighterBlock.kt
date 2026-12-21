package ai.walnut.app.ui.chat

import ai.walnut.app.i18n.LocalWalnutStrings

import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.theme.LocalWalnutColors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

private object CodeSyntaxPalette {
    val Bg = Color(0xFF111318)
    val HeaderBg = Color(0xFF171A21)
    val Border = Color(0xFF262B36)
    val Plain = Color(0xFFE4E7EF)
    val Keyword = Color(0xFFC792EA)
    val StringLit = Color(0xFF98C379)
    val Comment = Color(0xFF6B7280)
    val Number = Color(0xFFF78C6C)
    val TypeName = Color(0xFFE5C07B)
    val FuncOrKey = Color(0xFF7CC4FA)
    val Operator = Color(0xFF89DDFF)
}

private val COMMON_KEYWORDS = setOf(
    "fun", "val", "var", "class", "object", "interface", "enum", "sealed", "data",
    "override", "private", "public", "protected", "internal", "open", "abstract",
    "suspend", "inline", "companion", "init", "constructor", "package", "import",
    "if", "else", "when", "for", "while", "do", "try", "catch", "finally", "throw",
    "return", "break", "continue", "in", "is", "as", "null", "true", "false", "this", "super",
    "function", "const", "let", "async", "await", "export", "default", "from", "new",
    "typeof", "instanceof", "switch", "case", "extends", "implements", "type", "readonly",
    "def", "lambda", "elif", "pass", "yield", "with", "None", "True", "False", "and", "or", "not",
    "struct", "impl", "fn", "mut", "pub", "match", "use", "mod", "go", "defer", "chan", "func",
    "select", "from", "where", "join", "left", "right", "inner", "outer", "group", "order", "by",
    "insert", "into", "values", "update", "set", "delete", "create", "table", "alter", "drop",
    "limit", "offset", "having", "distinct", "as", "on", "union", "all",
    "SELECT", "FROM", "WHERE", "JOIN", "LEFT", "RIGHT", "INNER", "GROUP", "ORDER", "BY",
    "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "DROP", "LIMIT",
    "AND", "OR", "NOT", "NULL", "AS", "ON", "IN", "IS", "DESC", "ASC",
    "fi", "then", "done", "esac", "echo", "export", "local",
)

private val HASH_COMMENT_LANGS = setOf("py", "python", "sh", "bash", "zsh", "shell", "yaml", "yml", "toml", "rb", "ruby", "r")
private val SQL_LANGS = setOf("sql", "sqlite", "postgres", "mysql")
private val JSON_LANGS = setOf("json", "jsonc")

fun highlightCodeSyntax(code: String, language: String): AnnotatedString {
    val lang = language.trim().lowercase(Locale.ROOT)
    val useHashComment = lang in HASH_COMMENT_LANGS
    val useSqlComment = lang in SQL_LANGS
    val isJson = lang in JSON_LANGS

    return buildAnnotatedString {
        val n = code.length
        var i = 0
        while (i < n) {
            val ch = code[i]

            // 1. Line comments: // or # (for py/sh/yaml) or -- (for sql)
            if (ch == '/' && i + 1 < n && code[i + 1] == '/') {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                withStyle(SpanStyle(color = CodeSyntaxPalette.Comment)) {
                    append(code.substring(i, end))
                }
                i = end
                continue
            }
            if (useHashComment && ch == '#') {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                withStyle(SpanStyle(color = CodeSyntaxPalette.Comment)) {
                    append(code.substring(i, end))
                }
                i = end
                continue
            }
            if (useSqlComment && ch == '-' && i + 1 < n && code[i + 1] == '-') {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                withStyle(SpanStyle(color = CodeSyntaxPalette.Comment)) {
                    append(code.substring(i, end))
                }
                i = end
                continue
            }

            // 2. Block comments: /* ... */
            if (ch == '/' && i + 1 < n && code[i + 1] == '*') {
                val close = code.indexOf("*/", i + 2)
                val end = if (close < 0) n else close + 2
                withStyle(SpanStyle(color = CodeSyntaxPalette.Comment)) {
                    append(code.substring(i, end))
                }
                i = end
                continue
            }

            // 3. String / char / template literals
            if (ch == '"' || ch == '\'' || ch == '`') {
                val quote = ch
                var j = i + 1
                while (j < n) {
                    val cj = code[j]
                    if (cj == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (cj == quote) {
                        j++
                        break
                    }
                    if (cj == '\n' && quote != '`') break
                    j++
                }
                val token = code.substring(i, j)
                // Highlight JSON object keys distinctly from values
                val isJsonKey = if (isJson && quote == '"') {
                    var k = j
                    while (k < n && (code[k] == ' ' || code[k] == '\t')) k++
                    k < n && code[k] == ':'
                } else {
                    false
                }
                withStyle(
                    SpanStyle(
                        color = if (isJsonKey) CodeSyntaxPalette.FuncOrKey else CodeSyntaxPalette.StringLit,
                    ),
                ) {
                    append(token)
                }
                i = j
                continue
            }

            // 4. Annotations (@Composable, @JvmStatic)
            if (ch == '@' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_')) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                withStyle(SpanStyle(color = CodeSyntaxPalette.TypeName)) {
                    append(code.substring(i, j))
                }
                i = j
                continue
            }

            // 5. Numbers (int / float / hex)
            if (ch.isDigit() && (i == 0 || (!code[i - 1].isLetterOrDigit() && code[i - 1] != '_'))) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '.' || code[j] == '_')) j++
                withStyle(SpanStyle(color = CodeSyntaxPalette.Number)) {
                    append(code.substring(i, j))
                }
                i = j
                continue
            }

            // 6. Identifiers, keywords, PascalCase types, function calls
            if (ch.isLetter() || ch == '_' || ch == '$') {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_' || code[j] == '$')) j++
                val word = code.substring(i, j)
                val color = when {
                    word in COMMON_KEYWORDS -> CodeSyntaxPalette.Keyword
                    j < n && code[j] == '(' -> CodeSyntaxPalette.FuncOrKey
                    word[0].isUpperCase() && word.any { it.isLowerCase() } -> CodeSyntaxPalette.TypeName
                    else -> CodeSyntaxPalette.Plain
                }
                if (color == CodeSyntaxPalette.Plain) {
                    append(word)
                } else {
                    withStyle(
                        SpanStyle(
                            color = color,
                            fontWeight = if (color == CodeSyntaxPalette.Keyword) FontWeight.Medium else FontWeight.Normal,
                        ),
                    ) {
                        append(word)
                    }
                }
                i = j
                continue
            }

            // 7. Operators & punctuation
            if (ch in "=+-*/%<>!&|^~?:") {
                withStyle(SpanStyle(color = CodeSyntaxPalette.Operator)) {
                    append(ch)
                }
                i++
                continue
            }

            append(ch)
            i++
        }
    }
}

/**
 * 纯 Compose 语法高亮代码块组件（对标 Ant Design X CodeHighlighter）：
 * - 零 WebView，列表滚动零掉帧；
 * - 顶栏：左侧语言标识 + 右侧一键复制（1.5s「已复制」状态反馈）；
 * - 代码体：等宽字体 + 词法着色 + 横向平滑滚动保缩进。
 */
@Composable
fun CodeHighlighterBlock(
    code: String,
    language: String = "",
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    val cleanCode = remember(code) { code.trimEnd('\n', '\r') }
    val displayLang = remember(language) {
        language.trim().lowercase(Locale.ROOT).ifBlank { "code" }
    }
    val highlighted = remember(cleanCode, displayLang) {
        highlightCodeSyntax(cleanCode, displayLang)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CodeSyntaxPalette.Bg)
            .border(1.dp, CodeSyntaxPalette.Border, RoundedCornerShape(14.dp)),
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CodeSyntaxPalette.HeaderBg)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = displayLang,
                color = Color(0xFF9BA4B5),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        clipboard.setText(AnnotatedString(cleanCode))
                        copied = true
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                WalnutIcon(
                    kind = if (copied) IconKind.Check else IconKind.Copy,
                    tint = if (copied) c.emerald else Color(0xFF9BA4B5),
                    size = 12.dp,
                )
                Text(
                    text = if (copied) LocalWalnutStrings.current.copied else LocalWalnutStrings.current.copy,
                    color = if (copied) c.emerald else Color(0xFF9BA4B5),
                    fontSize = 11.sp,
                )
            }
        }

        // Horizontally scrollable highlighted code body
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = highlighted,
                color = CodeSyntaxPalette.Plain,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                lineHeight = 18.5.sp,
                softWrap = false,
            )
        }
    }
}
