package ai.pieto.app.ui.chat

import ai.pieto.app.data.PietoApiClient
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.ambient.AmbientModelManager
import ai.pieto.app.runtime.PietoRuntimeController
import ai.pieto.app.settings.AmbientMode
import ai.pieto.app.settings.PietoAmbientAudioService
import ai.pieto.app.settings.PietoAppLinkStore
import ai.pieto.app.ui.components.BubbleContextAction
import ai.pieto.app.ui.components.BubbleContextMenuOverlay
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.LowBalanceBanner
import ai.pieto.app.ui.components.NativeSelectableText
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.PietoLogoIcon
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.components.openDeepSeekTopUp
import ai.pieto.app.ui.model.ActiveTaskItem
import ai.pieto.app.ui.model.ChatFlowEntry
import ai.pieto.app.ui.model.ChatMessage
import ai.pieto.app.ui.model.ConnectCardItem
import ai.pieto.app.ui.model.EngineState
import ai.pieto.app.ui.model.HomeTab
import ai.pieto.app.ui.model.MessageSegment
import ai.pieto.app.ui.model.PendingApprovalItem
import ai.pieto.app.ui.model.PhoneLiveCardState
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.model.QuoteRef
import ai.pieto.app.ui.model.ReceiptItem
import ai.pieto.app.ui.model.ReceiptTone
import ai.pieto.app.ui.model.ScheduledTaskItem
import ai.pieto.app.ui.model.TaskTone
import ai.pieto.app.ui.model.previewText
import ai.pieto.app.ui.summary.SummaryBoardView
import ai.pieto.app.ui.summary.SummaryEditorOverlay
import ai.pieto.app.ui.theme.LocalPietoColors
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

private const val TIME_DIVIDER_GAP_MS = 10L * 60L * 1000L

@Composable
fun ChatHomeScreen(
    state: PietoUiState,
) {
    val c = LocalPietoColors.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val s = LocalPietoStrings.current
    val listState = rememberLazyListState()
    val composersByChannel = remember { mutableStateMapOf<String, InlineMediaComposerController>() }
    val composer = composersByChannel.getOrPut(state.activeChannelId) { InlineMediaComposerController() }
    val visibleMsgs = state.visibleMessages
    val flowItems = state.visibleChatFlow
    var approvalPage by remember { mutableStateOf(0) }
    var connectPage by remember { mutableStateOf(0) }
    val voiceInput = remember(context, coroutineScope) {
        ChatVoiceInputController.create(context, coroutineScope)
    }
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    fun dismissKeyboard() {
        focusManager.clearFocus(force = true)
        softwareKeyboardController?.hide()
    }

    var isVoiceInputMode by rememberSaveable { mutableStateOf(false) }
    var isVoiceHoldPressed by remember { mutableStateOf(false) }
    var isVoiceCancelZone by remember { mutableStateOf(false) }
    var voiceOverlayBounds by remember { mutableStateOf<Rect?>(null) }
    var voiceHoldBoxCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var bottomOverlayHeightPx by remember { mutableIntStateOf(0) }

    DisposableEffect(voiceInput) {
        onDispose { voiceInput.release() }
    }

    fun triggerSend() {
        val targetChannelId = state.activeChannelId
        val targetComposer = composersByChannel.getOrPut(targetChannelId) { InlineMediaComposerController() }
        if (!targetComposer.canSend || state.isSendingInChannel(targetChannelId)) return
        val savedField = targetComposer.fieldValue
        val savedAttachments = targetComposer.attachments.toList()
        val segs = targetComposer.exportSegments()
        val raw = targetComposer.exportPlainText()
        if (state.engineState == EngineState.Ready) {
            targetComposer.clear()
        }
        state.plusDrawerOpen = false
        state.sendSegmentsMessage(
            segments = segs,
            rawText = raw,
            onRestoreDraft = {
                if (!targetComposer.canSend) {
                    targetComposer.restoreDraft(savedField, savedAttachments)
                }
            },
        )
    }

    val startVoiceCapture: () -> Unit = {
        state.plusDrawerOpen = false
        val targetChannelId = state.activeChannelId
        val targetComposer = composer
        voiceInput.startRecording(
            onTranscribed = { recognized ->
                targetComposer.insertText(recognized)
                if (state.activeChannelId == targetChannelId &&
                    state.engineState == EngineState.Ready &&
                    !state.isSendingInChannel(targetChannelId)
                ) {
                    triggerSend()
                } else {
                    isVoiceInputMode = false
                }
            },
            onError = { err ->
                val msg = when (err) {
                    ChatVoiceInputError.MODEL_NOT_READY -> s.toastVoiceModelNotReady
                    ChatVoiceInputError.MIC_UNAVAILABLE -> s.toastVoiceMicUnavailable
                    ChatVoiceInputError.TOO_SHORT -> s.toastVoiceTooShort
                    ChatVoiceInputError.NO_SPEECH_DETECTED -> s.toastVoiceNoSpeech
                }
                state.showToast(msg)
            },
        )
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted: Boolean ->
        if (!granted) {
            state.showToast(s.listenToastMicDenied)
        }
    }

    val ambientModels = remember(context) { AmbientModelManager(context) }
    var pendingAmbientMode by remember { mutableStateOf(AmbientMode.Passive) }
    var showAmbientConsentDialog by remember { mutableStateOf(false) }
    var showAmbientModePicker by remember { mutableStateOf(false) }
    var onAmbientMicGranted by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun ambientErrorText(code: String, msg: String): String = when (code) {
        "CONSENT_REQUIRED" -> s.ambientTacticalNeedsConsent
        "QWEN_KEY_MISSING", "QWEN_WORKSPACE_ID_MISSING", "QWEN_NOT_CONFIGURED", "QWEN_DISABLED" -> s.ambientTacticalNeedsQwen
        "LOCAL_MODEL_NOT_READY" -> s.ambientTacticalNeedsModel
        else -> s.ambientEnableFailed(msg.ifBlank { code })
    }

    fun applyAmbientState(enabled: Boolean, mode: AmbientMode) {
        state.applyAmbientMode(context, enabled, mode) { code, msg ->
            state.showToast(ambientErrorText(code, msg))
            if (code.startsWith("QWEN")) state.openSubpage(ai.pieto.app.ui.model.Subpage.QwenModel)
        }
    }

    fun enterTacticalAfterChecks() {
        if (!state.ambientConsentGranted) {
            showAmbientConsentDialog = true
            return
        }
        if (!PietoRuntimeController.hasQwenConfig(context) && !state.ambientQwenConfigured) {
            state.showToast(s.ambientTacticalNeedsQwen)
            state.openSubpage(ai.pieto.app.ui.model.Subpage.QwenModel)
            return
        }
        val modelsReady = runCatching {
            ambientModels.isVadModelReady() && ambientModels.isSpeakerModelReady() && ambientModels.isAsrModelReady()
        }.getOrDefault(false)
        if (!modelsReady) {
            coroutineScope.launch { runCatching { ambientModels.ensureBundledModelsReady() } }
            state.showToast(s.ambientTacticalNeedsModel)
            return
        }
        applyAmbientState(true, AmbientMode.Tactical)
    }

    val ambientPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted: Boolean ->
        if (granted) {
            val cb = onAmbientMicGranted
            onAmbientMicGranted = null
            cb?.invoke()
        } else {
            onAmbientMicGranted = null
            state.showToast(s.listenToastMicDenied)
        }
    }

    fun requestAmbientMode(mode: AmbientMode) {
        showAmbientModePicker = false
        when (mode) {
            AmbientMode.Off -> {
                if (state.ambientEnabled) {
                    applyAmbientState(false, AmbientMode.Passive)
                    state.showToast(s.ambientModeSwitched(s.ambientModeOff))
                }
            }
            AmbientMode.Passive -> {
                if (!PietoAppLinkStore.hasAudioPermission(context)) {
                    onAmbientMicGranted = {
                        applyAmbientState(true, AmbientMode.Passive)
                        state.showToast(s.ambientModeSwitched(s.ambientModePassive))
                    }
                    ambientPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    applyAmbientState(true, AmbientMode.Passive)
                    state.showToast(s.ambientModeSwitched(s.ambientModePassive))
                }
            }
            AmbientMode.Tactical -> {
                if (!PietoAppLinkStore.hasAudioPermission(context)) {
                    onAmbientMicGranted = { enterTacticalAfterChecks() }
                    ambientPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    return
                }
                enterTacticalAfterChecks()
            }
        }
    }

    val onEnterVoiceMode: () -> Unit = {
        state.plusDrawerOpen = false
        dismissKeyboard()
        isVoiceInputMode = true
        if (!PietoAppLinkStore.hasAudioPermission(context)) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    var unreadBelowCount by remember(state.activeChannelId) { mutableIntStateOf(0) }

    val isNearBottom by remember(visibleMsgs.size) {
        derivedStateOf {
            if (visibleMsgs.isEmpty()) return@derivedStateOf true
            // 倒序列表：index 0 是最新消息，它仍在视口内即视为贴底
            listState.firstVisibleItemIndex <= 1
        }
    }

    LaunchedEffect(isNearBottom) {
        if (isNearBottom && unreadBelowCount > 0) {
            unreadBelowCount = 0
        }
    }

    // Real system photo picker (inserts inline image chip at cursor with encoded base64 payload)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            coroutineScope.launch {
                val (meta, encoded) = withContext(Dispatchers.IO) {
                    val m = resolvePickedUriMeta(context, uri, isImage = true)
                    val enc = encodeImageUriToBase64(context, uri)
                    m to enc
                }
                val shortLabel = meta.displayName.substringBeforeLast('.').take(10).ifBlank { s.chatPhoto }
                composer.insertImage(
                    uri = uri.toString(),
                    mimeType = encoded?.mimeType ?: meta.mimeType,
                    label = shortLabel,
                    width = encoded?.width?.takeIf { it > 0 } ?: meta.width,
                    height = encoded?.height?.takeIf { it > 0 } ?: meta.height,
                    dataBase64 = encoded?.dataBase64,
                )
            }
        }
    }

    var pendingCameraCapturePath by rememberSaveable { mutableStateOf<String?>(null) }

    // Real system full-resolution camera capture via FileProvider (EXIF-normalized & downscaled consistently with gallery)
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success: Boolean ->
        val capturePath = pendingCameraCapturePath
        pendingCameraCapturePath = null
        if (capturePath.isNullOrBlank()) return@rememberLauncherForActivityResult
        if (!success) {
            runCatching { File(capturePath).delete() }
            return@rememberLauncherForActivityResult
        }
        coroutineScope.launch {
            val captureFile = File(capturePath)
            val encoded = withContext(Dispatchers.IO) {
                if (!captureFile.exists() || captureFile.length() <= 0L) {
                    runCatching { captureFile.delete() }
                    return@withContext null
                }
                val enc = encodeImageUriToBase64(context, Uri.fromFile(captureFile))
                if (enc == null) {
                    runCatching { captureFile.delete() }
                    return@withContext null
                }
                if (enc.width > 0 && enc.height > 0 && enc.mimeType == "image/jpeg") {
                    runCatching {
                        val normalizedBytes = Base64.decode(enc.dataBase64, Base64.DEFAULT)
                        if (normalizedBytes.isNotEmpty()) {
                            val tmp = File(captureFile.parentFile, "${captureFile.name}.tmp")
                            tmp.writeBytes(normalizedBytes)
                            if (!tmp.renameTo(captureFile)) {
                                captureFile.writeBytes(normalizedBytes)
                                tmp.delete()
                            }
                        }
                    }
                }
                enc
            }
            if (encoded != null) {
                composer.insertImage(
                    uri = Uri.fromFile(captureFile).toString(),
                    mimeType = encoded.mimeType,
                    label = s.chatTakePhoto,
                    width = encoded.width,
                    height = encoded.height,
                    dataBase64 = encoded.dataBase64,
                )
            } else {
                state.showToast(s.toastOpenCameraFailed)
            }
        }
    }

    // Real system document picker (inserts inline file chip at cursor with encoded base64 payload)
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            coroutineScope.launch {
                val (meta, encoded) = withContext(Dispatchers.IO) {
                    val m = resolvePickedUriMeta(context, uri, isImage = false)
                    val enc = encodeFileUriToBase64(context, uri)
                    m to enc
                }
                if (encoded?.tooLarge == true) {
                    state.showToast(s.toastFileTooLarge)
                    return@launch
                }
                composer.insertFile(
                    uri = uri.toString(),
                    name = meta.displayName,
                    mimeType = meta.mimeType,
                    sizeBytes = encoded?.sizeBytes?.takeIf { it > 0L } ?: meta.sizeBytes,
                    dataBase64 = encoded?.dataBase64,
                )
            }
        }
    }

    // Scroll to explicitly requested message (e.g. search jump or clickable quote jump)
    LaunchedEffect(state.scrollToMsgId, state.activeChannelId, state.activeHomeTab, visibleMsgs.size) {
        val targetId = state.scrollToMsgId ?: return@LaunchedEffect
        if (state.activeHomeTab != HomeTab.Chat) return@LaunchedEffect
        val idx = flowItems.indexOfLast { it is ChatFlowEntry.Message && it.msg.id == targetId }
        if (idx >= 0) {
            val reversedIndex = flowItems.lastIndex - idx
            listState.animateScrollToItem(reversedIndex)
            state.scrollToMsgId = null
        }
    }

    // Auto-clear search/quote jump highlight after 1.5s
    LaunchedEffect(state.highlightedMsgId) {
        if (state.highlightedMsgId != null) {
            delay(1500)
            state.highlightedMsgId = null
        }
    }

    // Scrolled near the top: page in older history from the backend (beforeId paging).
    // Reverse layout puts older rows at higher indices; keys keep the viewport anchored when they are appended.
    LaunchedEffect(state.activeChannelId, listState) {
        val channelId = state.activeChannelId
        snapshotFlow {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            val maxVisibleIndex = info.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
            // Only react to the user scrolling up (forward in reverse layout), not initial layout.
            listState.lastScrolledForward &&
                total > 0 &&
                maxVisibleIndex >= total - 4
        }.collect { nearTop ->
            if (nearTop && state.activeHomeTab == HomeTab.Chat) {
                state.loadOlderMessages(channelId)
            }
        }
    }

    // Scroll to bottom when switching channel in Chat tab
    LaunchedEffect(state.activeChannelId, visibleMsgs.isNotEmpty()) {
        unreadBelowCount = 0
        if (state.scrollToMsgId == null && visibleMsgs.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    // Forced smooth scroll to bottom when user sends a message
    LaunchedEffect(state.forceScrollBottomSeq) {
        if (state.forceScrollBottomSeq > 0 && state.activeHomeTab == HomeTab.Chat && visibleMsgs.isNotEmpty()) {
            unreadBelowCount = 0
            listState.animateScrollToItem(0)
        }
    }

    // Smart auto-scroll on incoming SSE messages: scroll if near bottom, else increment floating badge
    LaunchedEffect(state.incomingMsgSeq) {
        if (state.incomingMsgSeq > 0 && state.activeHomeTab == HomeTab.Chat && visibleMsgs.isNotEmpty()) {
            if (isNearBottom) {
                unreadBelowCount = 0
                listState.animateScrollToItem(0)
            } else {
                unreadBelowCount++
            }
        }
    }

    val canSwipeOpenDrawer = !state.drawerOpen &&
        state.currentSubpage == null &&
        state.contextMenuMsg == null &&
        !state.showUsageSheet &&
        state.expandedSummary == null &&
        !isVoiceHoldPressed

    val canSwipeOpenDrawerState = androidx.compose.runtime.rememberUpdatedState(canSwipeOpenDrawer)
    val swipeOpenModifier = Modifier.pointerInput(Unit) {
            val triggerDistancePx = with(density) { 48.dp.toPx() }
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                if (!canSwipeOpenDrawerState.value) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                    }
                    return@awaitEachGesture
                }
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dx = change.position.x - down.position.x
                    val dy = change.position.y - down.position.y
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) break
                    if (dx < -touchSlop) break
                    if (dx >= triggerDistancePx && abs(dx) > abs(dy) * 1.4f) {
                        event.changes.forEach { it.consume() }
                        dismissKeyboard()
                        state.drawerOpen = true
                        if (change.pressed) {
                            while (true) {
                                val drain = awaitPointerEvent(PointerEventPass.Initial)
                                drain.changes.forEach { it.consume() }
                                if (drain.changes.none { it.pressed }) break
                            }
                        }
                        break
                    }
                    if (!change.pressed) break
                }
            }
        }

    // 选取文字模式下，点按气泡以外的任意位置都会退出选取状态，让气泡恢复成普通气泡和长按菜单
    val hasSelectText = state.selectTextMsg != null
    val dismissSelectModifier = Modifier.pointerInput(hasSelectText) {
        if (!hasSelectText) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            state.selectTextMsg = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .imePadding()
            .then(swipeOpenModifier)
            .then(dismissSelectModifier),
    ) {
        // Main Content: switches cleanly between Chat / Todo / Summary
        AnimatedContent(
            targetState = state.activeHomeTab,
            transitionSpec = { fadeIn(tween(170)) togetherWith fadeOut(tween(130)) },
            label = "home_tab",
            modifier = Modifier.fillMaxSize(),
        ) { tab ->
            when (tab) {
                HomeTab.Chat -> {
                    Box(modifier = Modifier.fillMaxSize()) {
                        val showStartupLoading =
                            state.engineState == EngineState.Starting && visibleMsgs.isEmpty()
                        val showStartingBanner = state.engineState != EngineState.Ready &&
                            state.engineState != EngineState.Starting &&
                            !showStartupLoading
                        if (showStartingBanner) {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .zIndex(5f)
                                    .statusBarsPadding()
                                    .padding(top = 58.dp, start = 14.dp, end = 14.dp)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                when (state.engineState) {
                                    EngineState.Starting, EngineState.Offline -> {
                                        val isRetrying = state.engineState == EngineState.Starting
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(c.surfaceElevated)
                                                .border(1.dp, c.amber.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                                                .clickable {
                                                    PietoRuntimeController.start(context)
                                                    state.restartBackendSync()
                                                    state.showToast(s.engineRetryingToast)
                                                }
                                                .padding(horizontal = 14.dp, vertical = 9.dp),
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
                                                text = if (isRetrying) {
                                                    s.engineRetryingBanner
                                                } else {
                                                    state.runtimeErrorMessage ?: s.engineOfflineBanner
                                                },
                                                color = if (!isRetrying && !state.runtimeErrorMessage.isNullOrBlank()) c.danger else c.amber,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            PietoIcon(IconKind.Refresh, tint = c.amber, size = 14.dp)
                                        }
                                    }
                                    EngineState.NeedsApiKey -> {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(c.surfaceElevated)
                                                .border(1.dp, c.amber.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                                                .clickable { state.openApiKeySettings() }
                                                .padding(horizontal = 14.dp, vertical = 9.dp),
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
                                                text = s.apiKeyMissingBanner,
                                                color = c.amber,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            PietoIcon(IconKind.Settings, tint = c.amber, size = 14.dp)
                                        }
                                    }
                                    EngineState.Ready -> Unit
                                }
                            }
                        }
                        if (showStartupLoading) {
                            EngineStartupLoading(
                                bottomPadding = if (state.plusDrawerOpen) 220.dp else 128.dp,
                            )
                        } else if (visibleMsgs.isEmpty()) {
                            ChatEmptyState(
                                isRoot = state.currentChannel.isRoot,
                                channelName = state.currentChannel.name,
                                engineState = state.engineState,
                                bottomPadding = if (state.plusDrawerOpen) 220.dp else 128.dp,
                                onConfigureKey = { state.openApiKeySettings() },
                                onRetryEngine = {
                                    PietoRuntimeController.start(context)
                                    state.restartBackendSync()
                                    state.showToast(s.engineRetryingToast)
                                },
                                onSelectPrompt = { prompt -> composer.setText(prompt) },
                            )
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                reverseLayout = true,
                                contentPadding = PaddingValues(
                                    start = 14.dp,
                                    end = 14.dp,
                                    top = 114.dp,
                                    bottom = if (state.plusDrawerOpen) {
                                        220.dp
                                    } else {
                                        maxOf(120.dp, with(density) { bottomOverlayHeightPx.toDp() } + 12.dp)
                                    },
                                ),
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
                            ) {
                                itemsIndexed(flowItems.asReversed(), key = { _, e -> e.key }) { reversedIndex, entry ->
                                    when (entry) {
                                        is ChatFlowEntry.Receipt -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 2.dp),
                                            ) {
                                                ReceiptRow(
                                                    receipt = entry.receipt,
                                                    onAction = { state.onReceiptAction(entry.receipt) },
                                                )
                                            }
                                        }
                                        is ChatFlowEntry.Message -> {
                                            val msg = entry.msg
                                            val index = flowItems.lastIndex - reversedIndex
                                            var prev: ChatMessage? = null
                                            for (i in index - 1 downTo 0) {
                                                val candidate = flowItems[i]
                                                if (candidate is ChatFlowEntry.Message) {
                                                    prev = candidate.msg
                                                    break
                                                }
                                            }
                                            val showDivider = shouldShowTimeDivider(prev, msg)

                                            Column(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                if (showDivider) {
                                                    TimeDividerPill(
                                                        label = PietoApiClient.formatTimeDivider(msg.timestampMs, s),
                                                    )
                                                }

                                                val isHighlighted = state.highlightedMsgId == msg.id
                                                val rowBg by animateColorAsState(
                                                    targetValue = if (isHighlighted) c.accent.primary.copy(alpha = 0.24f) else Color.Transparent,
                                                    animationSpec = tween(450),
                                                    label = "msg_highlight",
                                                )
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(18.dp))
                                                        .background(rowBg)
                                                        .padding(vertical = 2.dp),
                                                ) {
                                                    MessageRow(
                                                        msg = msg,
                                                        state = state,
                                                        selectionActive = state.selectTextMsg?.id == msg.id,
                                                        onLongPress = { anchorBounds, touchOffset ->
                                                            if (!(msg is ChatMessage.AiPlain && msg.isPending)) {
                                                                state.openContextMenu(msg, anchorBounds, touchOffset)
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (visibleMsgs.isNotEmpty() && state.isLoadingOlderHistory(state.activeChannelId)) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 118.dp)
                                    .size(18.dp),
                                color = c.accent.primary,
                                strokeWidth = 2.dp,
                            )
                        }

                        // Floating "回到底部" pill when scrolled up or unread incoming messages exist
                        val showScrollPill = (!isNearBottom && visibleMsgs.size > 4) || unreadBelowCount > 0
                        AnimatedVisibility(
                            visible = showScrollPill,
                            enter = fadeIn(tween(160)),
                            exit = fadeOut(tween(140)),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .navigationBarsPadding()
                                .padding(
                                    end = 16.dp,
                                    bottom = if (state.plusDrawerOpen) 196.dp else 94.dp,
                                ),
                        ) {
                            val scrollPillBg = if (c.isDark) Color(0xFF1D2028) else c.surfaceCard
                            val scrollPillBorder = if (c.isDark) Color(0xFF323846) else c.hairlineStrong
                            val scrollPillText = if (c.isDark) Color(0xFFE5EAF4) else c.textPrimary
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(scrollPillBg)
                                    .border(1.dp, scrollPillBorder, CircleShape)
                                    .clickable {
                                        unreadBelowCount = 0
                                        coroutineScope.launch {
                                            if (visibleMsgs.isNotEmpty()) {
                                                listState.animateScrollToItem(0)
                                            }
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (unreadBelowCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(c.accent.primary),
                                    )
                                }
                                Text(
                                    text = if (unreadBelowCount > 0) s.chatNewMessagesDown(unreadBelowCount) else s.chatBackToBottom,
                                    color = scrollPillText,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                HomeTab.Todo -> TodoBoardView(state = state)

                HomeTab.Summary -> SummaryBoardView(state = state)
            }
        }

        // Top Fade Bar: Left Menu Button (+ subtle sub-channel tag) + Right 3-Icon Pill Group
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to c.background,
                        0.68f to c.background,
                        0.86f to c.background.copy(alpha = 0.80f),
                        1f to Color.Transparent,
                    ),
                )
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard)
                        .border(1.dp, c.hairlineStrong, CircleShape)
                        .clickable {
                            dismissKeyboard()
                            state.drawerOpen = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Menu, tint = c.textPrimary, size = 18.dp)
                }

                if (state.activeHomeTab == HomeTab.Summary) {
                    Text(
                        text = LocalPietoStrings.current.tabSummary,
                        color = c.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else if (state.activeHomeTab == HomeTab.Todo) {
                    Text(
                        text = LocalPietoStrings.current.tabTodo,
                        color = c.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else if (!state.currentChannel.isRoot) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.surfaceCard)
                            .border(1.dp, c.hairlineStrong, CircleShape)
                            .clickable {
                                dismissKeyboard()
                                state.drawerOpen = true
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(state.currentChannel.iconTint),
                        )
                        Text(
                            text = state.currentChannel.name,
                            color = c.textPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (state.activeHomeTab == HomeTab.Chat) {
                    val ambientOn = state.ambientEnabled
                    val isActive = ambientOn && state.ambientMode == AmbientMode.Tactical
                    val tacticalStatus = when (state.ambientQwenConnection) {
                        "ready" -> ""
                        "connecting" -> s.socialConnecting
                        "reconnecting" -> s.socialReconnecting
                        "error" -> s.socialDegraded
                        else -> ""
                    }
                    val modeLabel = when {
                        !ambientOn -> s.ambientModeOff
                        isActive -> if (tacticalStatus.isNotBlank()) "${s.ambientModeActive} · $tacticalStatus" else s.ambientModeActive
                        else -> s.ambientModePassive
                    }
                    val chipText = if (ambientOn && state.ambientBucketCount > 0) {
                        "$modeLabel · ${state.ambientBucketCount}"
                    } else {
                        modeLabel
                    }
                    val dotColor = when {
                        !ambientOn -> c.textMuted
                        isActive -> c.accent.primary
                        else -> c.emerald
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (isActive) c.accent.primary.copy(alpha = 0.16f) else c.surfaceCard)
                                .border(
                                    1.dp,
                                    when {
                                        isActive -> c.accent.primary.copy(alpha = 0.6f)
                                        !ambientOn -> c.hairline
                                        else -> c.hairlineStrong
                                    },
                                    CircleShape,
                                )
                                .clickable {
                                    dismissKeyboard()
                                    showAmbientModePicker = true
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            Text(
                                text = chipText,
                                color = when {
                                    isActive -> c.accent.primary
                                    !ambientOn -> c.textSecondary
                                    else -> c.textPrimary
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (ambientOn) {
                            AmbientSoundBars(
                                color = if (isActive) c.accent.primary else c.emerald,
                            )
                        }
                    }
                    if (showAmbientModePicker) {
                        val currentChoice = when {
                            !ambientOn -> AmbientMode.Off
                            state.ambientMode == AmbientMode.Tactical -> AmbientMode.Tactical
                            else -> AmbientMode.Passive
                        }
                        AlertDialog(
                            onDismissRequest = { showAmbientModePicker = false },
                            title = { Text(text = s.ambientModePickerTitle) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf(
                                        AmbientMode.Off to s.ambientModeOff,
                                        AmbientMode.Passive to s.ambientModePassive,
                                        AmbientMode.Tactical to s.ambientModeActive,
                                    ).forEach { (mode, label) ->
                                        val selected = mode == currentChoice
                                        Text(
                                            text = if (selected) "✓ $label" else label,
                                            color = if (selected) c.accent.primary else c.textPrimary,
                                            fontSize = 15.sp,
                                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { requestAmbientMode(mode) }
                                                .padding(horizontal = 8.dp, vertical = 10.dp),
                                        )
                                    }
                                }
                            },
                            confirmButton = {},
                            dismissButton = {
                                TextButton(onClick = { showAmbientModePicker = false }) {
                                    Text(text = s.cancel)
                                }
                            },
                        )
                    }
                    if (showAmbientConsentDialog) {
                        AlertDialog(
                            onDismissRequest = { showAmbientConsentDialog = false },
                            title = { Text(text = s.consentTitle) },
                            text = { Text(text = s.consentBody) },
                            confirmButton = {
                                TextButton(onClick = {
                                    showAmbientConsentDialog = false
                                    state.recordQwenAudioConsent(context, true)
                                    enterTacticalAfterChecks()
                                }) {
                                    Text(text = s.consentAgree)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showAmbientConsentDialog = false }) {
                                    Text(text = s.consentDecline)
                                }
                            },
                        )
                    }
                }
            }

            TopRightModePill(
                activeTab = state.activeHomeTab,
                todoBadge = state.openTaskCount,
                todoRunning = state.runningTaskCount > 0,
                onSelect = {
                    dismissKeyboard()
                    state.selectHomeTab(it)
                    state.plusDrawerOpen = false
                },
            )
        }

        // Minimal Bottom Fade Input Area (only shown on Chat tab)
        if (state.activeHomeTab == HomeTab.Chat) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { bottomOverlayHeightPx = it.height }
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.32f to c.background.copy(alpha = 0.92f),
                            1f to c.background,
                        ),
                    )
                    .navigationBarsPadding()
                    .padding(start = 14.dp, end = 14.dp, top = 22.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Pending General Agent Approval Dock (DSH @deepseek-ai/dsh-user-approval)
                val approvals = state.visiblePendingApprovals
                val safeApprovalIndex = if (approvals.isEmpty()) 0 else approvalPage.coerceIn(0, approvals.lastIndex)
                val topApproval = approvals.getOrNull(safeApprovalIndex)
                AnimatedVisibility(
                    visible = topApproval != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (topApproval != null) {
                        AgentApprovalDockCard(
                            approval = topApproval,
                            queueIndex = safeApprovalIndex + 1,
                            totalCount = approvals.size,
                            onPrev = { approvalPage = (safeApprovalIndex - 1 + approvals.size) % approvals.size },
                            onNext = { approvalPage = (safeApprovalIndex + 1) % approvals.size },
                            onApprove = { state.respondApproval(topApproval.id, approved = true) },
                            onReject = { state.respondApproval(topApproval.id, approved = false) },
                        )
                    }
                }

                // Pending Connect / User-Action Dock (moved out of chat list to composer top)
                val pendingConnects = state.visiblePendingConnectCards
                val safeConnectIndex = if (pendingConnects.isEmpty()) 0 else connectPage.coerceIn(0, pendingConnects.lastIndex)
                val topConnect = pendingConnects.getOrNull(safeConnectIndex)
                AnimatedVisibility(
                    visible = topConnect != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (topConnect != null) {
                        ConnectDockCard(
                            card = topConnect,
                            pendingCount = pendingConnects.size,
                            queueIndex = safeConnectIndex + 1,
                            onPrev = { connectPage = (safeConnectIndex - 1 + pendingConnects.size) % pendingConnects.size },
                            onNext = { connectPage = (safeConnectIndex + 1) % pendingConnects.size },
                            resolving = state.isResolvingConnect(topConnect.id),
                            onOpenUrl = { url, code ->
                                if (!code.isNullOrBlank()) {
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("code", code))
                                }
                                runCatching {
                                    val extras = android.os.Bundle().apply {
                                        putBinder("android.support.customtabs.extra.SESSION", null)
                                    }
                                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                        putExtras(extras)
                                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                }.onFailure {
                                    state.showToast(s.toastRetry)
                                }
                            },
                            onSkip = { state.respondConnect(topConnect.id, action = "skip") },
                        )
                    }
                }

                // Pending Decision Dock (A/B options + custom input + confirm above composer)
                // Hide the decision dock for tasks that already show a pending connect dock:
                // the connect card carries the action, and the user can reply in the main composer.
                val needsInputTasks = state.visibleNeedsInputTasks.filter { task ->
                    pendingConnects.none { card -> card.taskId == task.id }
                }
                AnimatedVisibility(
                    visible = needsInputTasks.isNotEmpty(),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (needsInputTasks.isNotEmpty()) {
                        TaskDecisionDockCard(
                            tasks = needsInputTasks,
                            onSubmit = { taskId, answer, onSuccess, onFailure ->
                                state.replyToTask(
                                    taskId = taskId,
                                    replyText = answer,
                                    onSuccess = onSuccess,
                                    onFailure = onFailure,
                                )
                            },
                            onOpenDetail = { task ->
                                dismissKeyboard()
                                state.selectHomeTab(HomeTab.Todo)
                                state.expandedTask = task
                            },
                        )
                    }
                }

                // Low-Balance Advisory Banner (never blocks sending)
                AnimatedVisibility(
                    visible = state.balanceState.showLowBanner,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    LowBalanceBanner(
                        balanceState = state.balanceState,
                        onTopUp = { openDeepSeekTopUp(context, state) },
                        onDismiss = { state.dismissLowBalanceBanner() },
                    )
                }

                // Reply / Summary Quote Banner
                val quote = state.quoteRef
                AnimatedVisibility(
                    visible = quote != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (quote != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(c.inputPill)
                                .clickable(enabled = quote.messageId != null) {
                                    quote.messageId?.let { state.jumpToMessage(it) }
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                Text("${quote.label} ", color = c.accent.light, fontSize = 12.sp)
                                Text(
                                    text = quote.snippet.take(28),
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .padding(start = 8.dp)
                                    .clickable { state.quoteRef = null },
                            ) {
                                PietoIcon(IconKind.Close, tint = c.textMuted, size = 14.dp)
                            }
                        }
                    }
                }

                // Ultra-Minimal Inline-Media / Doubao-style Hold-to-Talk Input Pill
                val voiceState = voiceInput.state
                val isVoiceProcessing = voiceState is ChatVoiceInputState.PreparingModel ||
                    voiceState is ChatVoiceInputState.Transcribing
                val sendingHere = state.isSendingInChannel(state.activeChannelId)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(c.inputPill)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = if (isVoiceInputMode) Alignment.CenterVertically else Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val plusRotation by animateFloatAsState(
                        targetValue = if (state.plusDrawerOpen) 45f else 0f,
                        animationSpec = tween(200),
                        label = "plus_rot",
                    )
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.surfaceElevated)
                            .clickable(enabled = !isVoiceHoldPressed && !isVoiceProcessing) {
                                val nextOpen = !state.plusDrawerOpen
                                if (nextOpen) {
                                    dismissKeyboard()
                                }
                                state.plusDrawerOpen = nextOpen
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(
                            kind = IconKind.Plus,
                            tint = c.textPrimary,
                            size = 16.dp,
                            strokeWidth = 2.dp,
                            modifier = Modifier.rotate(plusRotation),
                        )
                    }

                    if (isVoiceInputMode) {
                        val cancelThresholdPx = with(density) { 72.dp.toPx() }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 34.dp)
                                .onGloballyPositioned { voiceHoldBoxCoords = it }
                                .pointerInput(state.activeChannelId, composer) {
                                    android.util.Log.i("ChatVoiceGesture", "hold pointerInput scope STARTED channel=${state.activeChannelId} composer=${System.identityHashCode(composer)}")
                                    try {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        if (voiceInput.isBusy) return@awaitEachGesture
                                        if (!PietoAppLinkStore.hasAudioPermission(context)) {
                                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            return@awaitEachGesture
                                        }
                                        down.consume()
                                        android.util.Log.i("ChatVoiceGesture", "down consumed; starting voice capture")
                                        isVoiceHoldPressed = true
                                        isVoiceCancelZone = false
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        startVoiceCapture()

                                        var releasedNormally = false
                                        var cancelling = false
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                                ?: event.changes.firstOrNull()
                                            if (change == null) {
                                                android.util.Log.i("ChatVoiceGesture", "pointer change disappeared; breaking")
                                                break
                                            }
                                            if (!change.pressed) {
                                                android.util.Log.i("ChatVoiceGesture", "pointer released/cancelled: type=${event.type} consumed=${change.isConsumed} prevPressed=${change.previousPressed} downId=${down.id} ids=${event.changes.map { it.id }}")
                                                releasedNormally = true
                                                change.consume()
                                                break
                                            }
                                            val dragUpPx = down.position.y - change.position.y
                                            val rootPos = voiceHoldBoxCoords?.let { coords ->
                                                if (coords.isAttached) coords.localToRoot(change.position) else null
                                            }
                                            val overlayTop = voiceOverlayBounds?.top
                                            val nowCancelling = if (rootPos != null && overlayTop != null) {
                                                rootPos.y < overlayTop
                                            } else {
                                                dragUpPx > cancelThresholdPx
                                            }
                                            if (nowCancelling != cancelling) {
                                                cancelling = nowCancelling
                                                isVoiceCancelZone = cancelling
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                            change.consume()
                                        }

                                        isVoiceHoldPressed = false
                                        isVoiceCancelZone = false
                                        android.util.Log.i("ChatVoiceGesture", "gesture end: cancelling=$cancelling releasedNormally=$releasedNormally voiceBusy=${voiceInput.isBusy}")
                                        if (cancelling || !releasedNormally) {
                                            voiceInput.cancel()
                                        } else {
                                            voiceInput.stopAndTranscribe()
                                        }
                                    }
                                    } finally {
                                        android.util.Log.i("ChatVoiceGesture", "hold pointerInput scope ENDED channel=${state.activeChannelId} composer=${System.identityHashCode(composer)}")
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (voiceState is ChatVoiceInputState.Transcribing) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(15.dp),
                                        strokeWidth = 1.8.dp,
                                        color = c.accent.primary,
                                    )
                                    Text(
                                        text = s.chatVoiceTranscribing,
                                        color = c.textSecondary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                }
                            } else {
                                Text(
                                    text = s.chatVoiceHoldToTalk,
                                    color = c.textPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c.surfaceElevated)
                                .clickable(enabled = !isVoiceHoldPressed && !isVoiceProcessing) {
                                    isVoiceInputMode = false
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(
                                kind = IconKind.Keyboard,
                                tint = c.textPrimary,
                                size = 17.dp,
                                strokeWidth = 1.8.dp,
                            )
                        }
                    } else {
                        InlineMediaComposer(
                            controller = composer,
                            placeholder = if (state.isApiKeyMissing) s.chatInputPlaceholderMissingKey else LocalPietoStrings.current.chatInputPlaceholder,
                            onSend = { triggerSend() },
                            onFocused = { state.plusDrawerOpen = false },
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 3.dp),
                        )

                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c.surfaceElevated)
                                .clickable(enabled = !isVoiceProcessing) { onEnterVoiceMode() },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(
                                kind = IconKind.Mic,
                                tint = c.textPrimary,
                                size = 16.dp,
                                strokeWidth = 1.9.dp,
                            )
                        }
                    }

                    if (composer.canSend || sendingHere) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .alpha(if (sendingHere) 0.5f else 1f)
                                .background(c.accent.primary)
                                .clickable(enabled = !sendingHere) { triggerSend() },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(IconKind.SendUp, tint = Color.White, size = 16.dp, strokeWidth = 2.2.dp)
                        }
                    }
                }

                // Expandable Plus Drawer with real PickVisualMedia / Camera / OpenDocument pickers
                AnimatedVisibility(
                    visible = state.plusDrawerOpen,
                    enter = fadeIn(tween(160)) + expandVertically(tween(200)),
                    exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
                ) {
                    PlusDrawerGrid(
                        onPickCamera = {
                            state.plusDrawerOpen = false
                            var createdFile: File? = null
                            runCatching {
                                pendingCameraCapturePath?.let { stale ->
                                    runCatching { File(stale).delete() }
                                }
                                val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                                val captureFile = File(dir, "photo_${System.currentTimeMillis()}.jpg")
                                createdFile = captureFile
                                val captureUri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    captureFile,
                                )
                                pendingCameraCapturePath = captureFile.absolutePath
                                cameraLauncher.launch(captureUri)
                            }.onFailure {
                                pendingCameraCapturePath = null
                                createdFile?.let { file -> runCatching { file.delete() } }
                                state.showToast(s.toastOpenCameraFailed)
                            }
                        },
                        onPickPhoto = {
                            state.plusDrawerOpen = false
                            runCatching {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            }.onFailure { state.showToast(s.toastOpenGalleryFailed) }
                        },
                        onPickFile = {
                            state.plusDrawerOpen = false
                            runCatching { filePickerLauncher.launch(arrayOf("*/*")) }
                                .onFailure { state.showToast(s.toastOpenFilePickerFailed) }
                        },
                    )
                }
            }

            // Doubao-style Bottom Blue/Red Glowing Hold-to-Talk Recording Overlay
            val showVoiceOverlay = isVoiceHoldPressed ||
                voiceInput.state is ChatVoiceInputState.Recording ||
                voiceInput.state is ChatVoiceInputState.PreparingModel
            AnimatedVisibility(
                visible = showVoiceOverlay,
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(160)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .zIndex(12f),
            ) {
                VoiceRecordingGlowOverlay(
                    voiceState = voiceInput.state,
                    isCancelling = isVoiceCancelZone,
                    modifier = Modifier.onGloballyPositioned { voiceOverlayBounds = it.boundsInRoot() },
                )
            }
        }

        // Full-Screen Pure-Compose Markdown Block Editor for Living Summary
        val detail = state.expandedSummary
        if (detail != null) {
            SummaryEditorOverlay(
                item = detail,
                channelName = state.channelNameOf(detail.channelId),
                saveState = state.summarySaveState,
                rollbackSeq = state.summaryRollbackSeq,
                skipDeleteConfirm = state.skipSummaryDeleteConfirm,
                onSkipDeleteConfirm = { state.updateSkipSummaryDeleteConfirm(context, true) },
                onSave = { title, markdown -> state.updateSummary(detail.id, title, markdown) },
                onPinToggle = { state.toggleSummaryPin(detail.id) },
                onQuote = { state.quoteSummaryToChat(detail) },
                onDelete = { state.deleteSummary(detail.id) },
                onDismiss = { state.expandedSummary = null },
            )
        }

        // Scheduled Reminder / Routine Detail & Control Sheet
        val scheduleDetail = state.expandedSchedule
        if (scheduleDetail != null) {
            ScheduleDetailOverlay(
                schedule = scheduleDetail,
                channelName = scheduleDetail.channelName.ifBlank { state.channelNameOf(scheduleDetail.channelId) },
                onTogglePause = { onDone ->
                    if (scheduleDetail.status == "active") {
                        state.pauseSchedule(scheduleDetail.id, onSuccess = onDone, onFailure = onDone)
                    } else {
                        state.resumeSchedule(scheduleDetail.id, onSuccess = onDone, onFailure = onDone)
                    }
                },
                onRunNow = { onDone ->
                    state.runScheduleNow(scheduleDetail.id, onSuccess = onDone, onFailure = onDone)
                },
                onDelete = { onDone ->
                    state.deleteSchedule(
                        scheduleId = scheduleDetail.id,
                        onSuccess = {
                            onDone()
                            state.expandedSchedule = null
                        },
                        onFailure = onDone,
                    )
                },
                onDismiss = { state.expandedSchedule = null },
            )
        }

        // 全屏手机实时画面：从待办任务的「实时画面」打开，返回时回到待办列表
        val liveTaskId = state.livePhoneTaskId
        if (liveTaskId != null) {
            PhoneLiveScreen(
                taskId = liveTaskId,
                liveState = state.phoneLiveStates[liveTaskId],
                api = state.api,
                onBack = { state.livePhoneTaskId = null },
                modifier = Modifier.zIndex(20f),
            )
        }
    }
}

@Composable
private fun EngineStartupLoading(
    bottomPadding: androidx.compose.ui.unit.Dp,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val transition = rememberInfiniteTransition(label = "engine_startup")
    val pulse by transition.animateFloat(
        initialValue = 0.82f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "engine_logo_pulse",
    )
    val dotAlpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "engine_dot_alpha",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 120.dp, bottom = bottomPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 320.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                modifier = Modifier.graphicsLayer {
                    scaleX = pulse
                    scaleY = pulse
                    alpha = 0.7f + (pulse - 0.82f) / 0.24f * 0.3f
                },
            ) {
                PietoLogoIcon(size = 56.dp, cornerRadius = 16.dp)
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(3) { index ->
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(c.accent.primary.copy(alpha = if (index == 1) dotAlpha else 1f - dotAlpha * 0.5f)),
                    )
                }
            }
            Text(
                text = s.engineBootingMessage,
                color = c.textSecondary,
                fontSize = 13.5.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatEmptyState(
    isRoot: Boolean,
    channelName: String,
    engineState: EngineState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onConfigureKey: () -> Unit,
    onRetryEngine: () -> Unit,
    onSelectPrompt: (String) -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val subtitleText = when (engineState) {
        EngineState.Starting -> s.engineBootingMessage
        EngineState.Offline -> s.engineOfflineMessage
        EngineState.NeedsApiKey, EngineState.Ready ->
            if (isRoot) s.chatEmptyRootSubtitle else s.chatEmptySubChannelSubtitle(channelName)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 132.dp, bottom = bottomPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PietoLogoIcon(size = 48.dp, cornerRadius = 14.dp)
            Text(
                text = if (isRoot) s.chatEmptyRootTitle else channelName,
                color = c.textPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitleText,
                color = c.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            when (engineState) {
                EngineState.NeedsApiKey -> {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.accent.primary)
                            .clickable { onConfigureKey() }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PietoIcon(IconKind.Settings, tint = Color.White, size = 15.dp)
                        Text(
                            text = s.chatEmptyConfigureKeyBtn,
                            color = Color.White,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                EngineState.Offline -> {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.surfaceElevated)
                            .border(1.dp, c.amber.copy(alpha = 0.55f), CircleShape)
                            .clickable { onRetryEngine() }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PietoIcon(IconKind.Refresh, tint = c.amber, size = 15.dp)
                        Text(
                            text = s.engineRetryConnect,
                            color = c.amber,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                EngineState.Ready, EngineState.Starting -> Unit
            }
            if (isRoot && s.chatEmptyPrompts.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (prompt in s.chatEmptyPrompts) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(c.surfaceCard)
                                .border(1.dp, c.hairlineStrong, CircleShape)
                                .clickable { onSelectPrompt(prompt) }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = prompt,
                                color = c.textSecondary,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun shouldShowTimeDivider(prev: ChatMessage?, current: ChatMessage): Boolean {
    if (current is ChatMessage.AiPlain && current.isPending) return false
    if (current.timestampMs <= 0L) return false
    if (prev == null) return true
    if (prev.timestampMs <= 0L) return false
    if (current.timestampMs - prev.timestampMs >= TIME_DIVIDER_GAP_MS) return true
    return PietoApiClient.isDifferentDay(prev.timestampMs, current.timestampMs)
}

@Composable
private fun TimeDividerPill(label: String) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = c.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Normal,
        )
    }
}

@Composable
private fun TopRightModePill(
    activeTab: HomeTab,
    todoBadge: Int,
    todoRunning: Boolean = false,
    onSelect: (HomeTab) -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(CircleShape)
            .background(c.surfaceCard)
            .border(1.dp, c.hairlineStrong, CircleShape)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ModePillIcon(
            kind = IconKind.ChatBubble,
            selected = activeTab == HomeTab.Chat,
            badgeCount = 0,
            onClick = { onSelect(HomeTab.Chat) },
        )
        ModePillIcon(
            kind = IconKind.Checklist,
            selected = activeTab == HomeTab.Todo,
            badgeCount = todoBadge,
            showActiveDot = todoRunning,
            onClick = { onSelect(HomeTab.Todo) },
        )
        ModePillIcon(
            kind = IconKind.SummaryNote,
            selected = activeTab == HomeTab.Summary,
            badgeCount = 0,
            onClick = { onSelect(HomeTab.Summary) },
        )
    }
}

@Composable
private fun ModePillIcon(
    kind: IconKind,
    selected: Boolean,
    badgeCount: Int,
    showActiveDot: Boolean = false,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val bg by animateColorAsState(
        targetValue = if (selected) c.surfaceElevated else Color.Transparent,
        animationSpec = tween(170),
        label = "pill_bg",
    )
    Box(
        modifier = Modifier
            .width(36.dp)
            .height(32.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        PietoIcon(
            kind = kind,
            tint = if (selected) c.textPrimary else c.textMuted,
            size = 16.dp,
            strokeWidth = 1.8.dp,
        )
        if (badgeCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-1).dp, y = 1.dp)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD96D45)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (badgeCount > 9) "9+" else badgeCount.toString(),
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 9.sp,
                        lineHeight = 9.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                )
            }
        } else if (showActiveDot) {
            val pulseTransition = rememberInfiniteTransition(label = "todo_running_dot")
            val pulseAlpha by pulseTransition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "todo_running_dot_alpha",
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-3).dp, y = 3.dp)
                    .size(7.dp)
                    .alpha(pulseAlpha)
                    .clip(CircleShape)
                    .background(c.accent.light),
            )
        }
    }
}

@Composable
private fun TodoBoardView(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val attention = state.visibleTasks.filter {
        it.rawStatus == "needs_input" || it.rawStatus == "ready" || it.rawStatus == "failed"
    }
    val running = state.visibleTasks.filter {
        it.rawStatus == "working" || it.rawStatus == "queued"
    }
    val scheduled = state.visibleSchedules
    val stopped = state.visibleTasks.filter { it.rawStatus == "stopped" }
    var todoMenu by remember { mutableStateOf<TodoMenuState?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 110.dp, bottom = 98.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!state.currentChannel.isRoot) {
                item(key = "todo_scope") {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (c.isDark) Color(0xFF16181D) else c.surfaceCard)
                            .border(1.dp, if (c.isDark) Color(0xFF252830) else c.hairlineStrong, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(state.currentChannel.iconTint),
                        )
                        Text(
                            s.todoChannelFilterHint(state.currentChannel.name),
                            color = if (c.isDark) Color(0xFFB5BDCB) else c.textSecondary,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }

            if (attention.isNotEmpty()) {
                item(key = "todo_hdr_attn") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(s.todoNeedsYou, color = c.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Text("${attention.size}", color = c.textMuted, fontSize = 13.sp)
                    }
                }
                items(attention, key = { it.id }) { task ->
                    TodoTaskCard(
                        state = state,
                        task = task,
                        expanded = state.expandedTask?.id == task.id,
                        onToggleExpand = {
                            state.expandedTask = if (state.expandedTask?.id == task.id) null else task
                        },
                        onLongPress = { offset ->
                            todoMenu = TodoMenuState(task = task, touchOffset = offset)
                        },
                    )
                }
            }

            if (running.isNotEmpty()) {
                item(key = "todo_hdr_run") {
                    if (attention.isNotEmpty()) Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(s.todoRunningInBg, color = c.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${running.size}", color = c.textMuted, fontSize = 13.sp)
                    }
                }
                items(running, key = { it.id }) { task ->
                    TodoTaskCard(
                        state = state,
                        task = task,
                        expanded = state.expandedTask?.id == task.id,
                        onToggleExpand = {
                            state.expandedTask = if (state.expandedTask?.id == task.id) null else task
                        },
                        onLongPress = { offset ->
                            todoMenu = TodoMenuState(task = task, touchOffset = offset)
                        },
                    )
                }
            }

            if (scheduled.isNotEmpty()) {
                item(key = "todo_hdr_sched") {
                    if (attention.isNotEmpty() || running.isNotEmpty()) Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(s.todoScheduled, color = c.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${scheduled.size}", color = c.textMuted, fontSize = 13.sp)
                    }
                }
                items(scheduled, key = { "sched_${it.id}" }) { sched ->
                    ScheduleTaskCard(
                        schedule = sched,
                        channelName = sched.channelName.ifBlank { state.channelNameOf(sched.channelId) },
                        onLongPress = { offset ->
                            todoMenu = TodoMenuState(schedule = sched, touchOffset = offset)
                        },
                        onTogglePause = {
                            if (sched.status == "active") {
                                state.pauseSchedule(sched.id)
                            } else {
                                state.resumeSchedule(sched.id)
                            }
                        },
                        onClick = { state.expandedSchedule = sched },
                    )
                }
            }

            if (attention.isEmpty() && running.isEmpty() && scheduled.isEmpty()) {
                item(key = "todo_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (c.isDark) Color(0xFF14161A) else c.surfaceCard)
                            .border(1.dp, if (c.isDark) Color(0xFF23262F) else c.hairlineStrong, RoundedCornerShape(20.dp))
                            .padding(horizontal = 16.dp, vertical = 38.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(s.todoEmptyDesc, color = c.textMuted, fontSize = 12.5.sp)
                    }
                }
            }

            if (stopped.isNotEmpty()) {
                item(key = "todo_hdr_done") {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(s.todoStopped, color = c.textMuted, fontSize = 13.5.sp)
                        Text("${stopped.size}", color = c.textMuted, fontSize = 12.sp)
                    }
                }
                items(stopped, key = { it.id }) { task ->
                    TodoTaskCard(
                        state = state,
                        task = task,
                        expanded = state.expandedTask?.id == task.id,
                        onToggleExpand = {
                            state.expandedTask = if (state.expandedTask?.id == task.id) null else task
                        },
                        onLongPress = { offset ->
                            todoMenu = TodoMenuState(task = task, touchOffset = offset)
                        },
                    )
                }
            }
        }

        // Bottom "添加任务…" pill (dispatches directly to a background Worker)
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.35f to c.background.copy(alpha = 0.92f),
                        1f to c.background,
                    ),
                )
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(c.inputPill)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PietoTextField(
                    value = state.newTaskText,
                    onValueChange = { state.newTaskText = it },
                    placeholder = s.todoAddPlaceholder,
                    fontSize = 14.5.sp,
                    lineHeight = 20.sp,
                    placeholderColor = c.textPlaceholder,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { state.dispatchNewTodoTask() }),
                    modifier = Modifier.weight(1f),
                )
                if (state.newTaskText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.accent.primary)
                            .clickable { state.dispatchNewTodoTask() },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(IconKind.SendUp, tint = Color.White, size = 15.dp, strokeWidth = 2.2.dp)
                    }
                }
            }
        }

        val activeMenu = todoMenu
        if (activeMenu != null) {
            val c = LocalPietoColors.current
            val s = LocalPietoStrings.current
            val dismiss = { todoMenu = null }
            val actions = buildList {
                val task = activeMenu.task
                val schedule = activeMenu.schedule
                if (task != null) {
                    when (task.rawStatus) {
                        "needs_input" -> add(
                            BubbleContextAction(IconKind.Reply, s.todoMenuReply) {
                                dismiss()
                                state.expandedTask = task
                            },
                        )
                        "failed" -> add(
                            BubbleContextAction(IconKind.Refresh, s.todoRetryTask) {
                                dismiss()
                                state.retryFailedTask(task.id)
                            },
                        )
                        "stopped" -> add(
                            BubbleContextAction(IconKind.Refresh, s.todoResumeTask) {
                                dismiss()
                                state.resumeTask(task.id)
                            },
                        )
                    }
                    if (task.rawStatus != "stopped") {
                        add(
                            BubbleContextAction(IconKind.Close, s.todoStopTask) {
                                dismiss()
                                state.stopTask(task.id)
                            },
                        )
                    }
                    add(
                        BubbleContextAction(
                            icon = IconKind.Trash,
                            label = s.todoDeleteTask,
                            tint = c.danger,
                            dividerBefore = true,
                        ) {
                            dismiss()
                            state.deleteTask(task.id)
                        },
                    )
                } else if (schedule != null) {
                    if (schedule.status != "ended") {
                        add(
                            BubbleContextAction(IconKind.SendUp, s.scheduleRunNow) {
                                dismiss()
                                state.runScheduleNow(schedule.id)
                            },
                        )
                        add(
                            BubbleContextAction(
                                icon = if (schedule.status == "active") IconKind.Close else IconKind.Refresh,
                                label = if (schedule.status == "active") s.schedulePause else s.scheduleResume,
                            ) {
                                dismiss()
                                if (schedule.status == "active") {
                                    state.pauseSchedule(schedule.id)
                                } else {
                                    state.resumeSchedule(schedule.id)
                                }
                            },
                        )
                    }
                    add(
                        BubbleContextAction(
                            icon = IconKind.Trash,
                            label = s.scheduleDelete,
                            tint = c.danger,
                            dividerBefore = schedule.status != "ended",
                        ) {
                            dismiss()
                            state.deleteSchedule(schedule.id)
                        },
                    )
                }
            }
            BubbleContextMenuOverlay(
                anchorBounds = null,
                touchOffset = activeMenu.touchOffset,
                alignEnd = false,
                actions = actions,
                onDismiss = dismiss,
                topInset = 78.dp,
                bottomInset = 76.dp,
            )
        }
    }
}

private data class TodoMenuState(
    val task: ActiveTaskItem? = null,
    val schedule: ScheduledTaskItem? = null,
    val touchOffset: Offset? = null,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.todoLongPressAnchor(
    key: Any,
    onClick: () -> Unit,
    onLongPress: (Offset?) -> Unit,
): Modifier {
    val haptic = LocalHapticFeedback.current
    var bounds by remember(key) { mutableStateOf<Rect?>(null) }
    var lastTouchInRoot by remember(key) { mutableStateOf<Offset?>(null) }
    return this
        .onGloballyPositioned { bounds = it.boundsInRoot() }
        .pointerInput(key) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                bounds?.topLeft?.let { lastTouchInRoot = it + down.position }
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    bounds?.topLeft?.let { lastTouchInRoot = it + change.position }
                }
            }
        }
        .combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongPress(lastTouchInRoot)
            },
        )
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun TodoTaskCard(
    state: PietoUiState,
    task: ActiveTaskItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onLongPress: (Offset?) -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val phoneState = state.phoneLiveStates[task.id]
    val isPhoneTask = task.cardType == "phone_live" ||
        (phoneState != null && phoneState.status != "idle")
    val toneColor = when (task.tone) {
        TaskTone.Amber -> c.amber
        TaskTone.Emerald -> c.emerald
        TaskTone.Blue -> c.accent.light
        TaskTone.Rose -> c.redDot
    }

    LaunchedEffect(task.id, expanded, isPhoneTask) {
        if (expanded && isPhoneTask) state.refreshPhoneState(task.id)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (task.done) 0.55f else 1f)
            .clip(RoundedCornerShape(18.dp))
            .background(if (c.isDark) Color(0xFF14161A) else c.surfaceCard)
            .border(1.dp, if (c.isDark) Color(0xFF23262F) else c.hairlineStrong, RoundedCornerShape(18.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .todoLongPressAnchor(
                    key = task.id,
                    onClick = onToggleExpand,
                    onLongPress = onLongPress,
                )
                .padding(horizontal = 15.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .border(2.dp, toneColor, CircleShape),
            )

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = task.title,
                        color = c.textPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium,
                        textDecoration = if (task.done) TextDecoration.LineThrough else TextDecoration.None,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(task.updatedLabel, color = c.textMuted, fontSize = 11.sp)
                }

                val checklistSummary = remember(task.checklist, task.latestReport) {
                    if (task.checklist.isEmpty()) {
                        null
                    } else {
                        val doneCount = task.checklist.count { it.isDone }
                        val total = task.checklist.size
                        val activeStep = task.checklist.firstOrNull { it.isInProgress }
                            ?: task.checklist.firstOrNull { !it.isDone }
                        when {
                            activeStep != null -> "$doneCount/$total · ${activeStep.content}"
                            task.latestReport.isNotBlank() -> "$doneCount/$total · ${task.latestReport}"
                            else -> "$doneCount/$total"
                        }
                    }
                }
                val detailLine = task.questionText
                    ?: checklistSummary
                    ?: task.latestReport.ifBlank { s.todoFromChannelHint(state.channelNameOf(task.channelId)) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = s.taskStatusLabel(task.rawStatus),
                        color = toneColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text("·", color = c.textMuted, fontSize = 12.sp)
                    Text(
                        text = detailLine,
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        maxLines = if (expanded) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(220)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(200)) + fadeOut(tween(140)),
        ) {
            TodoTaskExpandedContent(
                state = state,
                task = task,
                toneColor = toneColor,
                isPhoneTask = isPhoneTask,
                phoneState = phoneState,
                onCollapse = { state.expandedTask = null },
                onOpenLive = {
                    state.refreshPhoneState(task.id)
                    state.livePhoneTaskId = task.id
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodoTaskExpandedContent(
    state: PietoUiState,
    task: ActiveTaskItem,
    toneColor: Color,
    isPhoneTask: Boolean,
    phoneState: PhoneLiveCardState?,
    onCollapse: () -> Unit,
    onOpenLive: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    var replyText by remember(task.id) { mutableStateOf("") }
    var submitting by remember(task.id) { mutableStateOf(false) }

    fun submitReply(text: String) {
        if (submitting || text.isBlank()) return
        submitting = true
        state.replyToTask(
            taskId = task.id,
            replyText = text,
            onSuccess = {
                submitting = false
                replyText = ""
            },
            onFailure = { submitting = false },
        )
    }

    fun submitStop() {
        if (submitting) return
        submitting = true
        state.stopTask(
            taskId = task.id,
            onSuccess = { submitting = false },
            onFailure = { submitting = false },
        )
    }

    val innerBg = if (c.isDark) Color(0xFF101216) else c.surfaceInner
    val inputBorder = if (c.isDark) Color(0xFF2A2E38) else c.hairlineStrong

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 15.dp, end = 15.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(if (c.isDark) Color(0xFF23262F) else c.hairlineStrong),
        )

        if (task.checklist.isNotEmpty()) {
            val doneCount = task.checklist.count { it.isDone }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(innerBg)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "$doneCount / ${task.checklist.size}",
                    color = c.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                task.checklist.forEach { step ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when {
                            step.isDone -> {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(c.emerald.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    PietoIcon(IconKind.Check, tint = c.emerald, size = 9.dp, strokeWidth = 2.dp)
                                }
                            }
                            step.isInProgress -> {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 4.dp, start = 2.dp, end = 2.dp)
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(c.accent.light),
                                )
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 4.dp, start = 2.dp, end = 2.dp)
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .border(1.5.dp, c.textMuted.copy(alpha = 0.55f), CircleShape),
                                )
                            }
                        }
                        Text(
                            text = step.content,
                            color = when {
                                step.isDone -> c.textMuted
                                step.isInProgress -> c.textPrimary
                                else -> c.textSecondary
                            },
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = if (step.isInProgress) FontWeight.Medium else FontWeight.Normal,
                            textDecoration = if (step.isDone) TextDecoration.LineThrough else TextDecoration.None,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        if (task.latestReport.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(innerBg)
                    .padding(12.dp),
            ) {
                MarkdownBubbleText(
                    markdown = task.latestReport,
                    textColor = c.textBubble,
                )
            }
        }

        if (!task.questionText.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (c.isDark) Color(0xFF221C14) else c.amberTint)
                    .border(1.dp, c.amber.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(s.todoWorkerWaiting, color = c.amber, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                Text(task.questionText, color = c.textPrimary, fontSize = 13.5.sp, lineHeight = 19.sp)
                if (task.questionOptions.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        task.questionOptions.forEach { opt ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .alpha(if (submitting) 0.5f else 1f)
                                    .background(c.accent.primary)
                                    .clickable(enabled = !submitting) { submitReply(opt) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = opt,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }

        val pendingPrompt = phoneState?.pendingPrompt
        val handoffReason = phoneState?.handoffReason
        if (pendingPrompt != null) {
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
                    if (pendingPrompt.appName.isNotBlank()) append("[${pendingPrompt.appName}] ")
                    append(pendingPrompt.reason.ifBlank { s.phoneSensitiveConfirmTitle })
                    if (pendingPrompt.target.isNotBlank() && !pendingPrompt.reason.contains(pendingPrompt.target)) {
                        append(": ${pendingPrompt.target}")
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
                            .clickable { state.confirmPhonePrompt(task.id, pendingPrompt.promptId, true) }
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
                            .clickable { state.confirmPhonePrompt(task.id, pendingPrompt.promptId, false) }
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
        } else if (!handoffReason.isNullOrBlank()) {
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
                    text = s.phoneHandoffNeeded(handoffReason),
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
                                val pkg = phoneState.packageName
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
                            .clickable { state.resumePhoneHandoff(task.id) }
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

        if (task.rawStatus != "stopped") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(innerBg)
                    .border(1.dp, inputBorder, RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PietoTextField(
                    value = replyText,
                    onValueChange = { replyText = it },
                    placeholder = s.todoReplyWorkerPlaceholder,
                    fontSize = 13.5.sp,
                    lineHeight = 18.sp,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitReply(replyText) }),
                    modifier = Modifier.weight(1f),
                )
                if (replyText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .alpha(if (submitting) 0.5f else 1f)
                            .background(c.accent.primary)
                            .clickable(enabled = !submitting) { submitReply(replyText) },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(IconKind.SendUp, tint = Color.White, size = 13.dp, strokeWidth = 2.2.dp)
                    }
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (isPhoneTask) {
                TodoMenuAction(
                    label = s.todoLiveScreen,
                    color = c.accent.light,
                    onClick = onOpenLive,
                )
            }
            if (task.rawStatus == "failed") {
                TodoMenuAction(
                    label = "重新执行",
                    color = c.accent.primary,
                    enabled = !submitting,
                    onClick = { submitReply("请重新尝试执行该任务。") },
                )
            }
            if (task.rawStatus != "stopped") {
                TodoMenuAction(
                    label = s.todoStopTask,
                    color = c.danger,
                    enabled = !submitting,
                    onClick = { submitStop() },
                )
            }
            TodoMenuAction(
                label = s.todoCollapse,
                color = c.textSecondary,
                onClick = onCollapse,
            )
        }
    }
}

@Composable
private fun TodoMenuAction(
    label: String,
    color: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = color,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScheduleTaskCard(
    schedule: ScheduledTaskItem,
    channelName: String,
    onLongPress: (Offset?) -> Unit,
    onTogglePause: () -> Unit,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val dotColor = when (schedule.status) {
        "active" -> c.emerald
        "paused" -> c.amber
        else -> c.textMuted
    }
    val statusText = when (schedule.status) {
        "active" -> s.scheduleStatusActive
        "paused" -> s.scheduleStatusPaused
        else -> s.scheduleStatusEnded
    }
    val cardBg = if (c.isDark) Color(0xFF15171C) else c.surfaceCard
    val cardBorder = if (c.isDark) Color(0xFF23262F) else c.hairlineStrong
    val toggleBg = if (c.isDark) Color(0xFF20232B) else c.surfaceElevated

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(cardBg)
            .border(1.dp, cardBorder, RoundedCornerShape(18.dp))
            .todoLongPressAnchor(
                key = schedule.id,
                onClick = onClick,
                onLongPress = onLongPress,
            )
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = schedule.title,
                    color = c.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = statusText,
                    color = dotColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            val metaLine = buildString {
                append(schedule.ruleLabel)
                if (schedule.status == "active" && schedule.nextRunLabel.isNotBlank()) {
                    append(" · ")
                    append(s.scheduleNextRun)
                    append(" ")
                    append(schedule.nextRunLabel)
                } else if (channelName.isNotBlank()) {
                    append(" · ")
                    append(channelName)
                }
            }
            Text(
                text = metaLine,
                color = c.textMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (schedule.status != "ended") {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(toggleBg)
                    .clickable { onTogglePause() }
                    .padding(horizontal = 11.dp, vertical = 6.dp),
            ) {
                Text(
                    text = if (schedule.status == "active") s.schedulePause else s.scheduleResume,
                    color = if (schedule.status == "active") c.textSecondary else c.accent.primary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ScheduleDetailOverlay(
    schedule: ScheduledTaskItem,
    channelName: String,
    onTogglePause: (onDone: () -> Unit) -> Unit,
    onRunNow: (onDone: () -> Unit) -> Unit,
    onDelete: (onDone: () -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    var busy by remember(schedule.id) { mutableStateOf(false) }

    val statusColor = when (schedule.status) {
        "active" -> c.emerald
        "paused" -> c.amber
        else -> c.textMuted
    }
    val statusText = when (schedule.status) {
        "active" -> s.scheduleStatusActive
        "paused" -> s.scheduleStatusPaused
        else -> s.scheduleStatusEnded
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .padding(16.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val sheetBg = if (c.isDark) Color(0xFF15171C) else c.surfaceCard
        val sheetBorder = if (c.isDark) Color(0xFF262A34) else c.hairlineStrong
        val innerBg = if (c.isDark) Color(0xFF101216) else c.surfaceInner
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .clip(RoundedCornerShape(24.dp))
                .background(sheetBg)
                .border(1.dp, sheetBorder, RoundedCornerShape(24.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(schedule.title, color = c.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(statusText, color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("· ${schedule.ruleLabel}", color = c.textMuted, fontSize = 12.sp)
                        if (channelName.isNotBlank()) {
                            Text("· $channelName", color = c.textMuted, fontSize = 12.sp)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(if (c.isDark) Color(0xFF20232B) else c.surfaceElevated)
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Close, tint = c.textSecondary, size = 12.dp)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(innerBg)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(s.schedulePromptLabel, color = c.textMuted, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                Text(schedule.prompt, color = c.textPrimary, fontSize = 13.5.sp, lineHeight = 19.sp)
                if (schedule.status == "active" && schedule.nextRunLabel.isNotBlank()) {
                    Text("${s.scheduleNextRun}: ${schedule.nextRunLabel}", color = c.textMuted, fontSize = 11.5.sp)
                }
                if (!schedule.lastRunLabel.isNullOrBlank()) {
                    Text("${s.scheduleLastRun}: ${schedule.lastRunLabel}", color = c.textMuted, fontSize = 11.5.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = s.scheduleDelete,
                    color = c.danger,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(CircleShape)
                        .alpha(if (busy) 0.5f else 1f)
                        .clickable(enabled = !busy) {
                            busy = true
                            onDelete { busy = false }
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
                if (schedule.status != "ended") {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .alpha(if (busy) 0.5f else 1f)
                            .background(if (c.isDark) Color(0xFF20232B) else c.surfaceElevated)
                            .clickable(enabled = !busy) {
                                busy = true
                                onTogglePause { busy = false }
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = if (schedule.status == "active") s.schedulePause else s.scheduleResume,
                            color = c.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .alpha(if (busy) 0.5f else 1f)
                            .background(c.accent.primary)
                            .clickable(enabled = !busy) {
                                busy = true
                                onRunNow { busy = false }
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = s.scheduleRunNow,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlusDrawerGrid(
    onPickCamera: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
) {
    val s = LocalPietoStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PlusTile(
            label = s.chatCamera,
            icon = IconKind.Camera,
            modifier = Modifier.weight(1f),
            onClick = onPickCamera,
        )
        PlusTile(
            label = s.chatGallery,
            icon = IconKind.Album,
            modifier = Modifier.weight(1f),
            onClick = onPickPhoto,
        )
        PlusTile(
            label = s.chatFile,
            icon = IconKind.FileClip,
            modifier = Modifier.weight(1f),
            onClick = onPickFile,
        )
    }
}

@Composable
private fun PlusTile(
    label: String,
    icon: IconKind,
    active: Boolean = false,
    disabled: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val bg = if (active) c.emeraldTint else c.surfaceCard
    val tint = when {
        disabled -> c.textMuted
        active -> c.emerald
        else -> c.textPrimary
    }
    val labelColor = when {
        disabled -> c.textMuted
        active -> c.emerald
        else -> c.textPrimary
    }
    Column(
        modifier = modifier
            .alpha(if (disabled) 0.45f else 1f)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(vertical = 15.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PietoIcon(kind = icon, tint = tint, size = 22.dp)
        Text(text = label, color = labelColor, fontSize = 11.5.sp, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.bubbleLongPressAnchor(
    key: Any,
    onLongPress: (Rect?, Offset?) -> Unit,
): Modifier {
    val haptic = LocalHapticFeedback.current
    var bubbleBounds by remember(key) { mutableStateOf<Rect?>(null) }
    var lastTouchInRoot by remember(key) { mutableStateOf<Offset?>(null) }
    return this
        .onGloballyPositioned { bubbleBounds = it.boundsInRoot() }
        .pointerInput(key) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                bubbleBounds?.topLeft?.let { lastTouchInRoot = it + down.position }
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    bubbleBounds?.topLeft?.let { lastTouchInRoot = it + change.position }
                }
            }
        }
        .combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {},
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongPress(bubbleBounds, lastTouchInRoot)
            },
        )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(
    msg: ChatMessage,
    state: PietoUiState,
    onLongPress: (Rect?, Offset?) -> Unit,
    selectionActive: Boolean = false,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val replyTarget = msg.replyToMessageId?.let { state.findMessageById(it) }

    when (msg) {
        is ChatMessage.User -> {
            val quoteText = replyTarget?.previewText()?.take(48) ?: msg.quote
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 304.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Brush.verticalGradient(listOf(c.accent.userTop, c.accent.userBottom)))
                        .then(if (selectionActive) Modifier else Modifier.bubbleLongPressAnchor(msg.id, onLongPress))
                        .padding(horizontal = 15.dp, vertical = 11.dp),
                ) {
                    if (!quoteText.isNullOrBlank()) {
                        ClickableQuoteStrip(
                            text = quoteText,
                            isUserBubble = true,
                            clickable = msg.replyToMessageId != null,
                            onClick = { msg.replyToMessageId?.let { state.jumpToMessage(it) } },
                        )
                    }
                    if (selectionActive) {
                        val selectableText = remember(msg) {
                            if (msg.segments.isEmpty()) {
                                msg.text
                            } else {
                                buildString {
                                    msg.segments.forEach { seg ->
                                        when (seg) {
                                            is MessageSegment.Text -> append(seg.text)
                                            is MessageSegment.Image -> append("[图片]")
                                            is MessageSegment.File -> append("[文件]")
                                        }
                                    }
                                }
                            }
                        }
                        NativeSelectableText(
                            text = selectableText,
                            textColor = Color.White,
                            fontSizeSp = 15f,
                            extraLineSpacingSp = 8f,
                            onTapDismiss = { state.selectTextMsg = null },
                        )
                    } else if (msg.segments.isNotEmpty()) {
                        InlineSegmentsBubbleContent(
                            segments = msg.segments,
                            textColor = Color.White,
                            api = state.api,
                        )
                    } else {
                        Text(
                            text = msg.text,
                            color = Color.White,
                            fontSize = 15.sp,
                            lineHeight = 23.sp,
                        )
                    }
                }
            }
        }

        is ChatMessage.AiPlain -> {
            if (msg.isPending) {
                PendingBreathingBubble(
                    stopping = state.isStoppingChannel(msg.channelId),
                    onStop = { state.stopChannelReply(msg.channelId) },
                )
                return
            }

            if (msg.isError) {
                ErrorAssistantBubble(
                    msg = msg,
                    state = state,
                    onLongPress = onLongPress,
                    selectionActive = selectionActive,
                )
                return
            }

            val quoteText = replyTarget?.previewText()?.take(48) ?: msg.quote
            val hasRichBlock = msg.text.contains("```") ||
                msg.text.contains("|---") ||
                msg.text.contains("| ---") ||
                msg.artifacts.isNotEmpty()

            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Column(
                    horizontalAlignment = Alignment.Start,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = if (hasRichBlock) 336.dp else 312.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(c.aiBubble)
                            .then(if (selectionActive) Modifier else Modifier.bubbleLongPressAnchor(msg.id, onLongPress))
                            .padding(horizontal = 15.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        if (!quoteText.isNullOrBlank()) {
                            ClickableQuoteStrip(
                                text = quoteText,
                                isUserBubble = false,
                                clickable = msg.replyToMessageId != null,
                                onClick = { msg.replyToMessageId?.let { state.jumpToMessage(it) } },
                            )
                        }

                        if (msg.text.isNotBlank()) {
                            if (selectionActive) {
                                MarkdownSelectableTextView(
                                    markdown = msg.text,
                                    textColor = c.textBubble,
                                    onTapDismiss = { state.selectTextMsg = null },
                                )
                            } else {
                                MarkdownBubbleText(
                                    markdown = msg.text,
                                    textColor = c.textBubble,
                                    selectable = false,
                                )
                            }
                        }

                        if (msg.actionHint == "open_phone_control") {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFFBBF24).copy(alpha = 0.16f))
                                    .border(1.dp, Color(0xFFFBBF24).copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                    .clickable {
                                        state.openSubpage(ai.pieto.app.ui.model.Subpage.CrossApp)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = "去开启手机操控 →",
                                    color = Color(0xFFFBBF24),
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        // Delivered file artifacts
                        if (msg.artifacts.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                msg.artifacts.forEach { artifactPath ->
                                    val fileName = if (artifactPath.startsWith("content://", ignoreCase = true)) {
                                        ""
                                    } else {
                                        artifactPath.substringAfterLast('/').ifBlank { artifactPath }
                                    }
                                    FileCardView(
                                        name = fileName,
                                        uri = artifactPath,
                                        api = state.api,
                                    )
                                }
                            }
                        }

                        val linkedTask = when {
                            !msg.dispatchedTaskId.isNullOrBlank() -> state.activeTasks.firstOrNull { it.id == msg.dispatchedTaskId }
                            !msg.fromTaskId.isNullOrBlank() -> state.activeTasks.firstOrNull { it.id == msg.fromTaskId }
                            else -> null
                        }
                        val statusKind: TaskStatusKind? = when {
                            linkedTask != null -> when (linkedTask.rawStatus) {
                                "working", "queued" -> TaskStatusKind.Running
                                "needs_input", "waiting_approval" -> TaskStatusKind.Waiting
                                "failed" -> TaskStatusKind.Failed
                                "stopped" -> TaskStatusKind.Stopped
                                else -> TaskStatusKind.Done
                            }
                            !msg.fromTaskId.isNullOrBlank() -> when (msg.taskState?.lowercase()) {
                                "failed" -> TaskStatusKind.Failed
                                "needs_input" -> TaskStatusKind.Waiting
                                "stopped" -> TaskStatusKind.Stopped
                                else -> TaskStatusKind.Done
                            }
                            else -> null
                        }
                        val statusTitle = linkedTask?.title?.trim().orEmpty().ifBlank {
                            msg.taskTitle?.trim().orEmpty().ifBlank {
                                msg.dispatchedTaskTitle?.trim().orEmpty()
                            }
                        }
                        if (statusKind != null && (linkedTask != null || !msg.fromTaskId.isNullOrBlank())) {
                            val openTask = linkedTask?.let { task ->
                                {
                                    state.selectHomeTab(HomeTab.Todo)
                                    state.expandedTask = task
                                    state.refreshPhoneState(task.id)
                                }
                            }
                            TaskStatusLine(
                                kind = statusKind,
                                title = statusTitle,
                                onStop = if (statusKind == TaskStatusKind.Running && linkedTask != null) {
                                    { state.stopTask(linkedTask.id) }
                                } else {
                                    null
                                },
                                onOpen = openTask,
                            )
                        }

                    }

                    if (msg.isAmbientCue) {
                        Text(
                            text = s.ambientTitle,
                            color = c.textSecondary,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }

                    if (msg.text.isNotBlank()) {
                        BubbleQuickActionsRow(
                            copyText = msg.text,
                            onCopiedToast = { toastMsg -> state.showToast(toastMsg) },
                            onReply = {
                                state.quoteRef = QuoteRef(
                                    label = s.quote,
                                    snippet = msg.previewText(),
                                    messageId = msg.id.takeIf { it > 0L },
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BubbleQuickActionsRow(
    copyText: String,
    onCopiedToast: (String) -> Unit,
    onReply: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val clipboard = LocalClipboardManager.current
    var copied by remember(copyText) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    Row(
        modifier = Modifier.padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .clickable {
                    clipboard.setText(AnnotatedString(copyText))
                    copied = true
                    onCopiedToast(s.toastCopiedMessage)
                }
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PietoIcon(
                kind = if (copied) IconKind.Check else IconKind.Copy,
                tint = if (copied) c.emerald else c.textMuted,
                size = 13.dp,
            )
            Text(
                text = if (copied) s.copied else s.copy,
                color = if (copied) c.emerald else c.textMuted,
                fontSize = 11.5.sp,
            )
        }

        Row(
            modifier = Modifier
                .clip(CircleShape)
                .clickable { onReply() }
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PietoIcon(
                kind = IconKind.Reply,
                tint = c.textMuted,
                size = 13.dp,
            )
            Text(
                text = s.reply,
                color = c.textMuted,
                fontSize = 11.5.sp,
            )
        }
    }
}

@Composable
private fun ErrorAssistantBubble(
    msg: ChatMessage.AiPlain,
    state: PietoUiState,
    onLongPress: (Rect?, Offset?) -> Unit,
    selectionActive: Boolean = false,
) {
    val c = LocalPietoColors.current
    var showDetail by remember(msg.id) { mutableStateOf(false) }
    val isConfigOrQuota = msg.actionHint == "configure_key" || msg.actionHint == "check_balance"
    val accentColor = if (isConfigOrQuota) c.amber else c.danger
    val cardBg = if (c.isDark) {
        if (isConfigOrQuota) Color(0xFF211A10) else Color(0xFF231518)
    } else {
        c.surfaceCard
    }

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Column(
            modifier = Modifier
                .widthIn(max = 316.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(cardBg)
                .border(1.dp, accentColor.copy(alpha = 0.48f), RoundedCornerShape(20.dp))
                .then(if (selectionActive) Modifier else Modifier.bubbleLongPressAnchor(msg.id, onLongPress))
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Text(
                    text = when (msg.actionHint) {
                        "configure_key" -> "需要配置 API Key"
                        "check_balance" -> "余额或额度不足"
                        else -> "回复未能生成"
                    },
                    color = accentColor,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (selectionActive) {
                NativeSelectableText(
                    text = msg.text,
                    textColor = c.textPrimary,
                    fontSizeSp = 14f,
                    extraLineSpacingSp = 6f,
                    onTapDismiss = { state.selectTextMsg = null },
                )
            } else {
                Text(
                    text = msg.text,
                    color = c.textPrimary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val (ctaLabel, onCta) = when (msg.actionHint) {
                    "configure_key" -> "去配 Key" to { state.openApiKeySettings() }
                    "check_balance" -> "查看余额" to { state.openUsageSheet() }
                    else -> if (msg.retryable) {
                        "重试上一条" to { state.retryLastUserMessage(msg.channelId) }
                    } else {
                        null to null
                    }
                }
                if (ctaLabel != null && onCta != null) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(accentColor.copy(alpha = if (c.isDark) 0.22f else 0.14f))
                            .border(1.dp, accentColor.copy(alpha = 0.5f), CircleShape)
                            .clickable { onCta() }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = ctaLabel,
                            color = accentColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                if (!msg.errorDetail.isNullOrBlank()) {
                    Text(
                        text = if (showDetail) "收起详情" else "查看详情",
                        color = c.textMuted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { showDetail = !showDetail }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }

            if (showDetail && !msg.errorDetail.isNullOrBlank()) {
                Text(
                    text = msg.errorDetail,
                    color = c.textMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (c.isDark) Color(0xFF141113) else c.surfaceInner)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
private fun AgentApprovalDockCard(
    approval: PendingApprovalItem,
    queueIndex: Int,
    totalCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    var nowMs by remember(approval.id) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(approval.id, approval.createdAt) {
        if (approval.createdAt <= 0L) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val remainingSec = if (approval.createdAt > 0L) {
        ((approval.createdAt + 300_000L - nowMs) / 1000L).coerceAtLeast(0L)
    } else {
        null
    }
    val remainingLabel = remainingSec?.let { sec ->
        val m = sec / 60L
        val r = sec % 60L
        "剩 %d:%02d".format(m, r)
    }
    val headline = approval.title.ifBlank { s.chatApprovalRequestTitle }

    val cardBg = if (c.isDark) Color(0xFF211A10) else c.surfaceCard
    val titleColor = if (c.isDark) Color(0xFFFFEDC8) else c.textPrimary
    val countColor = if (c.isDark) Color(0xFFCBB894) else c.textMuted
    val detailColor = if (c.isDark) Color(0xFFE6D8BE) else c.textSecondary
    val codeBg = if (c.isDark) Color(0xFF17130C) else c.surfaceInner
    val codeBorder = if (c.isDark) Color(0xFF4D4236) else c.hairlineStrong
    val codeText = if (c.isDark) Color(0xFFF3EAD8) else c.textPrimary
    val approveTextColor = if (c.isDark) Color(0xFF1A1205) else Color.White
    val denyBg = if (c.isDark) Color(0xFF2D261F) else c.surfaceInner
    val denyBorder = if (c.isDark) Color(0xFF4D4236) else c.hairlineStrong
    val denyTextColor = if (c.isDark) Color(0xFFE5DFD5) else c.textPrimary

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBg)
            .border(1.1.dp, c.amber.copy(alpha = 0.58f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(c.amber),
                )
                Text(
                    text = if (approval.title.isBlank()) headline else s.chatApprovalConfirmTool(approval.title.trim()),
                    color = titleColor,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (remainingLabel != null) {
                Text(
                    text = remainingLabel,
                    color = if ((remainingSec ?: 999L) <= 60L) c.danger else countColor,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (approval.description.isNotBlank()) {
            Text(
                text = approval.description.trim(),
                color = detailColor,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (approval.reason.isNotBlank()) {
            Text(
                text = approval.reason.trim(),
                color = countColor,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (approval.argsPreview.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(codeBg)
                    .border(0.8.dp, codeBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    text = approval.argsPreview.trim(),
                    color = codeText,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (totalCount > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable { onPrev() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.ChevronLeft, tint = countColor, size = 12.dp)
                }
                Text(
                    text = s.chatApprovalQueueLabel(queueIndex, totalCount),
                    color = countColor,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable { onNext() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.ChevronRight, tint = countColor, size = 12.dp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.amber)
                    .clickable { onApprove() }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = s.chatApprovalAllowOnce,
                    color = approveTextColor,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(denyBg)
                    .border(0.8.dp, denyBorder, RoundedCornerShape(10.dp))
                    .clickable { onReject() }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = s.deny,
                    color = denyTextColor,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ClickableQuoteStrip(
    text: String,
    isUserBubble: Boolean,
    clickable: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val stripBg = when {
        isUserBubble -> Color.Black.copy(alpha = 0.22f)
        c.isDark -> Color.Black.copy(alpha = 0.28f)
        else -> Color.Black.copy(alpha = 0.06f)
    }
    val barColor = when {
        isUserBubble -> Color.White.copy(alpha = 0.65f)
        c.isDark -> Color.White.copy(alpha = 0.45f)
        else -> c.accent.primary.copy(alpha = 0.65f)
    }
    val stripTextColor = when {
        isUserBubble -> Color.White.copy(alpha = 0.78f)
        c.isDark -> Color.White.copy(alpha = 0.68f)
        else -> c.textSecondary
    }
    Row(
        modifier = Modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(stripBg)
            .then(if (clickable) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(12.dp)
                .clip(CircleShape)
                .background(barColor),
        )
        Text(
            text = text,
            color = stripTextColor,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 极简回复占位气泡：柔和三点呼吸动画，无任何思考链噪音。
 */
@Composable
private fun AmbientSoundBars(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val level by PietoAmbientAudioService.inputLevel.collectAsState()
    val bars = remember { mutableStateListOf(0f, 0f, 0f, 0f, 0f) }
    LaunchedEffect(level) {
        bars.removeAt(0)
        bars.add(level)
    }
    Row(
        modifier = modifier.height(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        bars.forEachIndexed { index, value ->
            val factor = when (index) {
                2 -> 1f
                1, 3 -> 0.78f
                else -> 0.55f
            }
            val barHeight by animateDpAsState(
                targetValue = (2.5f + value.coerceIn(0f, 1f) * 13f * factor).dp,
                animationSpec = tween(durationMillis = 90),
                label = "ambient_level_bar_$index",
            )
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(barHeight)
                    .clip(RoundedCornerShape(1.dp))
                    .background(color.copy(alpha = 0.45f + 0.55f * value.coerceIn(0f, 1f))),
            )
        }
    }
}

@Composable
private fun PendingBreathingBubble(
    stopping: Boolean,
    onStop: () -> Unit,
) {
    val c = LocalPietoColors.current
    val transition = rememberInfiniteTransition(label = "ai_breathing")
    val a1 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "dot1",
    )
    val a2 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650, delayMillis = 180), RepeatMode.Reverse),
        label = "dot2",
    )
    val a3 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650, delayMillis = 360), RepeatMode.Reverse),
        label = "dot3",
    )

    val s = LocalPietoStrings.current
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(22.dp))
                .background(c.aiBubble)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val dotColor = if (c.isDark) Color(0xFFC5CCD9) else c.textMuted
            listOf(a1, a2, a3).forEach { alpha ->
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .alpha(alpha)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = if (stopping) s.chatPendingStopping else s.chatPendingWorking,
                color = c.textSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
            if (!stopping) {
                Spacer(modifier = Modifier.width(2.dp))
                Text(
                    text = s.chatPendingStop,
                    color = c.accent.light,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onStop() }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun VoiceRecordingGlowOverlay(
    voiceState: ChatVoiceInputState,
    isCancelling: Boolean,
    modifier: Modifier = Modifier,
) {
    val s = LocalPietoStrings.current
    val glowCoreColor by animateColorAsState(
        targetValue = if (isCancelling) Color(0xFFEF4444) else Color(0xFF28A4FF),
        animationSpec = tween(180),
        label = "voice_glow_core",
    )
    val glowMidColor by animateColorAsState(
        targetValue = if (isCancelling) Color(0xFFDC2626) else Color(0xFF1478E8),
        animationSpec = tween(180),
        label = "voice_glow_mid",
    )
    val glowOuterColor by animateColorAsState(
        targetValue = if (isCancelling) Color(0xFF7F1D1D) else Color(0xFF0A3A7A),
        animationSpec = tween(180),
        label = "voice_glow_outer",
    )

    val rawLevel = when (voiceState) {
        is ChatVoiceInputState.Recording -> voiceState.level
        else -> 0.08f
    }
    val smoothLevel by animateFloatAsState(
        targetValue = rawLevel.coerceIn(0f, 1f),
        animationSpec = tween(70),
        label = "voice_wave_level",
    )

    val infiniteTransition = rememberInfiniteTransition(label = "voice_wave_phase")
    val phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 620),
            repeatMode = RepeatMode.Restart,
        ),
        label = "voice_wave_phase_val",
    )
    val phaseFast by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 380),
            repeatMode = RepeatMode.Restart,
        ),
        label = "voice_wave_phase_fast_val",
    )

    val hintText = when {
        isCancelling -> s.chatVoiceReleaseToCancel
        voiceState is ChatVoiceInputState.PreparingModel -> s.chatVoicePreparing
        voiceState is ChatVoiceInputState.Transcribing -> s.chatVoiceTranscribing
        else -> s.chatVoiceReleaseToSend
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(250.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // Soft dark-to-glow vertical backdrop so the chat text fades smoothly into the glow
            drawRect(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.28f to glowOuterColor.copy(alpha = 0.22f),
                        0.60f to glowMidColor.copy(alpha = 0.62f),
                        1.0f to glowCoreColor.copy(alpha = 0.96f),
                    ),
                ),
            )

            // Luminous radial dome anchored at the bottom center (Doubao-style bloom)
            val radius = max(w * 0.78f, h * 1.1f)
            drawRect(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to glowCoreColor.copy(alpha = 0.92f),
                        0.42f to glowMidColor.copy(alpha = 0.58f),
                        0.76f to glowOuterColor.copy(alpha = 0.18f),
                        1.0f to Color.Transparent,
                    ),
                    center = Offset(w * 0.5f, h * 0.94f),
                    radius = radius,
                ),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = hintText,
                color = Color.White.copy(alpha = if (isCancelling) 0.96f else 0.86f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(Modifier.height(22.dp))

            // Horizontal row of crisp capsule waveform bars (Doubao style)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .height(28.dp),
            ) {
                val barCount = 42
                val barWidth = 2.6.dp.toPx()
                val totalBarsWidth = barCount * barWidth
                val gap = ((size.width - totalBarsWidth) / (barCount - 1)).coerceAtLeast(1.5.dp.toPx())
                val centerY = size.height / 2f
                val maxBarHeight = size.height * 0.92f
                val baseBarHeight = 6.dp.toPx()
                val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

                for (i in 0 until barCount) {
                    val normPos = i.toFloat() / (barCount - 1).toFloat() // 0..1
                    val distFromCenter = abs(normPos - 0.5f) * 2f // 0 at center, 1 at edges
                    val edgeFade = (1f - (distFromCenter * distFromCenter * 0.65f)).coerceIn(0.28f, 1f)

                    val wave = (
                        sin(phase + i * 0.55f) * 0.55f +
                            sin(phaseFast + i * 0.31f) * 0.45f + 1f
                        ) * 0.5f // 0..1
                    val energy = if (isCancelling) {
                        0.10f * wave
                    } else {
                        (0.06f + smoothLevel * 1.05f) * (0.22f + 0.78f * wave) * edgeFade
                    }
                    val barH = (baseBarHeight + (maxBarHeight - baseBarHeight) * energy)
                        .coerceIn(baseBarHeight, maxBarHeight)
                    val x = i * (barWidth + gap)
                    val alpha = (if (isCancelling) 0.55f else 0.92f) *
                        if (i < 2 || i > barCount - 3) 0.45f else 1f

                    drawRoundRect(
                        color = Color.White.copy(alpha = alpha),
                        topLeft = Offset(x, centerY - barH / 2f),
                        size = Size(barWidth, barH),
                        cornerRadius = corner,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectDockCard(
    card: ConnectCardItem,
    pendingCount: Int,
    queueIndex: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    resolving: Boolean,
    onOpenUrl: (url: String, code: String?) -> Unit,
    onSkip: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    var collapsed by remember(card.id) { mutableStateOf(false) }
    val appTitle = card.appName.ifBlank { card.appId }
    val isUserAction = card.kind == "user-action"
    val displayTitle = card.title.trim().ifBlank { appTitle.trim() }.ifBlank { s.chatConnectHelpTitle }

    if (collapsed) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.surfaceCard)
                .border(1.1.dp, c.accent.primary.copy(alpha = 0.48f), RoundedCornerShape(16.dp))
                .clickable { collapsed = false }
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(c.accent.primary),
            )
            Text(
                text = "${s.chatConnectHelpTitle} · $displayTitle",
                color = c.textPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = s.chatDecisionExpand,
                color = c.accent.light,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.surfaceCard)
            .border(1.1.dp, c.accent.primary.copy(alpha = 0.48f), RoundedCornerShape(18.dp))
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(c.accent.primary),
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = s.chatConnectHelpTitle,
                    color = c.accent.light,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "· $displayTitle",
                    color = c.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pendingCount > 1) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable { onPrev() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.ChevronLeft, tint = c.textSecondary, size = 12.dp)
                }
                Text(
                    text = "$queueIndex/$pendingCount",
                    color = c.textMuted,
                    fontSize = 11.sp,
                )
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable { onNext() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.ChevronRight, tint = c.textSecondary, size = 12.dp)
                }
            }
            Text(
                text = s.chatDecisionLater,
                color = c.textMuted,
                fontSize = 11.5.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { collapsed = true }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }

        if (card.purpose.isNotBlank()) {
            Text(
                text = card.purpose.trim(),
                color = c.textPrimary,
                fontSize = 13.5.sp,
                lineHeight = 19.5.sp,
            )
        }

        if (isUserAction && card.instruction.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(c.accent.primary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "1",
                        color = c.accent.light,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = card.instruction.trim(),
                    color = c.textPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.5.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (!card.code.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceElevated)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = card.code,
                    color = c.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(c.surfaceInner)
                .border(1.dp, c.hairline, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Text(
                text = s.chatConnectSkipHint,
                color = c.textMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val targetUrl = card.url
            if (!targetUrl.isNullOrBlank()) {
                val primaryLabel = if (isUserAction) {
                    card.actionLabel.ifBlank { s.chatConnectActionFallback }
                } else {
                    s.chatConnectOAuthFallback
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary.copy(alpha = if (resolving) 0.5f else 1f))
                        .clickable(enabled = !resolving) { onOpenUrl(targetUrl, card.code) }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = primaryLabel,
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surfaceElevated)
                    .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                    .clickable(enabled = !resolving) { onSkip() }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (resolving) s.chatConnectResolving else s.chatConnectSkip,
                    color = c.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

private enum class TaskStatusKind { Running, Waiting, Done, Failed, Stopped }

@Composable
private fun TaskStatusLine(
    kind: TaskStatusKind,
    title: String,
    onStop: (() -> Unit)?,
    onOpen: (() -> Unit)?,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val tone = when (kind) {
        TaskStatusKind.Running -> c.accent.light
        TaskStatusKind.Waiting -> c.amber
        TaskStatusKind.Done -> c.emerald
        TaskStatusKind.Failed -> c.danger
        TaskStatusKind.Stopped -> c.textSecondary
    }
    val text = when (kind) {
        TaskStatusKind.Running -> if (title.isNotBlank()) s.chatStatusWorking(title) else s.chatStatusWorkingShort
        TaskStatusKind.Waiting -> if (title.isNotBlank()) s.chatStatusWaiting(title) else s.chatStatusWaitingShort
        TaskStatusKind.Done -> if (title.isNotBlank()) s.chatStatusDone(title) else s.chatStatusDoneShort
        TaskStatusKind.Failed -> if (title.isNotBlank()) s.chatStatusFailed(title) else s.chatStatusFailedShort
        TaskStatusKind.Stopped -> if (title.isNotBlank()) s.chatStatusStopped(title) else s.chatStatusStoppedShort
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(tone.copy(alpha = 0.11f))
            .border(0.8.dp, tone.copy(alpha = 0.26f), RoundedCornerShape(10.dp))
            .then(
                if (onOpen != null && kind != TaskStatusKind.Running) {
                    Modifier.clickable { onOpen() }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (kind) {
            TaskStatusKind.Running -> CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.6.dp,
                color = tone,
                trackColor = tone.copy(alpha = 0.2f),
            )
            TaskStatusKind.Waiting -> Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(tone),
            )
            else -> Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    glyph = when (kind) {
                        TaskStatusKind.Done -> "✓"
                        TaskStatusKind.Failed -> "✕"
                        else -> "—"
                    },
                    tint = tone,
                    size = 10.dp,
                )
            }
        }
        Text(
            text = text,
            color = tone,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onStop != null) {
            Text(
                text = s.chatTaskActionStop,
                color = tone,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onStop() }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        } else if (onOpen != null && kind == TaskStatusKind.Waiting) {
            Text(
                text = s.chatTaskActionView,
                color = tone,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onOpen() }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
    }
}

/**
 * 用画布绘制状态图标（✓ ✕ ⊘ ! ■ —），避免字体基线导致图标在圆形里偏心。
 */
@Composable
private fun GlyphIcon(
    glyph: String,
    tint: Color,
    size: Dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.14f).coerceAtLeast(1.2f)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            "✓" -> {
                val path = Path().apply {
                    moveTo(w * 0.14f, h * 0.52f)
                    lineTo(w * 0.40f, h * 0.78f)
                    lineTo(w * 0.86f, h * 0.22f)
                }
                drawPath(path, tint, style = stroke)
            }
            "✕" -> {
                drawLine(tint, Offset(w * 0.20f, h * 0.20f), Offset(w * 0.80f, h * 0.80f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.80f, h * 0.20f), Offset(w * 0.20f, h * 0.80f), strokeWidth, StrokeCap.Round)
            }
            "⊘" -> {
                drawCircle(tint, radius = w * 0.34f, center = Offset(w / 2f, h / 2f), style = stroke)
                drawLine(tint, Offset(w * 0.26f, h * 0.74f), Offset(w * 0.74f, h * 0.26f), strokeWidth, StrokeCap.Round)
            }
            "!" -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.16f), Offset(w * 0.5f, h * 0.56f), strokeWidth, StrokeCap.Round)
                drawCircle(tint, radius = strokeWidth * 0.65f, center = Offset(w * 0.5f, h * 0.84f))
            }
            "■" -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.20f, h * 0.20f),
                    size = Size(w * 0.60f, h * 0.60f),
                    cornerRadius = CornerRadius(w * 0.12f),
                )
            }
            else -> {
                drawLine(tint, Offset(w * 0.16f, h * 0.5f), Offset(w * 0.84f, h * 0.5f), strokeWidth, StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun ReceiptRow(
    receipt: ReceiptItem,
    onAction: () -> Unit,
) {
    val c = LocalPietoColors.current
    val toneColor = when (receipt.tone) {
        ReceiptTone.Ok -> c.emerald
        ReceiptTone.Muted -> c.textSecondary
        ReceiptTone.Warn -> c.amber
        ReceiptTone.Bad -> c.danger
    }
    val isMuted = receipt.tone == ReceiptTone.Muted
    val iconBg = if (isMuted) {
        if (c.isDark) Color(0x14FFFFFF) else Color(0x0F000000)
    } else {
        toneColor.copy(alpha = 0.16f)
    }
    val iconBorder = if (isMuted) c.hairlineStrong else toneColor.copy(alpha = 0.45f)

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Row(
            modifier = Modifier
                .widthIn(max = 336.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(c.surfaceCard)
                .border(1.dp, c.hairlineStrong, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(iconBg)
                    .border(1.dp, iconBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    glyph = receipt.icon,
                    tint = toneColor,
                    size = 11.dp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (receipt.subject.isNotBlank()) {
                    Text(
                        text = receipt.subject,
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = receipt.result,
                    color = if (isMuted) c.textSecondary else c.textPrimary,
                    fontSize = 13.5.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val actionLabel = receipt.actionLabel
            if (!actionLabel.isNullOrBlank()) {
                Text(
                    text = actionLabel,
                    color = c.accent.light,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.accent.primary.copy(alpha = 0.12f))
                        .border(1.dp, c.accent.primary.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                        .clickable { onAction() }
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                )
            }
        }
    }
}
