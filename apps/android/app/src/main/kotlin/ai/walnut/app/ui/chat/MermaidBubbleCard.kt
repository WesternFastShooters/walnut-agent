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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.json.JSONObject

private class MermaidJsBridge(
    private val onHeightDp: (Int) -> Unit,
    private val onRenderError: (String) -> Unit,
) {
    @JavascriptInterface
    fun onRendered(heightCssPx: Int) {
        onHeightDp(heightCssPx)
    }

    @JavascriptInterface
    fun onError(msg: String) {
        onRenderError(msg)
    }
}

private fun Color.toMermaidHex(): String =
    String.format("#%06X", 0xFFFFFF and this.toArgb())

private fun buildPeleMermaidHtml(
    diagramSource: String,
    accentHex: String,
    fullScreen: Boolean,
): String {
    val quotedSource = JSONObject.quote(diagramSource)
    val padding = if (fullScreen) "20px" else "10px"
    return """
<!DOCTYPE html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=${if (fullScreen) "5.0" else "1.0"}, user-scalable=${if (fullScreen) "yes" else "no"}" />
  <style>
    :root, .pele {
      color-scheme: dark;
      --pele-bg: #111318;
      --pele-fg: #EEF2F8;
      --pele-muted: #98A2B3;
      --pele-line: #8FB1DC;
      --pele-surface: #1B202A;
      --pele-surface-alt: #232937;
      --pele-border: #3B465A;
      --pele-accent: $accentHex;
      --pele-font: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      --pele-radius: 8px;
      --pele-series-1: $accentHex;
      --pele-series-2: #34D399;
      --pele-series-3: #FBBF24;
      --pele-series-4: #FB7185;
      --pele-series-5: #A78BFA;
      --pele-series-6: #38BDF8;
      --pele-series-7: #FB923C;
      --pele-series-8: #2DD4BF;
      --mermaid-bg: #111318;
      --mermaid-fg: #EEF2F8;
      --mermaid-line: #8FB1DC;
      --mermaid-surface: #1B202A;
      --mermaid-border: #3B465A;
      --mermaid-accent: $accentHex;
    }
    html, body {
      margin: 0;
      padding: 0;
      background: #111318;
      color: #EEF2F8;
      font-family: var(--pele-font);
      overflow: ${if (fullScreen) "auto" else "hidden"};
    }
    #stage {
      box-sizing: border-box;
      padding: $padding;
      display: flex;
      justify-content: center;
      align-items: center;
      min-height: ${if (fullScreen) "100vh" else "108px"};
      width: 100%;
    }
    #stage svg {
      max-width: ${if (fullScreen) "none" else "100%"};
      height: auto;
      display: block;
    }
  </style>
  <script src="pele.js"></script>
</head>
<body>
  <div id="stage"></div>
  <script>
    (function () {
      try {
        if (typeof pele === 'undefined' || typeof pele.render !== 'function') {
          throw new Error('pele.js unavailable');
        }
        const src = $quotedSource;
        const stage = document.getElementById('stage');
        const res = pele.render(src);
        if (!res || !res.svg) {
          throw new Error('Empty SVG from pele');
        }
        stage.innerHTML = res.svg;
        requestAnimationFrame(function () {
          const svgEl = stage.querySelector('svg');
          const rect = (svgEl || stage).getBoundingClientRect();
          const h = Math.ceil(Math.max(rect.height + 24, stage.scrollHeight, 108));
          if (window.WalnutMermaid && window.WalnutMermaid.onRendered) {
            window.WalnutMermaid.onRendered(h);
          }
        });
      } catch (err) {
        if (window.WalnutMermaid && window.WalnutMermaid.onError) {
          window.WalnutMermaid.onError(String(err && err.message ? err.message : err));
        }
      }
    })();
  </script>
</body>
</html>
""".trimIndent()
}

/**
 * 离线 Mermaid 图表渲染卡片（基于 obsidianmd/pele 零依赖超快 SVG 引擎）：
 * - 加载本地 `assets/mermaid/pele.js` 在暗色沙箱 WebView 同步渲染矢量 SVG；
 * - 注入 Walnut 暗色 `--pele-*` / `--mermaid-*` CSS 变量，自适应主题；
 * - 顶栏提供「图形 / 源码」切换、全屏双指缩放与一键复制源码；
 * - 语法解析失败自动优雅降级至 [CodeHighlighterBlock]，绝不白屏。
 */
@Composable
fun MermaidBubbleCard(
    code: String,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val clipboard = LocalClipboardManager.current
    val cleanCode = remember(code) { code.trim() }
    val accentHex = remember(c.accent.primary) { c.accent.primary.toMermaidHex() }

    var showSource by remember(cleanCode) { mutableStateOf(false) }
    var renderFailed by remember(cleanCode) { mutableStateOf(false) }
    var fullScreen by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var contentHeightDp by remember(cleanCode) { mutableIntStateOf(180) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    if (renderFailed && !showSource) {
        CodeHighlighterBlock(
            code = cleanCode,
            language = "mermaid",
            modifier = modifier,
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF111318))
            .border(1.dp, Color(0xFF262B36), RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF171A21))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val s = LocalWalnutStrings.current
            Text(
                text = "Mermaid",
                color = Color(0xFF9BA4B5),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )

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
                    ModeChip(
                        label = s.chatDiagram,
                        selected = !showSource,
                        onClick = { showSource = false },
                    )
                    ModeChip(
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
                language = "mermaid",
                modifier = Modifier.padding(8.dp),
            )
        } else {
            MermaidWebViewBody(
                source = cleanCode,
                accentHex = accentHex,
                fullScreen = false,
                onHeightDp = { h -> contentHeightDp = h.coerceIn(112, 360) },
                onError = { renderFailed = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(contentHeightDp.dp),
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
                        text = LocalWalnutStrings.current.chatMermaidFullscreenTitle,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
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
                MermaidWebViewBody(
                    source = cleanCode,
                    accentHex = accentHex,
                    fullScreen = true,
                    onHeightDp = {},
                    onError = { fullScreen = false },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ModeChip(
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
private fun MermaidWebViewBody(
    source: String,
    accentHex: String,
    fullScreen: Boolean,
    onHeightDp: (Int) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val html = remember(source, accentHex, fullScreen) {
        buildPeleMermaidHtml(source, accentHex, fullScreen)
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("WalnutMermaid")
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
                settings.setSupportZoom(fullScreen)
                settings.builtInZoomControls = fullScreen
                settings.displayZoomControls = false
                settings.loadWithOverviewMode = !fullScreen
                settings.useWideViewPort = fullScreen
                isVerticalScrollBarEnabled = fullScreen
                isHorizontalScrollBarEnabled = fullScreen
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        return true
                    }
                }
                addJavascriptInterface(
                    MermaidJsBridge(
                        onHeightDp = { hCss ->
                            post {
                                val dpVal = if (density.density > 0f) hCss else 180
                                onHeightDp(dpVal)
                            }
                        },
                        onRenderError = { msg ->
                            post { onError(msg) }
                        },
                    ),
                    "WalnutMermaid",
                )
                tag = html
                loadDataWithBaseURL(
                    "file:///android_asset/mermaid/",
                    html,
                    "text/html",
                    "UTF-8",
                    null,
                )
                webViewRef = this
            }
        },
        update = { wv ->
            if (wv.tag != html) {
                wv.tag = html
                wv.loadDataWithBaseURL(
                    "file:///android_asset/mermaid/",
                    html,
                    "text/html",
                    "UTF-8",
                    null,
                )
            }
        },
    )
}
