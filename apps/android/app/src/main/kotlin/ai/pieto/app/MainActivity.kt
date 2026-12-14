package ai.pieto.app

import ai.pieto.app.i18n.AppLanguage
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.i18n.PietoStrings
import ai.pieto.app.runtime.PietoRuntimeController
import ai.pieto.app.settings.PietoNotifications
import ai.pieto.app.ui.chat.ChatHomeScreen
import ai.pieto.app.ui.components.BubbleContextMenuOverlay
import ai.pieto.app.ui.components.FloatingToast
import ai.pieto.app.ui.drawer.PietoSideDrawer
import ai.pieto.app.ui.model.ChatMessage
import ai.pieto.app.ui.model.HomeTab
import ai.pieto.app.ui.model.QuoteRef
import ai.pieto.app.ui.model.previewText
import ai.pieto.app.ui.model.rememberPietoUiState
import ai.pieto.app.ui.settings.QuickSetupOnboardingOverlay
import ai.pieto.app.ui.settings.SubpageHost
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
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.delay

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
    val isDark = resolveDarkTheme(state.selectedThemeMode)
    val resolvedLanguage = AppLanguage.resolved(context, state.selectedLanguage)
    val strings = remember(resolvedLanguage) { PietoStrings.forLanguage(resolvedLanguage) }

    SideEffect {
        onThemeDarkChanged(isDark)
    }

    // Auto-dismiss toast after 2s
    LaunchedEffect(state.toastSeq) {
        if (state.toastMessage != null) {
            delay(2000)
            state.toastMessage = null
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
        enabled = state.expandedSummary != null ||
            state.expandedTask != null ||
            state.contextMenuMsg != null ||
            state.currentSubpage != null ||
            state.drawerOpen ||
            state.plusDrawerOpen ||
            state.activeHomeTab != HomeTab.Chat,
    ) {
        when {
            state.expandedSummary != null -> state.expandedSummary = null
            state.expandedTask != null -> state.expandedTask = null
            state.contextMenuMsg != null -> state.contextMenuMsg = null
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
            AnimatedContent(
                targetState = state.currentSubpage,
                transitionSpec = {
                    if (targetState != null) {
                        slideInHorizontally(tween(240)) { it } togetherWith fadeOut(tween(150))
                    } else {
                        fadeIn(tween(150)) togetherWith slideOutHorizontally(tween(220)) { it }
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
                BubbleContextMenuOverlay(
                    onCopy = {
                        clipboard.setText(AnnotatedString(menuMsg.previewText()))
                        state.contextMenuMsg = null
                        state.showToast("已复制消息内容")
                    },
                    onReply = {
                        state.quoteRef = QuoteRef(
                            label = "引用",
                            snippet = menuMsg.previewText(),
                            messageId = menuMsg.id.takeIf { it > 0L },
                        )
                        state.contextMenuMsg = null
                    },
                    onDismiss = { state.contextMenuMsg = null },
                )
            }

            // 5. First-Launch 3-Step Quick Setup Onboarding Overlay
            AnimatedVisibility(
                visible = !state.onboardingCompleted,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
            ) {
                QuickSetupOnboardingOverlay(state = state)
            }

            // 6. Floating Toast
            AnimatedVisibility(
                visible = state.toastMessage != null,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(200)),
            ) {
                state.toastMessage?.let { FloatingToast(it) }
            }
        }
        }
    }
}
