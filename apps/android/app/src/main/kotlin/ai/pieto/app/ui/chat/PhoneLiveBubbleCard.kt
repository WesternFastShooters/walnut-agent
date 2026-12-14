package ai.pieto.app.ui.chat

import ai.pieto.app.data.PietoApiClient
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.model.PhoneLiveCardState
import ai.pieto.app.ui.model.PhoneStepItem
import ai.pieto.app.ui.theme.LocalPietoColors
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * 固定嵌在 AI 回复气泡内部的实时控手机卡片（上文下卡，随聊天流滚动）：
 * 1) 执行中：紧凑「左屏右文」（左侧 9:16 实时缩略屏，右侧 App/进度/最近步骤/急停）；
 * 2) 敏感确认 / 人工接管：原地琥珀色边框高亮 + 画面定格 + 底部操作栏（允许本次/拒绝 或 我去处理/好了，继续）；
 * 3) 完成 / 中止 / 失败：立即停拉帧，自动塌缩为紧凑结果条 + 末帧小缩略图（点开回看步骤）；
 * 4) 视口感知省电：卡片滑出 LazyColumn 视野离开组合树时自动停止拉帧，滑回视野秒续最新帧。
 */
@Composable
fun PhoneLiveBubbleCard(
    taskId: String,
    liveState: PhoneLiveCardState?,
    api: PietoApiClient,
    onConfirm: (promptId: String?, allow: Boolean) -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalPietoColors.current
    val context = LocalContext.current

    val state = liveState ?: PhoneLiveCardState(taskId = taskId, status = "running")
    var frameBitmap by remember(taskId) { mutableStateOf<ImageBitmap?>(null) }
    var fetchedSeq by remember(taskId) { mutableLongStateOf(-1L) }
    var stepsExpanded by remember(taskId) { mutableStateOf(false) }
    var fullScreenPreview by remember(taskId) { mutableStateOf(false) }
    var inViewport by remember(taskId) { mutableStateOf(true) }

    // Viewport-aware lifecycle: stop frame fetching immediately when card leaves LazyColumn composition
    DisposableEffect(taskId) {
        inViewport = true
        onDispose {
            inViewport = false
        }
    }

    // Fetch latest frame keyed by frameSeq & viewport visibility (stops cleanly on terminal state)
    LaunchedEffect(taskId, state.frameSeq, state.status, state.isTerminal, inViewport) {
        if (!inViewport) return@LaunchedEffect

        suspend fun pullLatestFrame() {
            val res = runCatching { api.getPhoneFrame(taskId) }.getOrNull() ?: return
            val bmp = withContext(Dispatchers.Default) {
                runCatching { BitmapFactory.decodeByteArray(res.bytes, 0, res.bytes.size)?.asImageBitmap() }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = maxOf(fetchedSeq, res.frameSeq)
            }
        }

        // Always pull once if we don't have a frame yet or frameSeq moved forward
        if (frameBitmap == null || (state.frameSeq > 0L && state.frameSeq > fetchedSeq)) {
            pullLatestFrame()
        }

        // If terminal or frozen on confirm/handoff, stop continuous polling
        if (state.isTerminal || state.needsAttention) {
            return@LaunchedEffect
        }

        // Gentle live refresh while actively running and visible in viewport
        while (isActive && inViewport && !state.isTerminal && !state.needsAttention) {
            delay(900L)
            pullLatestFrame()
        }
    }

    val needsAttention = state.needsAttention
    val borderColor by animateColorAsState(
        targetValue = when {
            needsAttention -> c.amber.copy(alpha = 0.78f)
            state.status == "completed" -> c.emerald.copy(alpha = 0.35f)
            state.status == "failed" -> c.danger.copy(alpha = 0.45f)
            else -> Color(0xFF2E3442)
        },
        animationSpec = tween(220),
        label = "phone_card_border",
    )
    val cardBg by animateColorAsState(
        targetValue = if (needsAttention) Color(0xFF1F1910) else Color(0xFF15181F),
        animationSpec = tween(220),
        label = "phone_card_bg",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBg)
            .border(if (needsAttention) 1.3.dp else 1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (state.isTerminal) {
            // State ③: Auto-collapsed crisp result strip + last frame thumbnail + expandable steps
            TerminalPhoneStrip(
                state = state,
                frameBitmap = frameBitmap,
                stepsExpanded = stepsExpanded,
                onToggleSteps = { stepsExpanded = !stepsExpanded },
                onPreviewFrame = { if (frameBitmap != null) fullScreenPreview = true },
            )
        } else {
            // State ① (Running) & State ② (Confirm / Handoff): Left 9:16 screen + Right live info
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // Left: 9:16 Live Phone Thumbnail
                PhoneMiniScreenBox(
                    bitmap = frameBitmap,
                    frozen = needsAttention,
                    appName = state.appName,
                    onClick = { if (frameBitmap != null) fullScreenPreview = true },
                )

                // Right: App name, live action, recent steps, Stop button
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            LivePulseDot(
                                color = when {
                                    needsAttention -> c.amber
                                    state.status == "queued" -> c.accent.light
                                    else -> c.emerald
                                },
                                pulsing = !needsAttention,
                            )
                            Text(
                                text = state.appName.ifBlank { "手机操控" },
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Text(
                            text = when {
                                state.pendingPrompt != null -> "待确认"
                                !state.handoffReason.isNullOrBlank() -> "待接管"
                                state.status == "queued" -> "排队中"
                                else -> "执行中"
                            },
                            color = if (needsAttention) c.amber else c.emerald,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    val headline = when {
                        state.pendingPrompt != null ->
                            state.pendingPrompt.reason.ifBlank {
                                "准备${state.pendingPrompt.action}「${state.pendingPrompt.target}」"
                            }
                        !state.handoffReason.isNullOrBlank() -> state.handoffReason
                        state.currentAction.isNotBlank() -> state.currentAction
                        state.status == "queued" -> "等待主屏幕释放中…"
                        else -> "正在查看当前屏幕…"
                    }
                    Text(
                        text = headline,
                        color = if (needsAttention) Color(0xFFFFE7BA) else Color(0xFFDCE2EE),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    // Recent 2 steps (tap to expand full step log)
                    if (state.steps.isNotEmpty()) {
                        val previewSteps = if (stepsExpanded) state.steps else state.steps.takeLast(2)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color.Black.copy(alpha = 0.24f))
                                .clickable { stepsExpanded = !stepsExpanded }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            previewSteps.forEach { step ->
                                StepMiniRow(step = step)
                            }
                            if (state.steps.size > 2) {
                                Text(
                                    text = if (stepsExpanded) "收起步骤 ▲" else "展开全部 ${state.steps.size} 步 ▼",
                                    color = c.textMuted,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))

                    // Emergency stop button (always reachable while active)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(c.redTint)
                                .border(0.8.dp, c.danger.copy(alpha = 0.5f), RoundedCornerShape(9.dp))
                                .clickable { onStop() }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "急停",
                                color = Color(0xFFFF8F82),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // State ② Action Bar: Sensitive confirmation or Human Handoff
            val prompt = state.pendingPrompt
            val handoff = state.handoffReason
            if (prompt != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF281F12))
                        .border(1.dp, c.amber.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val summary = buildString {
                        if (prompt.appName.isNotBlank()) append("【${prompt.appName}】")
                        append(prompt.reason.ifBlank { "敏感操作确认" })
                        if (prompt.target.isNotBlank()) append("：${prompt.target}")
                    }
                    Text(
                        text = summary,
                        color = Color(0xFFFFEAC4),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.amber)
                                .clickable { onConfirm(prompt.promptId, true) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "允许本次",
                                color = Color(0xFF1A1205),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF2C2620))
                                .border(0.8.dp, Color(0xFF4D4236), RoundedCornerShape(10.dp))
                                .clickable { onConfirm(prompt.promptId, false) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "拒绝",
                                color = Color(0xFFE5DFD5),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            } else if (!handoff.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF281F12))
                        .border(1.dp, c.amber.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "需要你亲自处理：$handoff",
                        color = Color(0xFFFFEAC4),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF2F281E))
                                .border(0.8.dp, c.amber.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                                .clickable {
                                    val pkg = state.packageName
                                    if (pkg.isNotBlank()) {
                                        runCatching {
                                            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                                            if (launch != null) {
                                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                context.startActivity(launch)
                                            }
                                        }
                                    }
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "我去处理",
                                color = c.amber,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.emerald)
                                .clickable { onResume() }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "好了，继续",
                                color = Color(0xFF062117),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }

    // Full-screen zoomable live frame dialog
    if (fullScreenPreview && frameBitmap != null) {
        FullScreenPhoneFrameDialog(
            bitmap = frameBitmap!!,
            title = state.appName.ifBlank { "手机实时画面" },
            subtitle = state.currentAction,
            onDismiss = { fullScreenPreview = false },
        )
    }
}

@Composable
private fun TerminalPhoneStrip(
    state: PhoneLiveCardState,
    frameBitmap: ImageBitmap?,
    stepsExpanded: Boolean,
    onToggleSteps: () -> Unit,
    onPreviewFrame: () -> Unit,
) {
    val c = LocalPietoColors.current
    val (statusLabel, statusColor) = when (state.status) {
        "completed" -> "已完成" to c.emerald
        "stopped" -> "已中止" to c.textSecondary
        else -> "未完成" to c.danger
    }
    val conclusion = state.steps.lastOrNull()?.summary?.ifBlank { null }
        ?: state.currentAction.ifBlank { null }
        ?: if (state.appName.isNotBlank()) "已在「${state.appName}」结束操作" else "手机操作已结束"

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleSteps() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (frameBitmap != null) {
                Image(
                    bitmap = frameBitmap,
                    contentDescription = "末帧缩略图",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(34.dp)
                        .height(58.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .border(0.8.dp, Color(0xFF343B4A), RoundedCornerShape(7.dp))
                        .clickable { onPreviewFrame() },
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(statusColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Phone, tint = statusColor, size = 16.dp)
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(statusColor.copy(alpha = 0.18f))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = statusLabel,
                            color = statusColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (state.appName.isNotBlank()) {
                        Text(
                            text = state.appName,
                            color = Color(0xFFC5CCD9),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = conclusion,
                    color = Color(0xFFE4E8F2),
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.steps.isNotEmpty()) {
                    Text(
                        text = if (stepsExpanded) "收起 ${state.steps.size} 条操作记录 ▲" else "查看 ${state.steps.size} 条操作记录 ▼",
                        color = c.textMuted,
                        fontSize = 10.5.sp,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = stepsExpanded && state.steps.isNotEmpty(),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.28f))
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                state.steps.forEach { step ->
                    StepMiniRow(step = step)
                }
            }
        }
    }
}

@Composable
private fun PhoneMiniScreenBox(
    bitmap: ImageBitmap?,
    frozen: Boolean,
    appName: String,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .width(88.dp)
            .height(156.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0xFF0C0E13))
            .border(
                width = 1.dp,
                color = if (frozen) c.amber.copy(alpha = 0.65f) else Color(0xFF2B3140),
                shape = RoundedCornerShape(11.dp),
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = appName.ifBlank { "实时手机画面" },
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (frozen) "画面已定格" else "点击放大",
                    color = if (frozen) c.amber else Color.White.copy(alpha = 0.85f),
                    fontSize = 9.sp,
                )
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(6.dp),
            ) {
                PietoIcon(IconKind.Phone, tint = Color(0xFF6B7385), size = 22.dp)
                Text(
                    text = "等待画面…",
                    color = Color(0xFF7D8596),
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Composable
private fun StepMiniRow(step: PhoneStepItem) {
    val c = LocalPietoColors.current
    val dotColor = when (step.status) {
        "running" -> c.accent.light
        "failed", "error" -> c.danger
        else -> c.emerald
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = step.summary.ifBlank { step.tool },
            color = Color(0xFFC5CCD9),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LivePulseDot(
    color: Color,
    pulsing: Boolean,
) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "live_dot")
        val anim by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(750),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "dot_alpha",
        )
        anim
    } else {
        1f
    }

    Box(
        modifier = Modifier
            .size(7.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun FullScreenPhoneFrameDialog(
    bitmap: ImageBitmap,
    title: String,
    subtitle: String,
    onDismiss: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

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
            Image(
                bitmap = bitmap,
                contentDescription = title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 64.dp, horizontal = 12.dp)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val next = (scale * zoom).coerceIn(1f, 4f)
                            scale = next
                            offset = if (next > 1f) offset + pan else Offset.Zero
                        }
                    }
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y,
                    ),
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, color = Color.White, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            color = Color(0xFFB3B9C7),
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF232732))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Close, tint = Color.White, size = 14.dp)
                }
            }
        }
    }
}
