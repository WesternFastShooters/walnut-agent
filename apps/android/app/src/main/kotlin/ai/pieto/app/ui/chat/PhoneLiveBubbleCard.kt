package ai.pieto.app.ui.chat

import ai.pieto.app.i18n.LocalPietoStrings

import ai.pieto.app.data.PietoApiClient
import ai.pieto.app.phone.PietoPreviewTap
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.model.PhoneLiveCardState
import ai.pieto.app.ui.theme.LocalPietoColors
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val state = liveState ?: PhoneLiveCardState(taskId = taskId, status = "idle")
    val latestState by rememberUpdatedState(state)
    var frameBitmap by remember(taskId) { mutableStateOf<ImageBitmap?>(null) }
    var fetchedSeq by remember(taskId) { mutableLongStateOf(-1L) }
    var fullScreenPreview by remember(taskId) { mutableStateOf(false) }
    var inViewport by remember(taskId) { mutableStateOf(true) }
    var lifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    // Lifecycle-aware polling: pause frame fetch on ON_STOP (background), resume on ON_START
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> lifecycleStarted = true
                Lifecycle.Event.ON_STOP -> lifecycleStarted = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Viewport-aware lifecycle: stop frame fetching immediately when card leaves LazyColumn composition
    DisposableEffect(taskId) {
        inViewport = true
        onDispose {
            inViewport = false
        }
    }

    // Direct in-process VirtualDisplay / preview stream (Mika-style zero-HTTP latency)
    LaunchedEffect(taskId, state.isTerminal, inViewport, lifecycleStarted) {
        if (!inViewport || !lifecycleStarted) return@LaunchedEffect
        PietoPreviewTap.shared.latestFrameForTask(taskId)?.let { (seq, bytes) ->
            if (seq > fetchedSeq) {
                val bmp = withContext(Dispatchers.Default) {
                    runCatching { decodeDownsampledPhoneFrame(bytes, maxDim = 720) }.getOrNull()
                }
                if (bmp != null) {
                    frameBitmap = bmp
                    fetchedSeq = seq
                }
            }
        }
        if (state.isTerminal) return@LaunchedEffect
        PietoPreviewTap.shared.liveFrames.collect { frame ->
            if (frame == null || frame.taskId != taskId || frame.seq <= fetchedSeq) return@collect
            if (latestState.isTerminal) return@collect
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(frame.jpegBytes, maxDim = 720) }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = frame.seq
            }
        }
    }

    // HTTP fallback only while task is actively running/attention (never poll idle or terminal historical cards)
    LaunchedEffect(taskId, state.status, state.isTerminal, state.needsAttention, inViewport, lifecycleStarted) {
        if (!inViewport || !lifecycleStarted) return@LaunchedEffect
        if (state.status == "idle") return@LaunchedEffect

        suspend fun pullLatestFrame() {
            val res = runCatching { api.getPhoneFrame(taskId) }.getOrNull() ?: return
            if (frameBitmap != null && res.frameSeq > 0L && res.frameSeq <= fetchedSeq) return
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(res.bytes, maxDim = 720) }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = maxOf(fetchedSeq, res.frameSeq)
            }
        }

        val cur = latestState
        if (frameBitmap == null || (cur.frameSeq > 0L && cur.frameSeq > fetchedSeq)) {
            pullLatestFrame()
        }

        if (latestState.status != "running") {
            return@LaunchedEffect
        }

        while (isActive && inViewport && lifecycleStarted) {
            delay(900L)
            if (latestState.status != "running") break
            pullLatestFrame()
        }
    }

    // React immediately whenever SSE pushes a higher frameSeq while active
    LaunchedEffect(taskId, state.frameSeq, inViewport, lifecycleStarted) {
        if (!inViewport || !lifecycleStarted) return@LaunchedEffect
        if (state.status == "idle" || state.isTerminal) return@LaunchedEffect
        if (state.frameSeq > fetchedSeq) {
            val res = runCatching { api.getPhoneFrame(taskId) }.getOrNull() ?: return@LaunchedEffect
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(res.bytes, maxDim = 720) }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = maxOf(fetchedSeq, res.frameSeq, state.frameSeq)
            }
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
        targetValue = if (needsAttention) Color(0xFF1F1910) else Color(0xFF0A0C10),
        animationSpec = tween(220),
        label = "phone_card_bg",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBg)
            .border(if (needsAttention) 1.3.dp else 1.dp, borderColor, RoundedCornerShape(16.dp)),
    ) {
        if (state.isTerminal) {
            TerminalPhoneStrip(
                state = state,
                frameBitmap = frameBitmap,
                onPreviewFrame = { if (frameBitmap != null) fullScreenPreview = true },
                onRetry = if (state.status == "failed") onRetry else null,
            )
        } else if (state.status == "idle") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PietoIcon(IconKind.Phone, tint = c.textSecondary, size = 16.dp)
                Text(
                    text = state.appName.ifBlank { s.phoneStatusQueued },
                    color = Color(0xFFC5CCD9),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            // Active State (Running / Confirm / Handoff): Full-card live screen canvas + minimal floating corners
            PhoneFullCardScreenCanvas(
                bitmap = frameBitmap,
                frozen = needsAttention,
                appName = state.appName,
                accentColor = when {
                    needsAttention -> c.amber
                    state.status == "queued" -> c.accent.light
                    else -> c.emerald
                },
                onPreviewFrame = { if (frameBitmap != null) fullScreenPreview = true },
                onStop = onStop,
            )

            // Confirm / Human Handoff Action Bar directly below the canvas when needed
            val prompt = state.pendingPrompt
            val handoff = state.handoffReason
            if (prompt != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF281F12))
                        .border(1.dp, c.amber.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val summary = buildString {
                        if (prompt.appName.isNotBlank()) append("[${prompt.appName}] ")
                        append(prompt.reason.ifBlank { s.phoneSensitiveConfirmTitle })
                        if (prompt.target.isNotBlank() && !prompt.reason.contains(prompt.target)) {
                            append(": ${prompt.target}")
                        }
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
                                text = s.phoneAllowOnce,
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
                                text = s.deny,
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
                        .padding(10.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF281F12))
                        .border(1.dp, c.amber.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = s.phoneHandoffNeeded(handoff),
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
                                text = s.phoneIWillHandle,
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
                                text = s.phoneDoneContinue,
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
            title = state.appName.ifBlank { s.phoneLiveScreenTitle },
            subtitle = state.currentAction,
            onDismiss = { fullScreenPreview = false },
        )
    }
}

@Composable
private fun PhoneFullCardScreenCanvas(
    bitmap: ImageBitmap?,
    frozen: Boolean,
    appName: String,
    accentColor: Color,
    onPreviewFrame: () -> Unit,
    onStop: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(360.dp)
            .background(Color(0xFF0A0C10))
            .clickable(enabled = bitmap != null) { onPreviewFrame() },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = appName.ifBlank { s.phoneLiveScreenHeader },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LivePulseDot(color = accentColor, pulsing = !frozen)
                PietoIcon(IconKind.Phone, tint = Color(0xFF6E778B), size = 30.dp)
            }
        }

        // Top-left minimal floating badge: pulsing dot + LIVE/Frozen (+ short appName if known)
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.58f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            LivePulseDot(color = accentColor, pulsing = !frozen)
            Text(
                text = if (frozen) s.phoneScreenFrozen else s.phoneScreenLive,
                color = if (frozen) c.amber else Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (appName.isNotBlank()) {
                Text(
                    text = appName,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Bottom-right compact floating Emergency Stop button
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(10.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(c.redTint.copy(alpha = 0.92f))
                .border(0.8.dp, c.danger.copy(alpha = 0.6f), RoundedCornerShape(9.dp))
                .clickable { onStop() }
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(
                text = s.phoneEmergencyStop,
                color = Color(0xFFFF8F82),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun TerminalPhoneStrip(
    state: PhoneLiveCardState,
    frameBitmap: ImageBitmap?,
    onPreviewFrame: () -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val (statusLabel, statusColor) = when (state.status) {
        "completed" -> s.phoneStatusDone to c.emerald
        "stopped" -> s.phoneStatusStopped to c.textSecondary
        else -> s.phoneStatusIncomplete to c.danger
    }
    val failureReason: String? = if (state.status == "failed") {
        state.currentAction.takeIf { it.isNotBlank() }
            ?: state.steps.lastOrNull { it.status == "failed" }?.summary?.takeIf { it.isNotBlank() }
            ?: state.steps.lastOrNull()?.summary?.takeIf { it.isNotBlank() }
            ?: "手机操作未能完成"
    } else null

    Column(modifier = Modifier.fillMaxWidth()) {
    if (frameBitmap != null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .background(Color(0xFF0A0C10))
                .clickable { onPreviewFrame() },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = frameBitmap,
                contentDescription = state.appName.ifBlank { s.phoneLastFrameThumb },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Text(
                    text = statusLabel,
                    color = statusColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.appName.isNotBlank()) {
                    Text(
                        text = state.appName,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PietoIcon(IconKind.Phone, tint = statusColor, size = 16.dp)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(statusColor.copy(alpha = 0.18f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = statusLabel,
                    color = statusColor,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state.appName.isNotBlank()) {
                Text(
                    text = state.appName,
                    color = Color(0xFFC5CCD9),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    if (failureReason != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1D1214))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = failureReason,
                color = Color(0xFFFFB4B8),
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onRetry != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(c.danger.copy(alpha = 0.22f))
                        .border(1.dp, c.danger.copy(alpha = 0.5f), CircleShape)
                        .clickable { onRetry() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "重试",
                        color = Color(0xFFFFD5D7),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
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

private fun decodeDownsampledPhoneFrame(bytes: ByteArray, maxDim: Int = 480): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val outW = bounds.outWidth
    val outH = bounds.outHeight
    if (outW <= 0 || outH <= 0) return null
    var sample = 1
    var curW = outW
    var curH = outH
    while (curW / 2 >= maxDim || curH / 2 >= maxDim) {
        sample *= 2
        curW /= 2
        curH /= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample.coerceAtLeast(1)
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}
