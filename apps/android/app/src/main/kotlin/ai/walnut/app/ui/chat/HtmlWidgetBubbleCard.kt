package ai.walnut.app.ui.chat

import ai.walnut.app.i18n.LocalWalnutStrings

import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.theme.LocalWalnutColors
import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

private class HtmlWidgetJsBridge(
    private val onHeightCssPx: (Int) -> Unit,
) {
    @JavascriptInterface
    fun onHeight(heightCssPx: Int) {
        onHeightCssPx(heightCssPx)
    }
}

private fun Color.toCssHex(): String =
    String.format("#%06X", 0xFFFFFF and this.toArgb())

private fun wrapHtmlWithWalnutTheme(rawHtml: String, accentHex: String, fullScreen: Boolean): String {
    val themeInjection = """
<style id="walnut-theme-vars">
:root {
  color-scheme: dark;
  --walnut-bg: #111318;
  --walnut-surface: #1A1D24;
  --walnut-surface-elevated: #232732;
  --walnut-border: rgba(255, 255, 255, 0.09);
  --walnut-text: #F2F4F8;
  --walnut-text-secondary: #A1A8B8;
  --walnut-text-muted: #717888;
  --walnut-accent: $accentHex;
  --walnut-emerald: #34D399;
  --walnut-amber: #FBBF24;
  --walnut-danger: #E06C54;
}
html, body {
  margin: 0;
  padding: ${if (fullScreen) "16px" else "10px"};
  box-sizing: border-box;
  background: var(--walnut-bg);
  color: var(--walnut-text);
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  font-size: 14px;
  line-height: 1.5;
  overflow-x: auto;
}
* { box-sizing: border-box; }
</style>
""".trimIndent()

    val resizeScript = """
<script>
(function () {
  function report() {
    try {
      var h = Math.ceil(Math.max(
        document.body ? document.body.scrollHeight : 0,
        document.documentElement ? document.documentElement.scrollHeight : 0,
        96
      ));
      if (window.WalnutWidget && window.WalnutWidget.onHeight) {
        window.WalnutWidget.onHeight(h);
      }
    } catch (e) {}
  }
  window.addEventListener('load', function () {
    report();
    setTimeout(report, 120);
    setTimeout(report, 400);
  });
  if (typeof ResizeObserver !== 'undefined') {
    var ro = new ResizeObserver(function () { report(); });
    if (document.body) ro.observe(document.body);
    if (document.documentElement) ro.observe(document.documentElement);
  }
  setTimeout(report, 60);
})();
</script>
""".trimIndent()

    val trimmed = rawHtml.trim()
    val hasDoc = trimmed.startsWith("<!doctype", ignoreCase = true) ||
        trimmed.startsWith("<html", ignoreCase = true)

    return if (hasDoc) {
        val withHead = if (trimmed.contains("</head>", ignoreCase = true)) {
            trimmed.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), "$themeInjection\n</head>")
        } else {
            "$themeInjection\n$trimmed"
        }
        if (withHead.contains("</body>", ignoreCase = true)) {
            withHead.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$resizeScript\n</body>")
        } else {
            "$withHead\n$resizeScript"
        }
    } else {
        """
<!DOCTYPE html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  $themeInjection
</head>
<body>
$trimmed
$resizeScript
</body>
</html>
""".trimIndent()
    }
}

/**
 * 气泡内交互 HTML（Generative UI）渲染卡片：
 * - 隔离沙箱 WebView（禁用文件/内容访问、拦截所有外部跳转）；
 * - 自动注入 Walnut 暗色语义 CSS 变量；
 * - 通过 ResizeObserver + @JavascriptInterface 自适应展开（气泡内上限 420dp，支持全屏展开）；
 * - 顶栏提供「预览 / 源码」切换、全屏展开与复制源码。
 */
@Composable
fun HtmlWidgetBubbleCard(
    htmlCode: String,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val clipboard = LocalClipboardManager.current
    val cleanCode = remember(htmlCode) { htmlCode.trim() }
    val accentHex = remember(c.accent.primary) { c.accent.primary.toCssHex() }

    var showSource by remember(cleanCode) { mutableStateOf(false) }
    var fullScreen by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var heightDp by remember(cleanCode) { mutableIntStateOf(210) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF111318))
            .border(1.dp, Color(0xFF262B36), RoundedCornerShape(14.dp)),
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF171A21))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val s = LocalWalnutStrings.current
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f).padding(end = 6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(c.accent.light),
                )
                Text(
                    text = s.chatInteractiveView,
                    color = Color(0xFFCDD5E3),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0xFF101217))
                        .padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    HtmlModeChip(
                        label = s.preview,
                        selected = !showSource,
                        onClick = { showSource = false },
                    )
                    HtmlModeChip(
                        label = s.sourceCode,
                        selected = showSource,
                        onClick = { showSource = true },
                    )
                }

                if (!showSource) {
                    Text(
                        text = s.fullScreen,
                        color = Color(0xFF9FB7D9),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { fullScreen = true }
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            clipboard.setText(AnnotatedString(cleanCode))
                            copied = true
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    WalnutIcon(
                        kind = if (copied) IconKind.Check else IconKind.Copy,
                        tint = if (copied) c.emerald else Color(0xFF9BA4B5),
                        size = 11.dp,
                    )
                    Text(
                        text = if (copied) s.copied else s.copy,
                        color = if (copied) c.emerald else Color(0xFF9BA4B5),
                        fontSize = 11.sp,
                    )
                }
            }
        }

        if (showSource) {
            CodeHighlighterBlock(
                code = cleanCode,
                language = "html",
                modifier = Modifier.padding(8.dp),
            )
        } else {
            SandboxedHtmlWebView(
                rawHtml = cleanCode,
                accentHex = accentHex,
                fullScreen = false,
                onHeightCssPx = { h -> heightDp = h.coerceIn(96, 420) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(heightDp.dp),
            )
        }
    }

    if (fullScreen) {
        Dialog(
            onDismissRequest = { fullScreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0C0E12)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF151820))
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = LocalWalnutStrings.current.chatInteractiveView,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF242834))
                            .clickable { fullScreen = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        WalnutIcon(IconKind.Close, tint = Color.White, size = 14.dp)
                    }
                }
                SandboxedHtmlWebView(
                    rawHtml = cleanCode,
                    accentHex = accentHex,
                    fullScreen = true,
                    onHeightCssPx = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HtmlModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(if (selected) Color(0xFF282D39) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else Color(0xFF8B93A3),
            fontSize = 10.5.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SandboxedHtmlWebView(
    rawHtml: String,
    accentHex: String,
    fullScreen: Boolean,
    onHeightCssPx: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val wrapped = remember(rawHtml, accentHex, fullScreen) {
        wrapHtmlWithWalnutTheme(rawHtml, accentHex, fullScreen)
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("WalnutWidget")
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(AndroidColor.parseColor("#111318"))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                @Suppress("DEPRECATION")
                settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                settings.allowUniversalAccessFromFileURLs = false
                settings.setSupportMultipleWindows(false)
                isVerticalScrollBarEnabled = fullScreen
                isHorizontalScrollBarEnabled = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        // Sandbox: block all external navigation
                        val url = request?.url?.toString().orEmpty()
                        return url != "about:blank"
                    }
                }
                addJavascriptInterface(
                    HtmlWidgetJsBridge { h -> post { onHeightCssPx(h) } },
                    "WalnutWidget",
                )
                tag = wrapped
                loadDataWithBaseURL("about:blank", wrapped, "text/html", "UTF-8", null)
                webViewRef = this
            }
        },
        update = { wv ->
            if (wv.tag != wrapped) {
                wv.tag = wrapped
                wv.loadDataWithBaseURL("about:blank", wrapped, "text/html", "UTF-8", null)
            }
        },
    )
}
