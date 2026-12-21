package ai.walnut.app.ui.components

import ai.walnut.app.data.BalanceStatus
import ai.walnut.app.data.BalanceUiState
import ai.walnut.app.data.DEEPSEEK_TOP_UP_URL
import ai.walnut.app.data.LOW_BALANCE_THRESHOLDS
import ai.walnut.app.data.formatBalanceThreshold
import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.settings.AppLinkUsage
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.model.formatPercent
import ai.walnut.app.ui.model.formatTokenCount
import ai.walnut.app.ui.theme.LocalWalnutColors
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max

fun openDeepSeekTopUp(context: Context, state: WalnutUiState) {
    val ok = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DEEPSEEK_TOP_UP_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }.isSuccess
    if (!ok) {
        state.showToast(state.currentStrings.balanceOpenBrowserFailed)
    }
}

@Composable
private fun contextToneColor(fraction: Float): Color {
    val c = LocalWalnutColors.current
    return when {
        fraction > 0.85f -> c.danger
        fraction >= 0.60f -> c.amber
        else -> c.accent.primary
    }
}

/**
 * 输入框旁极简上下文占用圆环 + 百分比；点击弹出半屏「用量与余额面板」。
 */
@Composable
fun ContextRingPill(
    fraction: Float?,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val safeFraction = (fraction ?: 0f).coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = safeFraction,
        animationSpec = tween(240),
        label = "ctx_ring_fraction",
    )
    val targetTone = contextToneColor(safeFraction)
    val animatedTone by animateColorAsState(
        targetValue = targetTone,
        animationSpec = tween(240),
        label = "ctx_ring_tone",
    )
    val labelColor = if (safeFraction >= 0.60f) animatedTone else c.textMuted
    val trackColor = c.textPrimary.copy(alpha = 0.14f)

    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable { onTap() }
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Canvas(modifier = Modifier.size(15.dp)) {
            val strokePx = 2.2.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            val sweep = max(animatedFraction, 0.02f) * 360f
            drawArc(
                color = animatedTone,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
        Text(
            text = formatPercent(safeFraction),
            color = labelColor,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 输入条上方的低余额提醒胶囊：仅提醒、不拦发；支持一键去充值或本次运行关闭。
 */
@Composable
fun LowBalanceBanner(
    balanceState: BalanceUiState,
    onTopUp: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val balance = balanceState.balance ?: return
    val primaryText = if (balance.available) {
        s.balanceBannerRemaining(balance.formatAmount())
    } else {
        s.balanceBannerDepleted
    }
    val detailText = if (balance.available && balanceState.threshold > 0.0) {
        s.balanceAlertBelow(formatBalanceThreshold(balanceState.threshold, balance.symbol))
    } else {
        s.balanceBannerTopUpHint
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(c.surfaceElevated)
            .border(1.dp, c.amber.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(c.amber),
        )
        Text(
            text = "$primaryText · $detailText",
            color = c.textPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = s.balanceTopUp,
            color = c.accent.primary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable { onTopUp() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            WalnutIcon(IconKind.Close, tint = c.textMuted, size = 14.dp)
        }
    }
}

private val FIGURE_PARTS_RE = Regex("^([^\\d<]*)([<\\d][\\d.,]*)(.*)$")

@Composable
private fun UsageFigureText(
    text: String,
    color: Color,
    fontSize: Int = 22,
) {
    val c = LocalWalnutColors.current
    val match = FIGURE_PARTS_RE.matchEntire(text)
    val baseStyle = TextStyle(
        color = color,
        fontSize = fontSize.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.Monospace,
    )
    if (match == null) {
        Text(text = text, style = baseStyle, maxLines = 1, softWrap = false)
        return
    }
    val lead = match.groupValues[1]
    val number = match.groupValues[2]
    val tail = match.groupValues[3]
    val unitStyle = SpanStyle(
        color = c.textSecondary,
        fontSize = (fontSize * 0.6f).sp,
        fontWeight = FontWeight.Normal,
    )
    Text(
        text = buildAnnotatedString {
            if (lead.isNotEmpty()) withStyle(unitStyle) { append(lead) }
            append(number)
            if (tail.isNotEmpty()) withStyle(unitStyle) { append(tail) }
        },
        style = baseStyle,
        maxLines = 1,
        softWrap = false,
    )
}

/**
 * 全屏「用量与余额」子页面（从设置点击进入）：
 * 1) 当前上下文窗口压力条
 * 2) 今日真实消耗强度（输入 / 输出 / 缓存命中率 + 请求次数）
 * 3) DeepSeek 实时余额、充值入口与低余额提醒阈值
 */
@Composable
fun UsageAndBalanceSubpage(
    usage: AppLinkUsage,
    balanceState: BalanceUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onTopUp: () -> Unit,
    onSelectThreshold: (Double) -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(
            title = s.usageSheetTitle,
            onBack = onBack,
            trailingAction = {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard)
                        .clickable { onRefresh() },
                    contentAlignment = Alignment.Center,
                ) {
                    WalnutIcon(IconKind.Refresh, tint = c.textSecondary, size = 15.dp)
                }
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UsageAndBalanceCards(
                usage = usage,
                balanceState = balanceState,
                onTopUp = onTopUp,
                onSelectThreshold = onSelectThreshold,
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * 半屏「用量与余额」面板（保留兼容入口，内部复用 [UsageAndBalanceCards]）。
 */
@Composable
fun UsageAndBalanceSheet(
    usage: AppLinkUsage,
    balanceState: BalanceUiState,
    onRefresh: () -> Unit,
    onTopUp: () -> Unit,
    onSelectThreshold: (Double) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onDismiss() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(c.drawerBg)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {}
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top handle & header bar
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(c.textMuted.copy(alpha = 0.4f)),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = s.usageSheetTitle,
                        color = c.textPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c.surfaceCard)
                                .clickable { onRefresh() },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.Refresh, tint = c.textSecondary, size = 15.dp)
                        }
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c.surfaceCard)
                                .clickable { onDismiss() },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.Close, tint = c.textSecondary, size = 15.dp)
                        }
                    }
                }
            }

            UsageAndBalanceCards(
                usage = usage,
                balanceState = balanceState,
                onTopUp = onTopUp,
                onSelectThreshold = onSelectThreshold,
            )

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
fun UsageAndBalanceCards(
    usage: AppLinkUsage,
    balanceState: BalanceUiState,
    onTopUp: () -> Unit,
    onSelectThreshold: (Double) -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current

            // 1. 上下文窗口
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.usageSectionContext)
                TonalGroupCard {
                    val frac = usage.contextFraction
                    if (frac == null || usage.contextWindow <= 0L) {
                        Text(
                            text = s.usageContextWaiting,
                            color = c.textMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        val tone = contextToneColor(frac)
                        val animatedFill by animateFloatAsState(
                            targetValue = frac.coerceIn(0f, 1f),
                            animationSpec = tween(260),
                            label = "sheet_ctx_bar",
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                UsageFigureText(
                                    text = formatPercent(frac),
                                    color = if (frac >= 0.60f) tone else c.textPrimary,
                                    fontSize = 26,
                                )
                                Text(
                                    text = "${formatTokenCount(usage.lastContextTokens)} / ${formatTokenCount(usage.contextWindow)}",
                                    color = c.textSecondary,
                                    fontSize = 12.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(c.textPrimary.copy(alpha = 0.08f)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(max(animatedFill, 0.02f).coerceAtMost(1f))
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(tone),
                                )
                            }
                            if (frac > 0.85f) {
                                Text(
                                    text = s.usageContextNearFull,
                                    color = c.amber,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }

            // 2. 今日消耗强度
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.usageSectionToday)
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TodayStatColumn(
                                label = s.usageStatInput,
                                value = formatTokenCount(usage.billedInputTokens),
                                modifier = Modifier.weight(1f),
                            )
                            TodayStatColumn(
                                label = s.usageStatOutput,
                                value = formatTokenCount(usage.outputTokens),
                                modifier = Modifier.weight(1f),
                            )
                            TodayStatColumn(
                                label = s.usageStatCacheHit,
                                value = usage.cacheHitRate?.let { formatPercent(it) } ?: "—",
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = "${s.usageTodaySummary(usage.callsUsed, formatTokenCount(usage.tokensUsed))} · ${s.usageInputIncludesCache}",
                            color = c.textMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            // 3. DeepSeek 余额与低余额提醒
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.usageSectionBalance)
                TonalGroupCard {
                    val balance = balanceState.balance
                    when {
                        balanceState.status == BalanceStatus.NoKey -> {
                            Text(
                                text = s.balanceKeyRequired,
                                color = c.textMuted,
                                fontSize = 13.5.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                        balanceState.status == BalanceStatus.InvalidKey -> {
                            Text(
                                text = s.balanceInvalidKey,
                                color = c.amber,
                                fontSize = 13.5.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                        balance != null -> {
                            val low = balanceState.isLow
                            val breakdownParts = buildList {
                                balance.toppedUp?.let { add(s.balancePaid(balance.formatAmount(it))) }
                                balance.granted?.takeIf { it > 0.0 }?.let { add(s.balanceGranted(balance.formatAmount(it))) }
                                if (low) {
                                    add(if (balance.available) s.balanceLowTag else s.balanceUnavailableTag)
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    UsageFigureText(
                                        text = balance.formatAmount(),
                                        color = if (low) c.amber else c.textPrimary,
                                        fontSize = 26,
                                    )
                                    if (breakdownParts.isNotEmpty()) {
                                        Text(
                                            text = breakdownParts.joinToString(" · "),
                                            color = if (low) c.amber else c.textMuted,
                                            fontSize = 12.sp,
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(c.accent.primary.copy(alpha = 0.14f))
                                        .clickable { onTopUp() }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "${s.balanceTopUp} ↗",
                                        color = c.accent.primary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        balanceState.loading || balanceState.status == BalanceStatus.Loading -> {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = c.textMuted,
                                )
                                Text(
                                    text = s.balanceChecking,
                                    color = c.textMuted,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                        else -> {
                            Text(
                                text = s.balanceCheckFailed,
                                color = c.textMuted,
                                fontSize = 13.5.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }

                    HairlineDivider()

                    // Low-balance alert threshold picker
                    val symbol = balance?.symbol ?: "¥"
                    fun thresholdText(v: Double): String = if (v <= 0.0) {
                        s.balanceAlertOff
                    } else {
                        s.balanceAlertBelow(formatBalanceThreshold(v, symbol))
                    }
                    var menuExpanded by remember { mutableStateOf(false) }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { menuExpanded = true }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = s.balanceAlertLabel,
                            color = c.textPrimary,
                            fontSize = 14.5.sp,
                        )
                        Box {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = thresholdText(balanceState.threshold),
                                    color = c.textSecondary,
                                    fontSize = 13.sp,
                                )
                                WalnutIcon(IconKind.ChevronRight, tint = c.textMuted, size = 15.dp)
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                LOW_BALANCE_THRESHOLDS.forEach { option ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = thresholdText(option),
                                                color = if (option == balanceState.threshold) c.accent.primary else c.textPrimary,
                                                fontWeight = if (option == balanceState.threshold) FontWeight.SemiBold else FontWeight.Normal,
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onSelectThreshold(option)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
}

@Composable
private fun TodayStatColumn(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        UsageFigureText(text = value, color = c.textPrimary, fontSize = 21)
        Text(
            text = label,
            color = c.textMuted,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
