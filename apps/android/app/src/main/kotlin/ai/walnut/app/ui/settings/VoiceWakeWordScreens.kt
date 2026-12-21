package ai.walnut.app.ui.settings

import ai.walnut.app.ambient.AmbientModelManager
import ai.walnut.app.ambient.ModelDownloadState
import ai.walnut.app.ambient.WakeVoiceStyle
import ai.walnut.app.ambient.WalnutVoiceSpeaker
import ai.walnut.app.ambient.WalnutWakeOverlayController
import ai.walnut.app.ambient.VoiceEnrollmentDialog
import ai.walnut.app.ambient.VoiceprintAudioPlayer
import ai.walnut.app.ambient.VoiceprintStore
import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.settings.WalnutAmbientAudioService
import ai.walnut.app.settings.WalnutAppLinkStore
import ai.walnut.app.ui.components.DotToggle
import ai.walnut.app.ui.components.HairlineDivider
import ai.walnut.app.ui.components.WalnutTextField
import ai.walnut.app.ui.components.SectionLabel
import ai.walnut.app.ui.components.SubpageTopBar
import ai.walnut.app.ui.components.TonalGroupCard
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.theme.LocalWalnutColors
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun buildWakeWordEnrollPrompts(wakePhrase: String): List<String> {
    val phrase = wakePhrase.trim().ifEmpty { "罗汉果" }
    return listOf(
        "「$phrase」",
        "「$phrase，今天天气怎么样」",
        "「$phrase，帮我定个十分钟后的计时器」",
    )
}

/**
 * 独立设置子页：「语音唤醒与声纹」
 * 承接从「听你所听」拆出的主用户声纹（「我（本人）」），并统一管理自定义唤醒词、桌面浮层权限与保活唤醒。
 */
@Composable
internal fun VoiceWakeWordPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val modelManager = remember(context) { AmbientModelManager(context) }
    val store = remember(modelManager) { modelManager.voiceprintStore }
    val modelDownloadState by modelManager.downloadState.collectAsState()
    val storeRevision by VoiceprintStore.revision.collectAsState()
    val audioPlayer = remember { VoiceprintAudioPlayer() }
    val playbackState by audioPlayer.playbackState.collectAsState()

    var config by remember { mutableStateOf(WalnutAppLinkStore.loadConfig(context)) }
    var phraseDraft by remember { mutableStateOf(config.wakeWordPhrase) }
    var hasUserVoiceprint by remember { mutableStateOf(false) }
    var hasUserSample by remember { mutableStateOf(false) }
    var overlayReady by remember { mutableStateOf(WalnutAppLinkStore.hasOverlayPermission(context)) }
    var micReady by remember { mutableStateOf(WalnutAppLinkStore.hasAudioPermission(context)) }
    var showEnrollDialog by remember { mutableStateOf(false) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun refreshAll() {
        config = WalnutAppLinkStore.loadConfig(context)
        overlayReady = WalnutAppLinkStore.hasOverlayPermission(context)
        micReady = WalnutAppLinkStore.hasAudioPermission(context)
        scope.launch {
            val (hasVp, hasAudio) = withContext(Dispatchers.IO) {
                store.hasUserVoiceprint() to store.hasUserSampleAudio()
            }
            hasUserVoiceprint = hasVp
            hasUserSample = hasAudio
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || WalnutAppLinkStore.hasAudioPermission(context)) {
            micReady = true
            pendingMicAction?.invoke()
        } else {
            state.showToast(s.listenToastMicDenied)
        }
        pendingMicAction = null
    }

    fun ensureMicAndRun(action: () -> Unit) {
        if (WalnutAppLinkStore.hasAudioPermission(context)) {
            action()
        } else {
            pendingMicAction = action
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun startEnrollPrimaryUser() {
        ensureMicAndRun {
            scope.launch {
                val ready = if (modelManager.isSpeakerModelReady()) {
                    true
                } else if (modelManager.hasBundledModels()) {
                    modelManager.ensureSpeakerModelReady()
                } else {
                    modelManager.downloadDefaultModels(allowMetered = false)
                }
                if (ready) {
                    showEnrollDialog = true
                    if (!modelManager.isAsrModelReady() && modelManager.hasBundledModels()) {
                        launch(Dispatchers.IO) { modelManager.ensureBundledModelsReady() }
                    }
                } else {
                    state.showToast("声纹模型准备失败，请稍后重试")
                }
            }
        }
    }

    fun saveAndSync(updated: ai.walnut.app.settings.AppLinkConfig) {
        WalnutAppLinkStore.saveConfig(context, updated)
        config = WalnutAppLinkStore.loadConfig(context)
        WalnutAmbientAudioService.syncWithConfig(context, config)
    }

    LaunchedEffect(Unit, storeRevision) { refreshAll() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshAll()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            audioPlayer.stop()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = "语音唤醒与声纹", onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // 1. 自定义呼唤词与唤醒开关
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel("呼唤词与后台唤醒")
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "语音唤醒",
                                    color = c.textPrimary,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (config.isWakeWordActive) {
                                        "亮屏或在桌面/其他应用里喊「${config.wakeWordPhrase}」即可唤出；关闭后可重新使用小爱同学等手机原生语音助手"
                                    } else {
                                        "设置呼唤词并开启后可随时喊出（开启期间小爱同学等原生语音助手的语音唤醒会受影响，关闭即可恢复）"
                                    },
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            DotToggle(
                                checked = config.wakeWordEnabled,
                                onCheckedChange = { enable ->
                                    if (enable) {
                                        val phrase = phraseDraft.trim()
                                        if (phrase.length < 2) {
                                            state.showToast("请先输入至少 2 个字的呼唤词（如：罗汉果）")
                                            return@DotToggle
                                        }
                                        ensureMicAndRun {
                                            saveAndSync(config.copy(wakeWordEnabled = true, wakeWordPhrase = phrase))
                                            state.showToast("已开启「$phrase」语音唤醒")
                                        }
                                    } else {
                                        saveAndSync(config.copy(wakeWordEnabled = false))
                                    }
                                },
                            )
                        }

                        HairlineDivider()

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "自定义呼唤词",
                                color = c.textPrimary,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(modifier = Modifier.weight(1f)) {
                                    WalnutTextField(
                                        value = phraseDraft,
                                        onValueChange = { phraseDraft = it.take(16) },
                                        placeholder = "例如：罗汉果",
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(c.accent.primary)
                                        .clickable {
                                            val clean = phraseDraft.trim()
                                            if (clean.length < 2) {
                                                state.showToast("呼唤词至少需要 2 个字")
                                            } else {
                                                saveAndSync(config.copy(wakeWordPhrase = clean))
                                                state.showToast("已保存呼唤词「$clean」")
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text("保存", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }

                        HairlineDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "仅本人声纹可唤醒",
                                    color = c.textPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = "录入主用户声纹后，旁人喊呼唤词不会误触发",
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            DotToggle(
                                checked = config.wakeWordRequireVoiceprint,
                                onCheckedChange = { checked ->
                                    saveAndSync(config.copy(wakeWordRequireVoiceprint = checked))
                                },
                            )
                        }

                        HairlineDivider()

                        Text(
                            text = "说明：开启后会在后台持续监听麦克风，小爱同学、小艺等手机自带原生语音助手的语音唤醒可能会受到影响（长按电源键仍可唤出）；关闭上方「语音唤醒」开关，即可重新使用手机原生语音助手。微信语音或通话时核桃 AI 会自动退让。",
                            color = c.textSecondary,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }

            // 2. 主用户声纹（原「听你所听」里的「我（本人）」）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.voiceprintSectionMe)
                TonalGroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = s.voiceprintMeLabel,
                                color = c.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (hasUserVoiceprint) "已录入，用于语音唤醒与区分你和旁人" else s.voiceprintMeNotRecorded,
                                color = c.textSecondary,
                                fontSize = 12.sp,
                            )
                        }
                        if (hasUserSample) {
                            val isActiveMe = playbackState.activeId == "__me__"
                            WakePillButton(
                                text = if (isActiveMe) "■ ${s.voiceprintStopSample}" else "▶ ${s.voiceprintPlaySample}",
                                accent = isActiveMe,
                                onClick = { audioPlayer.toggle("__me__", store.userSampleFile) },
                            )
                        }
                        val preparingPct = (modelDownloadState as? ModelDownloadState.Downloading)?.percent
                        WakePillButton(
                            text = when {
                                preparingPct != null -> "准备中 $preparingPct%"
                                hasUserVoiceprint -> s.voiceprintRerecordAction
                                else -> s.voiceprintRecordAction
                            },
                            accent = !hasUserVoiceprint,
                            enabled = preparingPct == null,
                            onClick = { startEnrollPrimaryUser() },
                        )
                    }
                }
            }

            // 2.5 回答语音风格（免费系统语音播报）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel("回答语音播报与语风")
                TonalGroupCard {
                    val activeStyle = WakeVoiceStyle.fromId(config.wakeVoiceStyleId)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "语音播报风格",
                                    color = c.textPrimary,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = "唤出回答后自动朗读（免费调用本机系统语音引擎）",
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            if (activeStyle != WakeVoiceStyle.Muted) {
                                WakePillButton(
                                    text = "▶ 试听",
                                    accent = false,
                                    onClick = {
                                        val phrase = config.wakeWordPhrase.ifBlank { "罗汉果" }
                                        WalnutVoiceSpeaker.speak(
                                            context,
                                            "你好呀，我是$phrase，有什么可以帮你的吗？",
                                            activeStyle,
                                        )
                                    },
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            WakeVoiceStyle.entries.forEach { style ->
                                val selected = style == activeStyle
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) c.accent.primary.copy(alpha = 0.16f) else c.background)
                                        .border(
                                            width = 1.dp,
                                            color = if (selected) c.accent.primary else c.hairline,
                                            shape = RoundedCornerShape(12.dp),
                                        )
                                        .clickable {
                                            saveAndSync(config.copy(wakeVoiceStyleId = style.id))
                                            if (style != WakeVoiceStyle.Muted) {
                                                val phrase = config.wakeWordPhrase.ifBlank { "罗汉果" }
                                                WalnutVoiceSpeaker.speak(
                                                    context,
                                                    "已切换为${style.label}，我是$phrase。",
                                                    style,
                                                )
                                            } else {
                                                WalnutVoiceSpeaker.stop()
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (style == WakeVoiceStyle.CampusGirl) "${style.label}（默认）" else style.label,
                                        color = if (selected) c.accent.primary else c.textPrimary,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                    if (selected) {
                                        Text(
                                            text = "使用中",
                                            color = c.accent.primary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. 桌面 / 跨应用上屏浮层权限与体验测试
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel("桌面与跨应用上屏显示")
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "显示在其他应用上层",
                                    color = c.textPrimary,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (overlayReady) "已授权，唤醒后将直接在桌面或其他应用上方浮现" else "开启后，喊呼唤词可直接在桌面或其他应用上方弹出",
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            WakePillButton(
                                text = if (overlayReady) "已开启" else "去开启",
                                accent = !overlayReady,
                                onClick = { WalnutAppLinkStore.openOverlayPermissionSettings(context) },
                            )
                        }
                        HairlineDivider()
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(c.background)
                                .border(1.dp, c.hairlineStrong, RoundedCornerShape(14.dp))
                                .clickable {
                                    if (!WalnutAppLinkStore.hasOverlayPermission(context)) {
                                        state.showToast("请先开启「显示在其他应用上层」权限")
                                        WalnutAppLinkStore.openOverlayPermissionSettings(context)
                                    } else {
                                        val phrase = phraseDraft.trim().ifEmpty { config.wakeWordPhrase }.ifEmpty { "罗汉果" }
                                        WalnutWakeOverlayController.showFromWakeWord(context, phrase)
                                    }
                                }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "试一下唤出上屏浮层",
                                color = c.textPrimary,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showEnrollDialog) {
        val activePhrase = phraseDraft.trim().ifEmpty { config.wakeWordPhrase }
        VoiceEnrollmentDialog(
            modelManager = modelManager,
            customPrompts = if (activePhrase.length >= 2) buildWakeWordEnrollPrompts(activePhrase) else null,
            onCompleted = {
                showEnrollDialog = false
                refreshAll()
                WalnutAmbientAudioService.notifyVoiceprintUpdated(context)
                state.showToast("主用户声纹已录入")
            },
            onDismiss = { showEnrollDialog = false },
        )
    }
}

/**
 * 开场引导第 2 步：自定义呼唤词 + 录入主用户声纹 + 开启桌面浮层权限。
 */
@Composable
internal fun WakeWordOnboardingStep(
    state: WalnutUiState,
    onBack: () -> Unit,
    onFinish: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val modelManager = remember(context) { AmbientModelManager(context) }
    val store = remember(modelManager) { modelManager.voiceprintStore }
    val modelDownloadState by modelManager.downloadState.collectAsState()
    val storeRevision by VoiceprintStore.revision.collectAsState()
    val audioPlayer = remember { VoiceprintAudioPlayer() }
    val playbackState by audioPlayer.playbackState.collectAsState()

    val initialCfg = remember { WalnutAppLinkStore.loadConfig(context) }
    var phraseDraft by remember { mutableStateOf(initialCfg.wakeWordPhrase.ifBlank { "" }) }
    var hasUserVoiceprint by remember { mutableStateOf(false) }
    var hasUserSample by remember { mutableStateOf(false) }
    var overlayReady by remember { mutableStateOf(WalnutAppLinkStore.hasOverlayPermission(context)) }
    var showEnrollDialog by remember { mutableStateOf(false) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun refreshState() {
        overlayReady = WalnutAppLinkStore.hasOverlayPermission(context)
        scope.launch {
            val (hasVp, hasAudio) = withContext(Dispatchers.IO) {
                store.hasUserVoiceprint() to store.hasUserSampleAudio()
            }
            hasUserVoiceprint = hasVp
            hasUserSample = hasAudio
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || WalnutAppLinkStore.hasAudioPermission(context)) {
            pendingMicAction?.invoke()
        } else {
            state.showToast(s.listenToastMicDenied)
        }
        pendingMicAction = null
    }

    fun launchEnroll() {
        val cleanPhrase = phraseDraft.trim()
        if (cleanPhrase.length < 2) {
            state.showToast("请先输入至少 2 个字的呼唤词（如：罗汉果）")
            return
        }
        val runEnroll: () -> Unit = {
            scope.launch {
                val ready = if (modelManager.isSpeakerModelReady()) {
                    true
                } else if (modelManager.hasBundledModels()) {
                    modelManager.ensureSpeakerModelReady()
                } else {
                    modelManager.downloadDefaultModels(allowMetered = false)
                }
                if (ready) {
                    showEnrollDialog = true
                    if (!modelManager.isAsrModelReady() && modelManager.hasBundledModels()) {
                        launch(Dispatchers.IO) { modelManager.ensureBundledModelsReady() }
                    }
                } else {
                    state.showToast("声纹模型准备失败，请稍后重试")
                }
            }
        }
        if (WalnutAppLinkStore.hasAudioPermission(context)) {
            runEnroll()
        } else {
            pendingMicAction = runEnroll
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(Unit, storeRevision) { refreshState() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshState()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            audioPlayer.stop()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "← 返回上一步",
            color = c.textSecondary,
            fontSize = 13.sp,
            modifier = Modifier.clickable { onBack() },
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "起个名字，录入你的声纹",
                color = c.textPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "像小爱同学一样，以后在桌面或其他应用里直接喊这个名字就能唤出；只认你的声音，声纹仅存在本机。",
                color = c.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
            )
        }

        // Step A: 输入呼唤词
        TonalGroupCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "1. 给助手起个呼唤词",
                    color = c.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                WalnutTextField(
                    value = phraseDraft,
                    onValueChange = { phraseDraft = it.take(16) },
                    placeholder = "例如：罗汉果",
                )
                Text(
                    text = "建议 2~5 个中文字符，顺口好念、不易误触发（当前离线语音模型以中文普通话为主，说英文识别度有限）。",
                    color = c.textSecondary,
                    fontSize = 12.sp,
                )
            }
        }

        // Step B: 录入主用户声纹
        TonalGroupCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "2. 录入主用户声纹",
                        color = c.textPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (hasUserVoiceprint) {
                            "已录入你的声音，设置页「语音唤醒与声纹」里也可随时试听或重录"
                        } else {
                            "跟着读 3 遍呼唤词，同时完成唤醒与本人声纹建档"
                        },
                        color = c.textSecondary,
                        fontSize = 12.sp,
                    )
                }
                if (hasUserSample) {
                    val isActiveMe = playbackState.activeId == "__me__"
                    WakePillButton(
                        text = if (isActiveMe) "■ 停止" else "▶ 试听",
                        accent = isActiveMe,
                        onClick = { audioPlayer.toggle("__me__", store.userSampleFile) },
                    )
                }
                val preparingPct = (modelDownloadState as? ModelDownloadState.Downloading)?.percent
                WakePillButton(
                    text = when {
                        preparingPct != null -> "准备中 $preparingPct%"
                        hasUserVoiceprint -> "重录"
                        else -> "开始录音"
                    },
                    accent = !hasUserVoiceprint,
                    enabled = preparingPct == null,
                    onClick = { launchEnroll() },
                )
            }
        }

        // Step C: 桌面/跨应用上屏权限
        TonalGroupCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "3. 允许在其他应用上层显示",
                        color = c.textPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (overlayReady) "已开启，喊出呼唤词时可直接浮现在屏幕上" else "用于在桌面或其他应用里直接弹出唤醒条和回复卡片",
                        color = c.textSecondary,
                        fontSize = 12.sp,
                    )
                }
                WakePillButton(
                    text = if (overlayReady) "已开启" else "去开启",
                    accent = !overlayReady,
                    onClick = { WalnutAppLinkStore.openOverlayPermissionSettings(context) },
                )
            }
        }

        // 风险与兼容说明（诚实告知系统助手冲突与耗电）
        TonalGroupCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "开启前说明",
                    color = c.amber,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "• 开启语音唤醒后，核桃 AI 会在后台持续监听呼唤词，小爱同学、小艺等安卓手机自带的原生语音助手可能会受到影响（长按电源键仍可正常唤出）。\n• 随时可在「设置 → 语音唤醒与声纹」关闭开关，关闭后即可重新使用手机原生语音助手；遇微信语音或通话时核桃 AI 会自动退让。",
                    color = c.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        val cleanPhrase = phraseDraft.trim()
        val canEnableWake = cleanPhrase.length >= 2 && hasUserVoiceprint
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(if (canEnableWake) c.accent.primary else c.surfaceCard)
                .then(
                    if (canEnableWake) Modifier
                    else Modifier.border(1.dp, c.hairlineStrong, RoundedCornerShape(18.dp)),
                )
                .clickable {
                    val cur = WalnutAppLinkStore.loadConfig(context)
                    if (cleanPhrase.length >= 2) {
                        val updated = cur.copy(
                            wakeWordEnabled = true,
                            wakeWordPhrase = cleanPhrase,
                            wakeWordRequireVoiceprint = true,
                        )
                        WalnutAppLinkStore.saveConfig(context, updated)
                        WalnutAmbientAudioService.syncWithConfig(context, updated)
                    }
                    onFinish()
                }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (canEnableWake) "完成并开启「$cleanPhrase」唤醒" else "先跳过，进入核桃 AI",
                color = if (canEnableWake) Color.White else c.textPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (canEnableWake) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onFinish() }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "暂不开启唤醒，直接进入",
                    color = c.textSecondary,
                    fontSize = 13.sp,
                )
            }
        }
    }

    if (showEnrollDialog) {
        VoiceEnrollmentDialog(
            modelManager = modelManager,
            customPrompts = buildWakeWordEnrollPrompts(phraseDraft),
            onCompleted = {
                showEnrollDialog = false
                refreshState()
                val cur = WalnutAppLinkStore.loadConfig(context)
                val clean = phraseDraft.trim()
                if (clean.length >= 2) {
                    WalnutAppLinkStore.saveConfig(context, cur.copy(wakeWordPhrase = clean))
                }
                WalnutAmbientAudioService.notifyVoiceprintUpdated(context)
                state.showToast("主用户声纹录入完成")
            },
            onDismiss = { showEnrollDialog = false },
        )
    }
}

@Composable
private fun WakePillButton(
    text: String,
    accent: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = LocalWalnutColors.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (accent) c.accent.primary else c.background)
            .then(
                if (accent) Modifier
                else Modifier.border(1.dp, c.hairlineStrong, RoundedCornerShape(12.dp)),
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = text,
            color = if (accent) Color.White else c.textPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
