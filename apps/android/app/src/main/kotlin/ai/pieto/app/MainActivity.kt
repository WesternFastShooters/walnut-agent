package ai.pieto.app

import ai.pieto.app.i18n.AppLanguage
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.i18n.PietoStrings
import ai.pieto.app.runtime.PietoRuntimeController
import ai.pieto.app.settings.PietoAmbientAudioService
import ai.pieto.app.settings.PietoAppLinkStore
import ai.pieto.app.settings.PietoNotifications
import ai.pieto.app.ui.chat.ChatHomeScreen
import ai.pieto.app.ui.chat.MarkdownBubbleText
import ai.pieto.app.ui.components.BubbleContextAction
import ai.pieto.app.ui.components.BubbleContextMenuOverlay
import ai.pieto.app.ui.components.FloatingToast
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.SelectTextOverlay
import ai.pieto.app.ui.components.UsageAndBalanceSheet
import ai.pieto.app.ui.components.openDeepSeekTopUp
import ai.pieto.app.ui.drawer.PietoSideDrawer
import ai.pieto.app.ui.model.AiPlainTaskMenuEntry
import ai.pieto.app.ui.model.ChatMessage
import ai.pieto.app.ui.model.EngineState
import ai.pieto.app.ui.model.GlobalAttentionItem
import ai.pieto.app.ui.model.HomeTab
import ai.pieto.app.ui.model.QuoteRef
import ai.pieto.app.ui.model.previewText
import ai.pieto.app.ui.model.resolveAiPlainTaskMenuEntry
import ai.pieto.app.ui.model.rememberPietoUiState
import ai.pieto.app.ui.settings.QuickSetupOnboardingOverlay
import ai.pieto.app.ui.settings.SubpageHost
import ai.pieto.app.ui.theme.LocalPietoColors
import ai.pieto.app.ui.theme.PietoTheme
import ai.pieto.app.ui.theme.resolveDarkTheme
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var pendingFocusPhoneTaskId by mutableStateOf<String?>(null)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppLanguage.applyDefaultLocale(this)
        super.onCreate(savedInstanceState)
        handleLaunchIntent(intent)
        PietoNotifications.ensureChannels(applicationContext)
        // Boot embedded DSH Node runtime inside this Android device (127.0.0.1:8787)
        PietoRuntimeController.start(applicationContext)
        applySystemBars(dark = true)
        setContent {
            PietoApp(
                focusPhoneTaskId = pendingFocusPhoneTaskId,
                onFocusPhoneTaskConsumed = { pendingFocusPhoneTaskId = null },
                onThemeDarkChanged = { dark -> applySystemBars(dark) },
            )
        }
    }

    private fun applySystemBars(dark: Boolean) {
        val transparent = Color.TRANSPARENT
        val lightScrim = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val darkScrim = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
        enableEdgeToEdge(
            statusBarStyle = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent),
            navigationBarStyle = if (dark) SystemBarStyle.dark(darkScrim) else SystemBarStyle.light(lightScrim, darkScrim),
        )
    }

    override fun onResume() {
        super.onResume()
        val cfg = PietoAppLinkStore.loadConfig(applicationContext)
        if (cfg.ambientListeningEnabled) {
            PietoAmbientAudioService.syncWithConfig(applicationContext, cfg)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        val taskId = intent?.getStringExtra("pieto_phone_task_id")?.trim()
        if (!taskId.isNullOrEmpty()) {
            pendingFocusPhoneTaskId = taskId
        }
    }
}

@Composable
fun PietoApp(
    focusPhoneTaskId: String? = null,
    onFocusPhoneTaskConsumed: () -> Unit = {},
    onThemeDarkChanged: (Boolean) -> Unit = {},
) {
    val state = rememberPietoUiState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val isDark = resolveDarkTheme(state.selectedThemeMode)
    val resolvedLanguage = AppLanguage.resolved(context, state.selectedLanguage)
    val strings = remember(resolvedLanguage) { PietoStrings.forLanguage(resolvedLanguage) }

    SideEffect {
        state.currentStrings = strings
    }

    LaunchedEffect(isDark) {
        onThemeDarkChanged(isDark)
    }

    // Dismiss focus & soft keyboard whenever drawer, top-level tab, or subpage changes
    LaunchedEffect(state.drawerOpen, state.activeHomeTab, state.currentSubpage) {
        focusManager.clearFocus(force = true)
        softwareKeyboardController?.hide()
    }

    // Auto-dismiss toast (longer for error notices so users can read them)
    LaunchedEffect(state.toastSeq) {
        if (state.toastMessage != null) {
            delay(if (state.toastIsError) 3500L else 2000L)
            state.toastMessage = null
            state.toastIsError = false
        }
    }

    // Launch live connection to local pieto-runtime (127.0.0.1:8787)
    LaunchedEffect(Unit) {
        state.startBackendSync()
    }

    // Jump directly to the phone_live bubble when tapped from a high-priority background notification
    LaunchedEffect(focusPhoneTaskId, state.messages.size) {
        val tid = focusPhoneTaskId ?: return@LaunchedEffect
        state.activeHomeTab = HomeTab.Chat
        state.refreshPhoneState(tid)
        val boundMsg = state.messages.lastOrNull {
            it is ChatMessage.AiPlain && it.phoneTaskId == tid
        }
        if (boundMsg != null) {
            state.jumpToMessage(boundMsg.id)
            onFocusPhoneTaskConsumed()
        }
    }

    // Handle system back cleanly across overlays, subpages, and drawers
    BackHandler(
        enabled = state.showUsageSheet ||
            state.expandedSummary != null ||
            state.expandedTask != null ||
            state.selectTextMsg != null ||
            state.contextMenuMsg != null ||
            state.currentSubpage != null ||
            state.drawerOpen ||
            state.plusDrawerOpen ||
            state.activeHomeTab != HomeTab.Chat,
    ) {
        when {
            state.showUsageSheet -> state.showUsageSheet = false
            state.expandedSummary != null -> state.expandedSummary = null
            state.expandedTask != null -> state.expandedTask = null
            state.selectTextMsg != null -> state.selectTextMsg = null
            state.contextMenuMsg != null -> state.dismissContextMenu()
            state.popSubpage() -> Unit
            state.drawerOpen -> state.drawerOpen = false
            state.plusDrawerOpen -> state.plusDrawerOpen = false
            state.activeHomeTab != HomeTab.Chat -> state.activeHomeTab = HomeTab.Chat
        }
    }

    CompositionLocalProvider(LocalPietoStrings provides strings) {
        PietoTheme(dark = isDark, accent = state.selectedAccent) {
            Box(modifier = Modifier.fillMaxSize()) {
            // 1. Main Continuous Chat Home Screen
            ChatHomeScreen(state = state)

            // 2. Left Slide Drawer
            PietoSideDrawer(state = state)

            // 3. Animated Subpages (Settings & all sub-screens)
            // 原生移动端不透明推入/退出栈动画：进入深一层从右滑入盖住上层（上层轻微左移视差，绝不透明露底）；返回时当前页向右滑出露出上层
            AnimatedContent(
                targetState = state.currentSubpage,
                transitionSpec = {
                    val initialDepth = subpageDepth(initialState)
                    val targetDepth = subpageDepth(targetState)
                    val spec = tween<androidx.compose.ui.unit.IntOffset>(
                        durationMillis = 270,
                        easing = FastOutSlowInEasing,
                    )
                    if (targetDepth >= initialDepth) {
                        val enter = if (targetState != null) {
                            slideInHorizontally(spec) { it }
                        } else {
                            EnterTransition.None
                        }
                        val exit = if (initialState != null) {
                            slideOutHorizontally(spec) { -it / 4 }
                        } else {
                            ExitTransition.None
                        }
                        (enter togetherWith exit).apply {
                            targetContentZIndex = 1f
                        }
                    } else {
                        val enter = if (targetState != null) {
                            slideInHorizontally(spec) { -it / 4 }
                        } else {
                            EnterTransition.None
                        }
                        val exit = if (initialState != null) {
                            slideOutHorizontally(spec) { it }
                        } else {
                            ExitTransition.None
                        }
                        (enter togetherWith exit).apply {
                            targetContentZIndex = -1f
                        }
                    }
                },
                label = "subpage_transition",
            ) { page ->
                if (page != null) {
                    SubpageHost(page = page, state = state)
                }
            }

            // 4. Bubble Long-Press Context Menu
            val menuMsg = state.contextMenuMsg
            if (menuMsg != null) {
                val colors = LocalPietoColors.current
                val context = LocalContext.current
                val copyTextAction: (String) -> Unit = { text ->
                    clipboard.setText(AnnotatedString(text))
                    state.dismissContextMenu()
                    state.showToast(strings.toastCopiedMessage)
                }
                val quoteAction: () -> Unit = {
                    state.quoteRef = QuoteRef(
                        label = strings.quote,
                        snippet = menuMsg.previewText(),
                        messageId = menuMsg.id.takeIf { it > 0L },
                    )
                    state.dismissContextMenu()
                }
                val selectTextAction: () -> Unit = {
                    state.selectTextMsg = menuMsg
                    state.dismissContextMenu()
                }
                val shareTextAction: (String) -> Unit = { text ->
                    state.dismissContextMenu()
                    runCatching {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        val chooser = Intent.createChooser(sendIntent, strings.shareText).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(chooser)
                    }.onFailure {
                        state.showToast(strings.toastRetry, isError = true)
                    }
                }
                val actions = buildList {
                    when (menuMsg) {
                        is ChatMessage.User -> {
                            if (menuMsg.text.isNotBlank()) {
                                add(BubbleContextAction(IconKind.Copy, strings.copy) { copyTextAction(menuMsg.text) })
                                add(BubbleContextAction(IconKind.SelectText, strings.selectText, onClick = selectTextAction))
                            }
                            add(BubbleContextAction(IconKind.Reply, strings.quote, onClick = quoteAction))
                            add(
                                BubbleContextAction(
                                    icon = IconKind.Refresh,
                                    label = strings.resend,
                                    dividerBefore = true,
                                ) {
                                    state.dismissContextMenu()
                                    state.sendSegmentsMessage(
                                        segments = menuMsg.segments,
                                        rawText = menuMsg.text,
                                    )
                                },
                            )
                        }
                        is ChatMessage.AiPlain -> {
                            if (menuMsg.isError) {
                                val fullErrorText = listOfNotNull(
                                    menuMsg.text.takeIf { it.isNotBlank() },
                                    menuMsg.errorDetail?.takeIf { it.isNotBlank() },
                                ).joinToString("\n\n")
                                if (fullErrorText.isNotBlank()) {
                                    add(BubbleContextAction(IconKind.Copy, strings.copy) { copyTextAction(fullErrorText) })
                                }
                                if (menuMsg.text.isNotBlank()) {
                                    add(BubbleContextAction(IconKind.SelectText, strings.selectText, onClick = selectTextAction))
                                }
                                when (menuMsg.actionHint) {
                                    "configure_key" -> add(
                                        BubbleContextAction(IconKind.Settings, "去配 Key", dividerBefore = isNotEmpty()) {
                                            state.dismissContextMenu()
                                            state.openApiKeySettings()
                                        },
                                    )
                                    "check_balance" -> add(
                                        BubbleContextAction(IconKind.Grid, "查看余额", dividerBefore = isNotEmpty()) {
                                            state.dismissContextMenu()
                                            state.openUsageSheet()
                                        },
                                    )
                                    else -> if (menuMsg.retryable) {
                                        add(
                                            BubbleContextAction(IconKind.Refresh, strings.retry, dividerBefore = isNotEmpty()) {
                                                state.dismissContextMenu()
                                                state.retryLastUserMessage(menuMsg.channelId)
                                            },
                                        )
                                    }
                                }
                            } else {
                                if (menuMsg.text.isNotBlank()) {
                                    add(BubbleContextAction(IconKind.Copy, strings.copy) { copyTextAction(menuMsg.text) })
                                    add(BubbleContextAction(IconKind.SelectText, strings.selectText, onClick = selectTextAction))
                                    add(BubbleContextAction(IconKind.Share, strings.shareText) { shareTextAction(menuMsg.text) })
                                }
                                add(BubbleContextAction(IconKind.Reply, strings.quote, onClick = quoteAction))
                                val phoneFailed = menuMsg.phoneTaskId?.let { tid ->
                                    state.phoneLiveStates[tid]?.status?.lowercase() == "failed"
                                } == true
                                when (
                                    val entry = resolveAiPlainTaskMenuEntry(
                                        message = menuMsg,
                                        activeTasks = state.activeTasks,
                                        phoneFailed = phoneFailed,
                                    )
                                ) {
                                    is AiPlainTaskMenuEntry.DispatchedTask -> {
                                        val linkedTask = entry.task
                                        if (!linkedTask.done) {
                                            add(
                                                BubbleContextAction(
                                                    icon = IconKind.Close,
                                                    label = strings.todoStopTask,
                                                    tint = colors.danger,
                                                    dividerBefore = true,
                                                ) {
                                                    state.dismissContextMenu()
                                                    state.stopTask(linkedTask.id)
                                                },
                                            )
                                        }
                                        add(
                                            BubbleContextAction(
                                                icon = IconKind.Checklist,
                                                label = strings.viewTask,
                                                dividerBefore = linkedTask.done,
                                            ) {
                                                state.dismissContextMenu()
                                                state.expandedTask = linkedTask
                                            },
                                        )
                                    }
                                    AiPlainTaskMenuEntry.RetryPhoneTask -> {
                                        add(
                                            BubbleContextAction(
                                                icon = IconKind.Refresh,
                                                label = strings.retry,
                                                dividerBefore = true,
                                            ) {
                                                state.dismissContextMenu()
                                                menuMsg.phoneTaskId?.let { state.retryFailedTask(it) }
                                            },
                                        )
                                    }
                                    AiPlainTaskMenuEntry.None -> Unit
                                }
                            }
                        }
                    }
                }
                BubbleContextMenuOverlay(
                    anchorBounds = state.contextMenuAnchorBounds,
                    touchOffset = state.contextMenuTouchOffset,
                    alignEnd = menuMsg is ChatMessage.User,
                    actions = actions,
                    onDismiss = { state.dismissContextMenu() },
                )
            }

            // 4.5 Free Text Selection Sheet (conflict-free partial text copy)
            val selectMsg = state.selectTextMsg
            if (selectMsg != null) {
                val colors = LocalPietoColors.current
                SelectTextOverlay(
                    onCopyAll = {
                        clipboard.setText(AnnotatedString(selectMsg.previewText()))
                        state.selectTextMsg = null
                        state.showToast(strings.toastCopiedMessage)
                    },
                    onDismiss = { state.selectTextMsg = null },
                ) {
                    if (selectMsg is ChatMessage.AiPlain && !selectMsg.isError) {
                        MarkdownBubbleText(
                            markdown = selectMsg.text,
                            textColor = colors.textBubble,
                            selectable = false,
                        )
                    } else {
                        Text(
                            text = selectMsg.previewText(),
                            color = colors.textPrimary,
                            fontSize = 15.5.sp,
                            lineHeight = 24.sp,
                        )
                    }
                }
            }

            // 5. First-Launch 3-Step Quick Setup Onboarding Overlay
            AnimatedVisibility(
                visible = !state.onboardingCompleted,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
            ) {
                QuickSetupOnboardingOverlay(state = state)
            }

            // 5.5 Usage & Balance Half-Screen Sheet
            AnimatedVisibility(
                visible = state.showUsageSheet,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(160)),
            ) {
                UsageAndBalanceSheet(
                    usage = state.todayUsage,
                    balanceState = state.balanceState,
                    onRefresh = {
                        state.refreshTodayUsage {
                            withContext(Dispatchers.IO) { PietoAppLinkStore.readTodayUsage(context) }
                        }
                        state.refreshBalance(force = true)
                    },
                    onTopUp = { openDeepSeekTopUp(context, state) },
                    onSelectThreshold = { state.setLowBalanceThreshold(it) },
                    onDismiss = { state.showUsageSheet = false },
                )
            }

            // 5.8 Global Attention & Off-Chat Engine Status Banner (cross-channel / cross-tab / subpages)
            val attention = state.globalAttentionBanner
            val showOffChatEngineBanner = state.onboardingCompleted &&
                (state.currentSubpage != null || state.activeHomeTab != HomeTab.Chat) &&
                state.engineState != EngineState.Ready
            if (state.onboardingCompleted && (attention != null || showOffChatEngineBanner)) {
                val c = LocalPietoColors.current
                val s = LocalPietoStrings.current
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .zIndex(10f)
                        .statusBarsPadding()
                        .padding(top = 56.dp, start = 14.dp, end = 14.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showOffChatEngineBanner) {
                        val isMissingKey = state.engineState == EngineState.NeedsApiKey
                        val isStarting = state.engineState == EngineState.Starting
                        val bannerText = when {
                            isMissingKey -> "尚未配置 DeepSeek API Key，点击前往设置"
                            isStarting -> s.engineRetryingBanner
                            else -> state.runtimeErrorMessage ?: s.engineOfflineBanner
                        }
                        val bannerTint = if (!isMissingKey && !isStarting && !state.runtimeErrorMessage.isNullOrBlank()) c.danger else c.amber
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(c.surfaceElevated)
                                .border(1.dp, bannerTint.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                                .clickable {
                                    if (isMissingKey) {
                                        state.openApiKeySettings()
                                    } else {
                                        PietoRuntimeController.start(context)
                                        state.restartBackendSync()
                                        state.showToast(s.engineRetryingToast)
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(bannerTint),
                            )
                            Text(
                                text = bannerText,
                                color = bannerTint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            PietoIcon(
                                if (isMissingKey) IconKind.ChevronRight else IconKind.Refresh,
                                tint = bannerTint,
                                size = 14.dp,
                            )
                        }
                    }
                    if (attention != null && state.currentSubpage == null && !state.drawerOpen) {
                        GlobalAttentionBannerPill(
                            item = attention,
                            onClick = { state.jumpToAttention(attention) },
                        )
                    }
                }
            }

            // 6. Floating Toast
            AnimatedVisibility(
                visible = state.toastMessage != null,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(200)),
            ) {
                state.toastMessage?.let { FloatingToast(it, isError = state.toastIsError) }
            }
        }
        }
    }
}

@Composable
private fun GlobalAttentionBannerPill(
    item: GlobalAttentionItem,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (c.isDark) androidx.compose.ui.graphics.Color(0xFF231C11) else c.surfaceElevated)
            .border(1.1.dp, c.amber.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
            .clickable { onClick() }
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
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = if (item.totalCount > 1) "${item.title}（共 ${item.totalCount} 项）" else item.title,
                color = c.amber,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.subtitle.isNotBlank()) {
                Text(
                    text = item.subtitle,
                    color = c.textSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = "去处理",
            color = c.amber,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

private fun subpageDepth(page: ai.pieto.app.ui.model.Subpage?): Int = when (page) {
    null -> 0
    ai.pieto.app.ui.model.Subpage.Settings -> 1
    ai.pieto.app.ui.model.Subpage.VoiceprintManagement -> 3
    else -> 2
}
