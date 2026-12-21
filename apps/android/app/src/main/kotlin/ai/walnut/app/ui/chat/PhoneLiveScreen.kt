package ai.walnut.app.ui.chat

import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.phone.WalnutPreviewTap
import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.model.PhoneLiveCardState
import android.graphics.BitmapFactory
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import ai.walnut.app.ui.theme.LocalWalnutColors

/**
 * 全屏手机实时画面页：画面按手机屏幕比例铺满整个屏幕，实时拉取当前任务的最新一帧，
 * 左上角提供返回按钮，返回待办列表。任务结束后停止拉帧，保留最后一帧。
 */
@Composable
fun PhoneLiveScreen(
    taskId: String,
    liveState: PhoneLiveCardState?,
    api: WalnutApiClient,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state = liveState ?: PhoneLiveCardState(taskId = taskId, status = "idle")
    val latestState by rememberUpdatedState(state)
    var frameBitmap by remember(taskId) { mutableStateOf<ImageBitmap?>(null) }
    var fetchedSeq by remember(taskId) { mutableLongStateOf(-1L) }
    var lifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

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

    // 进程内实时帧（低延迟）
    LaunchedEffect(taskId, state.isTerminal, lifecycleStarted) {
        if (!lifecycleStarted) return@LaunchedEffect
        WalnutPreviewTap.shared.latestFrameForTask(taskId)?.let { (seq, bytes) ->
            if (seq > fetchedSeq) {
                val bmp = withContext(Dispatchers.Default) {
                    runCatching { decodeDownsampledPhoneFrame(bytes, maxDim = 1440) }.getOrNull()
                }
                if (bmp != null) {
                    frameBitmap = bmp
                    fetchedSeq = seq
                }
            }
        }
        if (state.isTerminal) return@LaunchedEffect
        WalnutPreviewTap.shared.liveFrames.collect { frame ->
            if (frame == null || frame.taskId != taskId || frame.seq <= fetchedSeq) return@collect
            if (latestState.isTerminal) return@collect
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(frame.jpegBytes, maxDim = 1440) }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = frame.seq
            }
        }
    }

    // HTTP 兜底轮询，仅任务执行中
    LaunchedEffect(taskId, state.status, state.isTerminal, lifecycleStarted) {
        if (!lifecycleStarted) return@LaunchedEffect
        if (state.status == "idle") return@LaunchedEffect

        suspend fun pullLatestFrame() {
            val res = runCatching { api.getPhoneFrame(taskId) }.getOrNull() ?: return
            if (frameBitmap != null && res.frameSeq > 0L && res.frameSeq <= fetchedSeq) return
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(res.bytes, maxDim = 1440) }.getOrNull()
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
        if (latestState.status != "running") return@LaunchedEffect
        while (isActive && lifecycleStarted) {
            delay(900L)
            if (latestState.status != "running") break
            pullLatestFrame()
        }
    }

    // SSE 推送新帧序号时立即拉取
    LaunchedEffect(taskId, state.frameSeq, lifecycleStarted) {
        if (!lifecycleStarted) return@LaunchedEffect
        if (state.status == "idle" || state.isTerminal) return@LaunchedEffect
        if (state.frameSeq > fetchedSeq) {
            val res = runCatching { api.getPhoneFrame(taskId) }.getOrNull() ?: return@LaunchedEffect
            val bmp = withContext(Dispatchers.Default) {
                runCatching { decodeDownsampledPhoneFrame(res.bytes, maxDim = 1440) }.getOrNull()
            }
            if (bmp != null) {
                frameBitmap = bmp
                fetchedSeq = maxOf(fetchedSeq, res.frameSeq, state.frameSeq)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val bitmap = frameBitmap
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = state.appName.ifBlank { s.phoneLiveScreenHeader },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LiveScreenPulseDot(color = c.emerald, pulsing = true)
                Text(
                    text = s.phoneWaitingFrame,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(start = 12.dp, top = 10.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.62f))
                .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                .clickable { onBack() }
                .padding(start = 8.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            WalnutIcon(IconKind.ChevronLeft, tint = Color.White, size = 18.dp)
            Text(
                text = s.phoneLiveScreenBack,
                color = Color.White,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun LiveScreenPulseDot(
    color: Color,
    pulsing: Boolean,
) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "live_screen_dot")
        val anim by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(750),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "live_screen_dot_alpha",
        )
        anim
    } else {
        1f
    }
    Box(
        modifier = Modifier
            .size(8.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(color),
    )
}

private fun decodeDownsampledPhoneFrame(bytes: ByteArray, maxDim: Int = 1440): ImageBitmap? {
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
