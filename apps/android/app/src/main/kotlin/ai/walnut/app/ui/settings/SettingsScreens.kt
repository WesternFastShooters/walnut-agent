package ai.walnut.app.ui.settings

import java.util.Locale
import ai.walnut.app.BuildConfig
import ai.walnut.app.data.BalanceStatus
import ai.walnut.app.i18n.AppLanguage
import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.phone.WalnutPhoneEnv
import ai.walnut.app.phone.a11y.PhoneA11yService
import ai.walnut.app.phone.background.BackgroundControl
import ai.walnut.app.phone.setup.WalnutPhoneSetupManager
import ai.walnut.app.runtime.WalnutRuntimeController
import ai.walnut.app.settings.AmbientMode
import ai.walnut.app.settings.AppLinkConfig
import ai.walnut.app.settings.BackupException
import ai.walnut.app.settings.InstalledAppEntry
import ai.walnut.app.ambient.AmbientModelManager
import ai.walnut.app.ambient.ModelDownloadState
import ai.walnut.app.ambient.VoiceEnrollmentDialog
import ai.walnut.app.ambient.VoiceprintStore
import ai.walnut.app.settings.WalnutAmbientAudioService
import ai.walnut.app.settings.WalnutAppLinkStore
import androidx.compose.material3.LinearProgressIndicator
import ai.walnut.app.settings.WalnutBackupEngine
import ai.walnut.app.settings.WalnutBackupManifest
import ai.walnut.app.settings.WalnutNoticeListenerService
import ai.walnut.app.settings.WalnutNotifications
import ai.walnut.app.settings.ScheduledQuietHours
import ai.walnut.app.settings.ThemeMode
import ai.walnut.app.ui.components.DotToggle
import ai.walnut.app.ui.components.HairlineDivider
import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.components.WalnutTextField
import ai.walnut.app.ui.components.SectionLabel
import ai.walnut.app.ui.components.SubpageTopBar
import ai.walnut.app.ui.components.TonalGroupCard
import ai.walnut.app.ui.model.EngineState
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.model.Subpage
import ai.walnut.app.ui.model.formatTokenCount
import ai.walnut.app.ui.theme.AccentOption
import ai.walnut.app.ui.theme.LocalWalnutColors
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime

@Composable
fun SubpageHost(
    page: Subpage,
    state: WalnutUiState,
) {
    val c = LocalWalnutColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .navigationBarsPadding(),
    ) {
        when (page) {
            Subpage.Settings -> SettingsCenterPage(state)
            Subpage.DeepSeekModel -> DeepSeekModelPage(state)
            Subpage.UsageBalance -> UsageBalancePage(state)
            Subpage.EventListening -> EventListeningPage(state)
            Subpage.AmbientListening -> AmbientListeningPage(state)
            Subpage.VoiceWakeWord -> VoiceWakeWordPage(state)
            Subpage.QwenModel -> QwenModelPage(state)
            Subpage.DoubaoModel -> DoubaoModelPage(state)
            Subpage.VoiceprintManagement -> VoiceprintManagementPage(state)
            Subpage.CrossApp -> CrossAppPage(state)
            Subpage.Reminders -> RemindersPage(state)
            Subpage.Appearance -> AppearancePage(state)
            Subpage.Backup -> BackupPage(state)
        }
    }
}

private data class CrossAppReadiness(
    val a11yConnected: Boolean = false,
    val a11yEnabled: Boolean = false,
    val bgReady: Boolean = false,
) {
    /** 与后端 WalnutMikaPhoneEngine 严格对齐：只有无障碍真实连接（且后台通道就绪或无障碍可用）才算已就绪，绝不在无障碍断开时假报已开启。 */
    val isReady: Boolean
        get() = a11yConnected
}

private fun resolveBackgroundControl(context: Context): BackgroundControl? {
    val envBg = WalnutPhoneEnv.peek()?.background
    if (envBg != null) return envBg
    return runCatching { BackgroundControl.get(context.applicationContext ?: context) }.getOrNull()
}

private fun readCrossAppReadiness(context: Context): CrossAppReadiness {
    val app = context.applicationContext ?: context
    val a11yConnected = PhoneA11yService.isConnected()
    val a11yEnabled = PhoneA11yService.isEnabled(app)
    val bg = resolveBackgroundControl(app)
    val rawStatus = runCatching { bg?.status() }.getOrNull().orEmpty()
    val priv = rawStatus["privileged"] as? Map<*, *>
    val bgReady = (priv?.get("ready") as? Boolean) ?: (rawStatus["ready"] == true)

    return CrossAppReadiness(
        a11yConnected = a11yConnected,
        a11yEnabled = a11yEnabled,
        bgReady = bgReady,
    )
}

private fun openSystemSettingsIntent(context: Context, action: String, fallbackAction: String? = null): Boolean {
    val primary = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(primary) }.isSuccess) return true
    if (fallbackAction != null) {
        val fallback = Intent(fallbackAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(fallback) }.isSuccess) return true
    }
    return false
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

@Composable
private fun SettingsCenterPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var notifOverview by remember { mutableStateOf(WalnutNotifications.readOverview(context)) }
    var listenConfig by remember { mutableStateOf(WalnutAppLinkStore.loadConfig(context)) }
    val ambientRuntimeState by WalnutAmbientAudioService.runtimeState.collectAsState()
    val savedKey = WalnutRuntimeController.getApiKey(context)

    LaunchedEffect(state.autoOpenApiKeyEditor) {
        if (state.autoOpenApiKeyEditor) {
            state.autoOpenApiKeyEditor = false
            state.openSubpage(Subpage.DeepSeekModel)
        }
    }

    val engineStatus = when (state.engineState) {
        EngineState.Ready -> s.engineStatusLive
        EngineState.NeedsApiKey -> s.engineStatusUnconfigured
        EngineState.Starting -> s.engineStatusBooting
        EngineState.Offline -> s.engineStatusOffline
    }

    fun refreshStatus() {
        notifOverview = WalnutNotifications.readOverview(context)
        listenConfig = WalnutAppLinkStore.loadConfig(context)
        scope.launch {
            val snap = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            state.phoneControlReady = snap.isReady
        }
        state.refreshTodayUsage {
            withContext(Dispatchers.IO) { WalnutAppLinkStore.readTodayUsage(context) }
        }
        state.refreshBalance()
    }

    LaunchedEffect(Unit) {
        WalnutNotifications.ensureChannels(context, s)
        refreshStatus()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val listenSummary = when (val active = listenConfig.activeEventListenCount) {
        0 -> s.listenSummaryAllOff
        else -> s.listenSummaryCount(active)
    }

    val ambientSummary = if (listenConfig.ambientListeningEnabled) {
        s.ambientRuntimeStateLabel(ambientRuntimeState)
    } else {
        s.ambientSummaryOff
    }

    val crossAppSummary = when {
        !state.crossAppEnabled -> s.crossAppSummaryOff
        state.phoneControlReady -> s.crossAppSummaryOn
        else -> s.crossAppSummaryNeedGrant
    }
    val crossAppValueColor = if (state.crossAppEnabled && !state.phoneControlReady) c.amber else c.textSecondary

    val remindersActive = state.remindersEnabled && notifOverview.appAllowed
    val remindersSummary = when {
        !remindersActive -> s.remindersSummaryOff
        state.scheduledQuietHours.enabled -> s.remindersSummaryOnQuiet
        else -> s.remindersSummaryOn
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.settingsTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 1. 模型与引擎（DeepSeek 与 Qwen 各一个子页面）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionEngine)
                TonalGroupCard {
                    NavRow(
                        icon = IconKind.Brain,
                        title = s.engineApiKey,
                        value = if (savedKey.length > 8) "${savedKey.take(5)}…${savedKey.takeLast(4)} · $engineStatus" else engineStatus,
                        valueColor = when (state.engineState) {
                            EngineState.NeedsApiKey, EngineState.Offline -> c.amber
                            else -> c.textSecondary
                        },
                        forceStack = true,
                        onClick = { state.openSubpage(Subpage.DeepSeekModel) },
                    )
                    HairlineDivider()
                    val qwenConfig = WalnutRuntimeController.getQwenConfig(context)
                    val qwenConfigured = state.ambientQwenConfigured || qwenConfig.configured
                    val qwenStatus = if (qwenConfigured) s.qwenStatusConfigured else s.qwenStatusNotConfigured
                    val qwenValue = if (qwenConfig.apiKey.length > 8) {
                        "${qwenConfig.apiKey.take(5)}…${qwenConfig.apiKey.takeLast(4)} · $qwenStatus"
                    } else {
                        qwenStatus
                    }
                    NavRow(
                        icon = IconKind.ChatBubble,
                        title = s.qwenTitle,
                        value = if (WalnutRuntimeController.getRealtimeProvider(context) == "qwen") "$qwenValue · ${s.realtimeInUse}" else qwenValue,
                        valueColor = if (qwenConfigured) c.textSecondary else c.amber,
                        forceStack = true,
                        onClick = { state.openSubpage(Subpage.QwenModel) },
                    )
                    HairlineDivider()
                    val doubaoConfig = WalnutRuntimeController.getDoubaoConfig(context)
                    val doubaoConfigured = doubaoConfig.configured
                    val doubaoStatus = if (doubaoConfigured) s.qwenStatusConfigured else s.qwenStatusNotConfigured
                    val doubaoValue = if (doubaoConfig.apiKey.length > 8) {
                        "${doubaoConfig.apiKey.take(5)}…${doubaoConfig.apiKey.takeLast(4)} · $doubaoStatus"
                    } else {
                        doubaoStatus
                    }
                    NavRow(
                        icon = IconKind.ChatBubble,
                        title = s.doubaoTitle,
                        value = if (WalnutRuntimeController.getRealtimeProvider(context) == "doubao") "$doubaoValue · ${s.realtimeInUse}" else doubaoValue,
                        valueColor = if (doubaoConfigured) c.textSecondary else c.amber,
                        forceStack = true,
                        onClick = { state.openSubpage(Subpage.DoubaoModel) },
                    )
                }
            }

            // 2. 智能与隐私（事件监听 + 操作手机）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionSmartPrivacy)
                TonalGroupCard {
                    NavRow(
                        icon = IconKind.Volume,
                        title = s.listenTitle,
                        value = listenSummary,
                        onClick = { state.openSubpage(Subpage.EventListening) },
                    )
                    HairlineDivider()
                    NavRow(
                        icon = IconKind.Phone,
                        title = s.crossAppTitle,
                        value = crossAppSummary,
                        valueColor = crossAppValueColor,
                        onClick = { state.openSubpage(Subpage.CrossApp) },
                    )
                }
            }

            // 3. 具身（语音唤醒与声纹 + 听你所听）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionEmbodiment)
                TonalGroupCard {
                    val wakeSummary = if (listenConfig.isWakeWordActive) {
                        "已开启 · 「${listenConfig.wakeWordPhrase}」"
                    } else if (listenConfig.wakeWordPhrase.isNotBlank()) {
                        "未开启 · 「${listenConfig.wakeWordPhrase}」"
                    } else {
                        "未设置"
                    }
                    NavRow(
                        icon = IconKind.Volume,
                        title = "语音唤醒与声纹",
                        value = wakeSummary,
                        onClick = { state.openSubpage(Subpage.VoiceWakeWord) },
                    )
                    HairlineDivider()
                    NavRow(
                        icon = IconKind.Mic,
                        title = s.ambientTitle,
                        value = ambientSummary,
                        onClick = { state.openSubpage(Subpage.AmbientListening) },
                    )
                }
            }

            // 4. 通用（消息提醒 + 外观与语言 + 数据与备份）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionGeneral)
                TonalGroupCard {
                    NavRow(
                        icon = IconKind.Bell,
                        title = s.remindersTitle,
                        value = remindersSummary,
                        onClick = { state.openSubpage(Subpage.Reminders) },
                    )
                    HairlineDivider()
                    NavRow(
                        icon = IconKind.Globe,
                        title = s.appearanceTitle,
                        value = "${s.languageLabel(state.selectedLanguage)} · ${s.themeModeLabel(state.selectedThemeMode)}",
                        onClick = { state.openSubpage(Subpage.Appearance) },
                    )
                    HairlineDivider()
                    NavRow(
                        icon = IconKind.Download,
                        title = s.backupTitle,
                        value = s.backupValueHint,
                        onClick = { state.openSubpage(Subpage.Backup) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DeepSeekModelPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var savedKey by remember { mutableStateOf(WalnutRuntimeController.getApiKey(context)) }
    var keyDraft by remember { mutableStateOf(savedKey) }
    var showKey by remember { mutableStateOf(false) }

    fun refreshUsageAndBalance(force: Boolean = false) {
        state.refreshTodayUsage {
            withContext(Dispatchers.IO) { WalnutAppLinkStore.readTodayUsage(context) }
        }
        state.refreshBalance(force = force)
    }

    LaunchedEffect(Unit) {
        refreshUsageAndBalance(force = true)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(
            title = s.engineApiKey,
            onBack = { state.popSubpage() },
            trailingAction = {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard)
                        .clickable { refreshUsageAndBalance(force = true) },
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
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenApiKeyLabel, color = c.textSecondary, fontSize = 12.sp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.inputPill)
                            .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WalnutTextField(
                            value = keyDraft,
                            onValueChange = { keyDraft = it },
                            placeholder = s.apiKeyPlaceholder,
                            modifier = Modifier.weight(1f),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        )
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { showKey = !showKey },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(
                                kind = if (showKey) IconKind.Eye else IconKind.EyeOff,
                                tint = c.textMuted,
                                size = 17.dp,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = s.saveAndRestartEngine,
                            color = c.accent.primary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.primary.copy(alpha = 0.14f))
                                .clickable {
                                    val trimmed = keyDraft.trim()
                                    WalnutRuntimeController.saveApiKey(context, trimmed)
                                    savedKey = trimmed
                                    keyDraft = trimmed
                                    state.restartBackendSync()
                                    state.refreshBalance(force = trimmed.isNotBlank(), explicitApiKey = trimmed)
                                    state.showToast(if (trimmed.isBlank()) s.toastApiKeyCleared else s.toastApiKeySaved)
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            ai.walnut.app.ui.components.UsageAndBalanceCards(
                usage = state.todayUsage,
                balanceState = state.balanceState,
                onTopUp = { ai.walnut.app.ui.components.openDeepSeekTopUp(context, state) },
                onSelectThreshold = { state.setLowBalanceThreshold(it) },
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun UsageBalancePage(state: WalnutUiState) {
    val context = LocalContext.current
    ai.walnut.app.ui.components.UsageAndBalanceSubpage(
        usage = state.todayUsage,
        balanceState = state.balanceState,
        onBack = { state.popSubpage() },
        onRefresh = {
            state.refreshTodayUsage {
                withContext(Dispatchers.IO) { WalnutAppLinkStore.readTodayUsage(context) }
            }
            state.refreshBalance(force = true)
        },
        onTopUp = { ai.walnut.app.ui.components.openDeepSeekTopUp(context, state) },
        onSelectThreshold = { state.setLowBalanceThreshold(it) },
    )
}

@Composable
private fun EventListeningPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(WalnutAppLinkStore.loadConfig(context)) }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var noticeAccessGranted by remember { mutableStateOf(WalnutAppLinkStore.isNotificationAccessGranted(context)) }

    fun saveAndApply(next: AppLinkConfig) {
        config = next
        WalnutAppLinkStore.saveConfig(context, next)
    }

    val smsPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val granted = results.values.all { it } || WalnutAppLinkStore.hasSmsPermission(context)
        if (granted) {
            saveAndApply(config.withListenTargets(smsEnabled = true))
        } else {
            state.showToast(s.listenToastSmsDenied)
        }
    }

    fun reloadThirdPartyApps(allowed: Set<String>) {
        scope.launch {
            loadingApps = true
            val apps = withContext(Dispatchers.IO) {
                WalnutAppLinkStore.loadInstalledApps(
                    context = context,
                    allowedPackages = allowed,
                    thirdPartyOnly = true,
                    notificationCapableOnly = true,
                )
            }
            installedApps = apps
            loadingApps = false
        }
    }

    LaunchedEffect(Unit) {
        noticeAccessGranted = WalnutAppLinkStore.isNotificationAccessGranted(context)
        reloadThirdPartyApps(config.allowedPackages)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                noticeAccessGranted = WalnutAppLinkStore.isNotificationAccessGranted(context)
                if (noticeAccessGranted && config.shouldBindNoticeListener) {
                    WalnutNoticeListenerService.syncBinding(context, true)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val filteredApps = remember(installedApps, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            installedApps
        } else {
            installedApps.filter {
                it.name.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.listenTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = s.listenPageIntro,
                color = c.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            if (!noticeAccessGranted && config.allowedPackages.isNotEmpty()) {
                TonalGroupCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = s.listenNoticeAccessTitle,
                                color = c.amber,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = s.listenNoticeAccessBody,
                                color = c.textSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                        Text(
                            text = s.listenGoGrant,
                            color = c.accent.primary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.primary.copy(alpha = 0.14f))
                                .clickable {
                                    WalnutAppLinkStore.openNotificationListenerSettings(context)
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (!loadingApps && installedApps.size > 6) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceCard)
                        .border(1.dp, c.hairline, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WalnutIcon(IconKind.Search, tint = c.textMuted, size = 16.dp)
                    WalnutTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = s.listenSearchPlaceholder,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // 统一事件监听列表：每项仅展示「名称 + Switch」
            TonalGroupCard {
                // 1. 原生事件源：短信
                ToggleRow(
                    title = s.listenSmsName,
                    checked = config.smsEnabled,
                ) { on ->
                    if (on && !WalnutAppLinkStore.hasSmsPermission(context)) {
                        smsPermLauncher.launch(
                            arrayOf(
                                Manifest.permission.RECEIVE_SMS,
                                Manifest.permission.READ_SMS,
                            ),
                        )
                    } else {
                        saveAndApply(config.withListenTargets(smsEnabled = on))
                    }
                }
                // 2. 具备通知能力的第三方已安装应用
                when {
                    loadingApps -> {
                        HairlineDivider()
                        Text(
                            text = s.listenLoadingApps,
                            color = c.textMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }

                    filteredApps.isNotEmpty() -> {
                        filteredApps.forEach { app ->
                            HairlineDivider()
                            ToggleRow(
                                title = app.name,
                                checked = app.pkg in config.allowedPackages,
                            ) { on ->
                                val nextPkgs = if (on) {
                                    config.allowedPackages + app.pkg
                                } else {
                                    config.allowedPackages - app.pkg
                                }
                                saveAndApply(config.withListenTargets(allowedPackages = nextPkgs))
                                noticeAccessGranted = WalnutAppLinkStore.isNotificationAccessGranted(context)
                            }
                        }
                    }

                    searchQuery.isNotBlank() -> {
                        HairlineDivider()
                        Text(
                            text = s.listenNoMatchingApps,
                            color = c.textMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                }
            }
        }
    }
}

private sealed interface QwenTestUiState {
    data object Idle : QwenTestUiState
    data object Testing : QwenTestUiState
    data object Success : QwenTestUiState
    data class Failure(val message: String) : QwenTestUiState
}

@Composable
private fun QwenModelPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var saved by remember { mutableStateOf(WalnutRuntimeController.getQwenConfig(context)) }
    var apiKeyDraft by remember { mutableStateOf(saved.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    val region = "beijing"
    var workspaceId by remember { mutableStateOf(saved.workspaceId) }
    var model by remember { mutableStateOf(saved.model.ifBlank { WalnutRuntimeController.QWEN_DEFAULT_MODEL }) }
    var testUi by remember { mutableStateOf<QwenTestUiState>(QwenTestUiState.Idle) }
    var savedToast by remember { mutableStateOf<String?>(null) }
    var audioSeconds by remember { mutableStateOf<Double?>(null) }
    var qwenConnection by remember { mutableStateOf(state.ambientQwenConnection) }
    var activeProvider by remember { mutableStateOf(WalnutRuntimeController.getRealtimeProvider(context)) }

    LaunchedEffect(saved) {
        runCatching { state.api.fetchAmbientStatus() }.onSuccess { st ->
            audioSeconds = st.audioSeconds
            qwenConnection = st.qwenConnection ?: qwenConnection
            st.qwenConfigured?.let { state.ambientQwenConfigured = it }
        }
    }

    fun effectiveKey(): String = apiKeyDraft.trim().ifBlank { saved.apiKey }
    fun defaultModel(): String = model.trim().ifBlank { WalnutRuntimeController.QWEN_DEFAULT_MODEL }
    fun normalizedWorkspace(): String = WalnutRuntimeController.normalizeWorkspaceId(workspaceId)

    val fieldModifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .background(c.inputPill)
        .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.qwenTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenApiKeyLabel, color = c.textSecondary, fontSize = 12.sp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.inputPill)
                            .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WalnutTextField(
                            value = apiKeyDraft,
                            onValueChange = { apiKeyDraft = it; savedToast = null },
                            placeholder = s.qwenApiKeyPlaceholder,
                            modifier = Modifier.weight(1f),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        )
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { showKey = !showKey },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(
                                kind = if (showKey) IconKind.Eye else IconKind.EyeOff,
                                tint = c.textMuted,
                                size = 17.dp,
                            )
                        }
                    }
                }
            }
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenWorkspaceLabel, color = c.textSecondary, fontSize = 12.sp)
                    WalnutTextField(
                        value = workspaceId,
                        onValueChange = { workspaceId = it; savedToast = null },
                        placeholder = s.qwenWorkspacePlaceholder,
                        modifier = fieldModifier,
                    )
                    Text(
                        text = s.qwenWorkspaceHint,
                        color = c.textMuted,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenModelLabel, color = c.textSecondary, fontSize = 12.sp)
                    WalnutTextField(
                        value = model,
                        onValueChange = { model = it; savedToast = null },
                        placeholder = WalnutRuntimeController.QWEN_DEFAULT_MODEL,
                        modifier = fieldModifier,
                    )
                    Text(text = s.qwenModelHint, color = c.textMuted, fontSize = 11.5.sp)
                }
            }
            Text(
                text = s.qwenIntroNote,
                color = c.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
            Text(
                text = if (activeProvider == "qwen") s.realtimeInUse else s.realtimeUseThis,
                color = if (activeProvider == "qwen") c.emerald else c.accent.primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (activeProvider == "qwen") c.emerald.copy(alpha = 0.14f) else c.accent.primary.copy(alpha = 0.14f))
                    .clickable {
                        if (activeProvider != "qwen") {
                            WalnutRuntimeController.setRealtimeProvider(context, "qwen")
                            activeProvider = "qwen"
                            state.restartBackendSync()
                            state.showToast(s.realtimeInUse)
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = s.saveAndRestartEngine,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary)
                        .clickable {
                            val key = effectiveKey()
                            val ws = normalizedWorkspace()
                            if (key.isBlank()) {
                                state.showToast(s.qwenNeedKey)
                            } else if (ws.isBlank()) {
                                state.showToast(s.qwenNeedWorkspace)
                            } else {
                                val next = WalnutRuntimeController.QwenConfig(
                                    apiKey = key,
                                    region = region,
                                    workspaceId = ws,
                                    model = defaultModel(),
                                )
                                WalnutRuntimeController.saveQwenConfig(context, next)
                                saved = next
                                apiKeyDraft = key
                                state.ambientQwenConfigured = true
                                state.restartBackendSync()
                                savedToast = s.qwenSaved
                                state.showToast(s.qwenSaved)
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
                Text(
                    text = s.qwenTestConnection,
                    color = c.accent.primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary.copy(alpha = 0.14f))
                        .clickable {
                            if (testUi is QwenTestUiState.Testing) return@clickable
                            val key = effectiveKey()
                            val ws = normalizedWorkspace()
                            if (key.isBlank()) {
                                state.showToast(s.qwenNeedKey)
                            } else if (ws.isBlank()) {
                                state.showToast(s.qwenNeedWorkspace)
                            } else {
                                savedToast = null
                                testUi = QwenTestUiState.Testing
                                scope.launch {
                                    var result = withContext(Dispatchers.IO) {
                                        state.api.testQwenConnection(key, region, ws, defaultModel())
                                    }
                                    var retries = 0
                                    while (!result.ok && result.code == "ENGINE_UNAVAILABLE" && retries < 12) {
                                        delay(1000)
                                        retries += 1
                                        result = withContext(Dispatchers.IO) {
                                            state.api.testQwenConnection(key, region, ws, defaultModel())
                                        }
                                    }
                                    testUi = if (result.ok) {
                                        QwenTestUiState.Success
                                    } else if (result.code == "ENGINE_UNAVAILABLE") {
                                        QwenTestUiState.Failure(s.qwenTestEngineStarting)
                                    } else {
                                        QwenTestUiState.Failure(result.error ?: result.code ?: "unknown")
                                    }
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
            when (val ui = testUi) {
                QwenTestUiState.Idle -> Unit
                QwenTestUiState.Testing -> Text(text = s.qwenTesting, color = c.textSecondary, fontSize = 12.5.sp)
                QwenTestUiState.Success -> Text(text = s.qwenTestSuccess, color = c.emerald, fontSize = 12.5.sp)
                is QwenTestUiState.Failure -> Text(
                    text = s.qwenTestFailed(ui.message),
                    color = c.amber,
                    fontSize = 12.5.sp,
                )
            }
            savedToast?.let {
                Text(text = it, color = c.emerald, fontSize = 12.5.sp)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.qwenUsageTitle)
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(text = s.qwenUsageConnection, color = c.textSecondary, fontSize = 13.sp)
                            val connected = qwenConnection == "connected"
                            Text(
                                text = if (connected) s.qwenUsageConnected else s.qwenUsageDisconnected,
                                color = if (connected) c.emerald else c.textSecondary,
                                fontSize = 13.sp,
                            )
                        }
                        HairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(text = s.qwenUsageUploaded, color = c.textSecondary, fontSize = 13.sp)
                            val secs = audioSeconds
                            Text(
                                text = if (secs != null) s.qwenUsageSeconds(String.format(Locale.ROOT, "%.1f", secs)) else "—",
                                color = c.textPrimary,
                                fontSize = 13.sp,
                            )
                        }
                        Text(
                            text = s.qwenIntroNote,
                            color = c.textMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DoubaoModelPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var saved by remember { mutableStateOf(WalnutRuntimeController.getDoubaoConfig(context)) }
    var apiKeyDraft by remember { mutableStateOf(saved.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(saved.model.ifBlank { WalnutRuntimeController.DOUBAO_DEFAULT_MODEL }) }
    var testUi by remember { mutableStateOf<QwenTestUiState>(QwenTestUiState.Idle) }
    var savedToast by remember { mutableStateOf<String?>(null) }
    var audioSeconds by remember { mutableStateOf<Double?>(null) }
    var qwenConnection by remember { mutableStateOf(state.ambientQwenConnection) }
    var activeProvider by remember { mutableStateOf(WalnutRuntimeController.getRealtimeProvider(context)) }

    LaunchedEffect(saved) {
        runCatching { state.api.fetchAmbientStatus() }.onSuccess { st ->
            audioSeconds = st.audioSeconds
            qwenConnection = st.qwenConnection ?: qwenConnection
            st.qwenConfigured?.let { state.ambientQwenConfigured = it }
        }
    }

    fun effectiveKey(): String = apiKeyDraft.trim().ifBlank { saved.apiKey }
    fun defaultModel(): String = model.trim().ifBlank { WalnutRuntimeController.DOUBAO_DEFAULT_MODEL }

    val fieldModifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .background(c.inputPill)
        .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.doubaoTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenApiKeyLabel, color = c.textSecondary, fontSize = 12.sp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.inputPill)
                            .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WalnutTextField(
                            value = apiKeyDraft,
                            onValueChange = { apiKeyDraft = it; savedToast = null },
                            placeholder = s.doubaoApiKeyPlaceholder,
                            modifier = Modifier.weight(1f),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        )
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { showKey = !showKey },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(
                                kind = if (showKey) IconKind.Eye else IconKind.EyeOff,
                                tint = c.textMuted,
                                size = 17.dp,
                            )
                        }
                    }
                }
            }
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = s.qwenModelLabel, color = c.textSecondary, fontSize = 12.sp)
                    WalnutTextField(
                        value = model,
                        onValueChange = { model = it; savedToast = null },
                        placeholder = WalnutRuntimeController.DOUBAO_DEFAULT_MODEL,
                        modifier = fieldModifier,
                    )
                    Text(text = s.doubaoModelHint, color = c.textMuted, fontSize = 11.5.sp)
                }
            }
            Text(
                text = s.doubaoIntroNote,
                color = c.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
            Text(
                text = if (activeProvider == "doubao") s.realtimeInUse else s.realtimeUseThis,
                color = if (activeProvider == "doubao") c.emerald else c.accent.primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (activeProvider == "doubao") c.emerald.copy(alpha = 0.14f) else c.accent.primary.copy(alpha = 0.14f))
                    .clickable {
                        if (activeProvider != "doubao") {
                            if (!WalnutRuntimeController.hasDoubaoConfig(context)) {
                                state.showToast(s.doubaoNeedKey)
                            } else {
                                WalnutRuntimeController.setRealtimeProvider(context, "doubao")
                                activeProvider = "doubao"
                                state.restartBackendSync()
                                state.showToast(s.realtimeInUse)
                            }
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = s.saveAndRestartEngine,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary)
                        .clickable {
                            val key = effectiveKey()
                            if (key.isBlank()) {
                                state.showToast(s.doubaoNeedKey)
                            } else {
                                val next = WalnutRuntimeController.DoubaoConfig(apiKey = key, model = defaultModel())
                                WalnutRuntimeController.saveDoubaoConfig(context, next, restartNow = false)
                                WalnutRuntimeController.setRealtimeProvider(context, "doubao", restartNow = true)
                                saved = next
                                apiKeyDraft = key
                                activeProvider = "doubao"
                                state.ambientQwenConfigured = true
                                state.restartBackendSync()
                                savedToast = s.qwenSaved
                                state.showToast(s.qwenSaved)
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
                Text(
                    text = s.qwenTestConnection,
                    color = c.accent.primary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary.copy(alpha = 0.14f))
                        .clickable {
                            if (testUi is QwenTestUiState.Testing) return@clickable
                            val key = effectiveKey()
                            if (key.isBlank()) {
                                state.showToast(s.doubaoNeedKey)
                            } else {
                                savedToast = null
                                testUi = QwenTestUiState.Testing
                                scope.launch {
                                    var result = withContext(Dispatchers.IO) {
                                        state.api.testDoubaoConnection(key, defaultModel())
                                    }
                                    var retries = 0
                                    while (!result.ok && result.code == "ENGINE_UNAVAILABLE" && retries < 12) {
                                        delay(1000)
                                        retries += 1
                                        result = withContext(Dispatchers.IO) {
                                            state.api.testDoubaoConnection(key, defaultModel())
                                        }
                                    }
                                    testUi = if (result.ok) {
                                        QwenTestUiState.Success
                                    } else if (result.code == "ENGINE_UNAVAILABLE") {
                                        QwenTestUiState.Failure(s.qwenTestEngineStarting)
                                    } else {
                                        QwenTestUiState.Failure(result.error ?: result.code ?: "unknown")
                                    }
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
            when (val ui = testUi) {
                QwenTestUiState.Idle -> Unit
                QwenTestUiState.Testing -> Text(text = s.qwenTesting, color = c.textSecondary, fontSize = 12.5.sp)
                QwenTestUiState.Success -> Text(text = s.qwenTestSuccess, color = c.emerald, fontSize = 12.5.sp)
                is QwenTestUiState.Failure -> Text(
                    text = s.qwenTestFailed(ui.message),
                    color = c.amber,
                    fontSize = 12.5.sp,
                )
            }
            savedToast?.let {
                Text(text = it, color = c.emerald, fontSize = 12.5.sp)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.qwenUsageTitle)
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(text = s.qwenUsageConnection, color = c.textSecondary, fontSize = 13.sp)
                            val connected = qwenConnection == "connected" || qwenConnection == "ready"
                            Text(
                                text = if (connected) s.qwenUsageConnected else s.qwenUsageDisconnected,
                                color = if (connected) c.emerald else c.textSecondary,
                                fontSize = 13.sp,
                            )
                        }
                        HairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(text = s.qwenUsageUploaded, color = c.textSecondary, fontSize = 13.sp)
                            val secs = audioSeconds
                            Text(
                                text = if (secs != null) s.qwenUsageSeconds(String.format(Locale.ROOT, "%.1f", secs)) else "—",
                                color = c.textPrimary,
                                fontSize = 13.sp,
                            )
                        }
                        Text(
                            text = s.qwenIntroNote,
                            color = c.textMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AmbientListeningPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(WalnutAppLinkStore.loadConfig(context)) }
    val ambientRuntimeState by WalnutAmbientAudioService.runtimeState.collectAsState()
    val modelManager = remember(context) { AmbientModelManager(context) }
    val voiceprintStore = remember(modelManager) { modelManager.voiceprintStore }
    val modelDownloadState by modelManager.downloadState.collectAsState()
    val storeRevision by VoiceprintStore.revision.collectAsState()
    var hasVoiceprint by remember { mutableStateOf(voiceprintStore.hasUserVoiceprint()) }
    var knownCount by remember { mutableStateOf(0) }
    var pendingCount by remember { mutableStateOf(0) }
    var showVoiceEnrollDialog by remember { mutableStateOf(false) }
    var showConsentDialog by remember { mutableStateOf(false) }
    var batteryUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    fun applyMode(targetEnabled: Boolean, targetMode: AmbientMode) {
        state.applyAmbientMode(context, targetEnabled, targetMode) { code, msg ->
            config = WalnutAppLinkStore.loadConfig(context)
            val text = when (code) {
                "CONSENT_REQUIRED" -> s.ambientTacticalNeedsConsent
                "QWEN_KEY_MISSING", "QWEN_WORKSPACE_ID_MISSING", "QWEN_NOT_CONFIGURED", "QWEN_DISABLED" -> s.ambientTacticalNeedsQwen
                "DOUBAO_KEY_MISSING" -> s.ambientTacticalNeedsDoubao
                "LOCAL_MODEL_NOT_READY" -> s.ambientTacticalNeedsModel
                else -> s.ambientEnableFailed(msg.ifBlank { code })
            }
            state.showToast(text)
            if (code.startsWith("QWEN")) state.openSubpage(Subpage.QwenModel)
            if (code.startsWith("DOUBAO")) state.openSubpage(Subpage.DoubaoModel)
        }
    }

    fun requestTactical() {
        if (!state.ambientConsentGranted) {
            showConsentDialog = true
            return
        }
        if (!WalnutRuntimeController.hasActiveRealtimeConfig(context)) {
            val provider = WalnutRuntimeController.getRealtimeProvider(context)
            state.showToast(if (provider == "doubao") s.ambientTacticalNeedsDoubao else s.ambientTacticalNeedsQwen)
            state.openSubpage(if (provider == "doubao") Subpage.DoubaoModel else Subpage.QwenModel)
            return
        }
        val modelReady = runCatching {
            modelManager.isVadModelReady() && modelManager.isSpeakerModelReady() && modelManager.isAsrModelReady()
        }.getOrDefault(false)
        if (!modelReady) {
            state.showToast(s.ambientTacticalNeedsModel)
            return
        }
        applyMode(true, AmbientMode.Tactical)
    }

    fun saveAndApply(next: AppLinkConfig) {
        config = next
        if (next.ambientListeningEnabled) {
            if (state.ambientMode == AmbientMode.Tactical) requestTactical() else applyMode(true, AmbientMode.Passive)
        } else {
            applyMode(false, AmbientMode.Passive)
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || WalnutAppLinkStore.hasAudioPermission(context)) {
            saveAndApply(config.withListenTargets(ambientListeningEnabled = true))
        } else {
            state.showToast(s.listenToastMicDenied)
        }
    }

    LaunchedEffect(Unit) {
        if (modelManager.hasBundledModels() &&
            (!modelManager.isVadModelReady() || !modelManager.isSpeakerModelReady() || !modelManager.isAsrModelReady())
        ) {
            modelManager.ensureBundledModelsReady()
        }
        batteryUnrestricted = isIgnoringBatteryOptimizations(context)
    }

    LaunchedEffect(storeRevision) {
        val (u, k, p) = withContext(Dispatchers.IO) {
            Triple(
                voiceprintStore.hasUserVoiceprint(),
                voiceprintStore.listKnown().size,
                voiceprintStore.listPending().size,
            )
        }
        hasVoiceprint = u
        knownCount = k
        pendingCount = p
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.ambientTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TonalGroupCard {
                ToggleRow(
                    title = s.listenAmbientName,
                    subtitle = if (config.ambientListeningEnabled) s.ambientRuntimeStateLabel(ambientRuntimeState) else null,
                    checked = config.ambientListeningEnabled,
                ) { on ->
                    if (on && !WalnutAppLinkStore.hasAudioPermission(context)) {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        saveAndApply(config.withListenTargets(ambientListeningEnabled = on))
                    }
                }
                if (config.ambientListeningEnabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = s.ambientModeLabel,
                                    color = c.textSecondary,
                                    fontSize = 12.5.sp,
                                )
                                if (state.ambientBucketCount > 0) {
                                    Text(
                                        text = s.ambientBucketHint(state.ambientBucketCount),
                                        color = c.textMuted,
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(c.background)
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                listOf(
                                    AmbientMode.Passive to s.ambientModePassive,
                                    AmbientMode.Tactical to s.ambientModeActive,
                                ).forEach { (mode, label) ->
                                    val selected = state.ambientMode == mode
                                    Text(
                                        text = label,
                                        color = if (selected) Color.White else c.textSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (selected) c.accent.primary else Color.Transparent)
                                            .clickable {
                                                if (!selected) {
                                                    if (mode == AmbientMode.Tactical) {
                                                        requestTactical()
                                                    } else {
                                                        applyMode(true, mode)
                                                        state.showToast(s.ambientModeSwitched(label))
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                        if (state.ambientEnabled && state.ambientMode == AmbientMode.Tactical) {
                            val qwenConnected = state.ambientQwenConnection == "connected" || state.ambientQwenConnection == "ready"
                            val statusText = when {
                                qwenConnected -> s.socialConnected
                                state.ambientQwenConnection == "connecting" -> s.socialConnecting
                                state.ambientQwenConnection == "reconnecting" -> s.socialReconnecting
                                else -> s.socialDegraded
                            }
                            Text(
                                text = if (state.ambientDegradedReason.isNotBlank()) "$statusText · ${state.ambientDegradedReason}" else statusText,
                                color = if (qwenConnected) c.emerald else c.amber,
                                fontSize = 12.sp,
                            )
                        }
                        when (val dl = modelDownloadState) {
                            is ModelDownloadState.Downloading -> {
                                val progressText = if (dl.currentFile.startsWith("正在")) {
                                    "${dl.currentFile}（${dl.percent}%）"
                                } else {
                                    s.ambientModelPreparing(dl.currentFile, dl.percent)
                                }
                                Text(
                                    text = progressText,
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                                LinearProgressIndicator(
                                    progress = { (dl.percent / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp)),
                                    color = c.accent.primary,
                                    trackColor = c.background,
                                )
                            }
                            is ModelDownloadState.NotDownloaded, is ModelDownloadState.Error -> {
                                if (dl is ModelDownloadState.Error) {
                                    Text(text = dl.message, color = c.accent.primary, fontSize = 12.sp)
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = s.ambientModelDownloadWifi,
                                        color = c.accent.primary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.clickable {
                                            scope.launch {
                                                val ok = modelManager.downloadDefaultModels(allowMetered = false)
                                                if (ok) {
                                                    WalnutAmbientAudioService.syncWithConfig(context, config)
                                                    if (!modelManager.hasUserVoiceprint()) {
                                                        showVoiceEnrollDialog = true
                                                    }
                                                }
                                            }
                                        },
                                    )
                                    if (dl is ModelDownloadState.Error) {
                                        Text(
                                            text = s.ambientModelDownloadCellular,
                                            color = c.textSecondary,
                                            fontSize = 12.sp,
                                            modifier = Modifier.clickable {
                                                scope.launch {
                                                    val ok = modelManager.downloadDefaultModels(allowMetered = true)
                                                    if (ok) {
                                                        WalnutAmbientAudioService.syncWithConfig(context, config)
                                                        if (!modelManager.hasUserVoiceprint()) {
                                                            showVoiceEnrollDialog = true
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            is ModelDownloadState.Ready -> Unit
                        }
                    }
                }
                if (showVoiceEnrollDialog) {
                    VoiceEnrollmentDialog(
                        modelManager = modelManager,
                        onCompleted = {
                            showVoiceEnrollDialog = false
                            hasVoiceprint = true
                            WalnutAmbientAudioService.notifyVoiceprintUpdated(context)
                            state.showToast(s.toastVoiceprintSaved)
                        },
                        onDismiss = { showVoiceEnrollDialog = false },
                    )
                }
            }

            // 云端音频授权管理
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = s.ambientConsentManage, color = c.textPrimary, fontSize = 14.sp)
                            Text(
                                text = if (state.ambientConsentGranted) s.ambientConsentGranted else s.ambientConsentNotGranted,
                                color = if (state.ambientConsentGranted) c.textSecondary else c.amber,
                                fontSize = 12.sp,
                            )
                        }
                        Text(
                            text = if (state.ambientConsentGranted) s.ambientConsentRevoke else s.ambientGoGrant,
                            color = if (state.ambientConsentGranted) c.accent.primary else c.amber,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (state.ambientConsentGranted) {
                                        state.recordQwenAudioConsent(context, false)
                                        config = WalnutAppLinkStore.loadConfig(context)
                                        state.showToast(s.consentRevoked)
                                    } else {
                                        showConsentDialog = true
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            // 后台防中断保障（开启旁听且语音模型就绪后展示，未设置时明确告知原因并给醒目按钮）
            if (config.ambientListeningEnabled && modelDownloadState is ModelDownloadState.Ready) {
                if (batteryUnrestricted) {
                    TonalGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = s.ambientBatteryStatusLabel,
                                color = c.textSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = s.ambientBatteryReady,
                                color = c.emerald,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(c.surfaceCard)
                            .border(1.dp, c.amber.copy(alpha = 0.6f), RoundedCornerShape(22.dp))
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = s.ambientBatteryTitle,
                            color = c.amber,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = s.ambientBatteryDesc,
                            color = c.textSecondary,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                        Text(
                            text = s.ambientBatteryAction,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.accent.primary)
                                .clickable {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }.onFailure {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                        )
                    }
                }
            }

            // 声纹管理直接内嵌在「听你所听」页面中（主用户声纹已迁移至「语音唤醒与声纹」页）
            Spacer(Modifier.height(4.dp))
            VoiceprintManagementSection(
                state = state,
                sharedModelManager = modelManager,
                showPrimaryUserCard = false,
            )
        }
    }

    if (showConsentDialog) {
        AlertDialog(
            onDismissRequest = { showConsentDialog = false },
            title = { Text(text = s.consentTitle) },
            text = { Text(text = s.consentBody) },
            confirmButton = {
                TextButton(onClick = {
                    showConsentDialog = false
                    state.recordQwenAudioConsent(context, true)
                    requestTactical()
                }) {
                    Text(text = s.consentAgree)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConsentDialog = false }) {
                    Text(text = s.consentDecline)
                }
            },
        )
    }
}

@Composable
private fun CrossAppPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var readiness by remember { mutableStateOf(CrossAppReadiness()) }

    fun refreshReadiness() {
        scope.launch {
            val fresh = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            readiness = fresh
            state.phoneControlReady = fresh.isReady
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            val fresh = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            readiness = fresh
            state.phoneControlReady = fresh.isReady
            delay(2500L)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshReadiness()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(
            title = s.crossAppTitle,
            onBack = { state.popSubpage() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1 个总开关
            TonalGroupCard {
                ToggleRow(
                    title = s.crossAppToggleTitle,
                    subtitle = s.crossAppToggleDesc,
                    checked = state.crossAppEnabled,
                ) { on ->
                    state.updateCrossAppEnabled(context, on)
                    refreshReadiness()
                }
            }

            // 开启时：已就绪展示清爽状态；未就绪展示 1 张简洁引导卡跳转开启系统无障碍
            if (state.crossAppEnabled) {
                if (readiness.isReady) {
                    TonalGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = s.crossAppSystemAuthLabel,
                                color = c.textSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = s.crossAppSystemReady,
                                color = c.emerald,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(c.surfaceCard)
                            .border(1.dp, c.amber.copy(alpha = 0.6f), RoundedCornerShape(22.dp))
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = s.crossAppNeedAuthTitle,
                            color = c.amber,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = s.crossAppNeedAuthBody,
                            color = c.textSecondary,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                        Text(
                            text = s.crossAppNeedAuthBtn,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.accent.primary)
                                .clickable {
                                    val opened = openSystemSettingsIntent(
                                        context,
                                        Settings.ACTION_ACCESSIBILITY_SETTINGS,
                                        Settings.ACTION_SETTINGS,
                                    )
                                    if (!opened) state.showToast(s.crossAppOpenA11yFailed)
                                }
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                        )
                    }
                }
            }

            // 安全底线说明（不可关闭）
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = s.crossAppSafetyTitle,
                        color = c.textPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = s.crossAppSafetyRule1,
                        color = c.textSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                    )
                    Text(
                        text = s.crossAppSafetyRule2,
                        color = c.textSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemindersPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var overview by remember { mutableStateOf(WalnutNotifications.readOverview(context)) }
    val quietHours = state.scheduledQuietHours

    fun refreshOverview() {
        overview = WalnutNotifications.readOverview(context)
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            state.showToast(s.toastNotifPermissionDenied)
            WalnutNotifications.openAppNotificationSettings(context)
        }
        refreshOverview()
    }

    LaunchedEffect(s) {
        WalnutNotifications.ensureChannels(context, s)
        refreshOverview()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshOverview()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val masterOn = state.remindersEnabled && overview.appAllowed

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.remindersTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            TonalGroupCard {
                ToggleRow(
                    title = s.remindersMasterTitle,
                    subtitle = s.remindersMasterDesc,
                    checked = masterOn,
                ) { on ->
                    state.updateRemindersEnabled(context, on)
                    if (on && !overview.appAllowed) {
                        if (WalnutNotifications.needsRuntimePermission(context)) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else if (!WalnutNotifications.openAppNotificationSettings(context)) {
                            state.showToast(s.toastNotifSettingsUnavailable)
                        }
                    }
                    refreshOverview()
                }
            }

            TonalGroupCard(modifier = Modifier.alpha(if (masterOn) 1f else 0.5f)) {
                ToggleRow(
                    title = s.remindersNightQuietTitle,
                    subtitle = s.remindersNightQuietDesc,
                    checked = masterOn && quietHours.enabled,
                ) { enabled ->
                    if (masterOn) {
                        state.updateScheduledQuietHours(
                            context,
                            ScheduledQuietHours(
                                enabled = enabled,
                                start = LocalTime.of(23, 0),
                                end = LocalTime.of(7, 0),
                            ),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 首次打开「快速启用」3 步向导：
 * 1. 允许发送通知 -> 2. 开启监听能力 -> 3. 开启跨应用操作
 * 每步支持一键跳转系统授权并切回自动刷新，也支持随时跳过进入主界面，完成后持久化标记不重复打扰。
 */
@Composable
fun QuickSetupOnboardingOverlay(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var notifyReady by remember { mutableStateOf(WalnutNotifications.readOverview(context).appAllowed) }
    var locationReady by remember { mutableStateOf(WalnutAppLinkStore.hasLocationPermission(context)) }
    var smsReady by remember { mutableStateOf(WalnutAppLinkStore.hasSmsPermission(context)) }
    var listenReady by remember { mutableStateOf(WalnutAppLinkStore.isNotificationAccessGranted(context)) }
    var crossAppReady by remember { mutableStateOf(false) }
    var backgroundReady by remember { mutableStateOf(false) }
    var codeDraft by remember { mutableStateOf("") }
    var portDraft by remember { mutableStateOf("") }
    var codeError by remember { mutableStateOf(false) }
    var onboardingStep by remember { mutableStateOf(0) }
    val setupState by WalnutPhoneSetupManager.state.collectAsState()

    if (onboardingStep == 1) {
        WakeWordOnboardingStep(
            state = state,
            onBack = { onboardingStep = 0 },
            onFinish = { state.completeOnboarding(context) },
        )
        return
    }

    fun refreshAll() {
        notifyReady = WalnutNotifications.readOverview(context).appAllowed
        locationReady = WalnutAppLinkStore.hasLocationPermission(context)
        smsReady = WalnutAppLinkStore.hasSmsPermission(context)
        listenReady = WalnutAppLinkStore.isNotificationAccessGranted(context)
        if (listenReady) {
            WalnutNoticeListenerService.syncBinding(context, true)
        }
        scope.launch {
            val snap = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            crossAppReady = snap.isReady
            backgroundReady = snap.bgReady
            state.phoneControlReady = snap.isReady
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            state.updateRemindersEnabled(context, true)
        } else {
            state.showToast(s.toastNotifPermissionDenied)
            WalnutNotifications.openAppNotificationSettings(context)
        }
        refreshAll()
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val granted = results.values.any { it } || WalnutAppLinkStore.hasLocationPermission(context)
        if (!granted) {
            state.showToast(s.onboardLocationDenied)
            openSystemSettingsIntent(
                context,
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.provider.Settings.ACTION_SETTINGS,
            )
        }
        refreshAll()
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val granted = results.values.all { it } || WalnutAppLinkStore.hasSmsPermission(context)
        if (granted) {
            val current = WalnutAppLinkStore.loadConfig(context)
            WalnutAppLinkStore.saveConfig(context, current.withListenTargets(smsEnabled = true))
        } else {
            state.showToast(s.listenToastSmsDenied)
        }
        refreshAll()
    }

    LaunchedEffect(Unit) {
        WalnutNotifications.ensureChannels(context, s)
        refreshAll()
    }

    LaunchedEffect(setupState.phase) {
        if (setupState.phase == WalnutPhoneSetupManager.Phase.Ready) {
            backgroundReady = true
            refreshAll()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val doneCount = (if (notifyReady) 1 else 0) +
        (if (locationReady) 1 else 0) +
        (if (smsReady) 1 else 0) +
        (if (listenReady) 1 else 0) +
        (if (crossAppReady) 1 else 0) +
        (if (backgroundReady) 1 else 0)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = s.onboardTitle,
                color = c.textPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = s.onboardSubtitle,
                color = c.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard),
                ) {
                    if (doneCount > 0) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(doneCount / 6f)
                                .height(6.dp)
                                .clip(CircleShape)
                                .background(c.accent.primary),
                        )
                    }
                }
                Text(
                    text = "$doneCount/6",
                    color = c.textMuted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        OnboardingStepCard(
            stepNum = "1",
            title = s.onboardStep1Title,
            desc = s.onboardStep1Desc,
            done = notifyReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                state.updateRemindersEnabled(context, true)
                if (WalnutNotifications.needsRuntimePermission(context)) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else if (!WalnutNotifications.openAppNotificationSettings(context)) {
                    state.showToast(s.toastNotifSettingsUnavailable)
                }
            },
        )

        OnboardingStepCard(
            stepNum = "2",
            title = s.onboardStepLocationTitle,
            desc = s.onboardStepLocationDesc,
            done = locationReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                if (!WalnutAppLinkStore.hasLocationPermission(context)) {
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                    )
                } else {
                    refreshAll()
                }
            },
        )

        OnboardingStepCard(
            stepNum = "3",
            title = s.onboardStep2Title,
            desc = s.onboardStep2Desc,
            done = smsReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                if (!WalnutAppLinkStore.hasSmsPermission(context)) {
                    smsPermissionLauncher.launch(
                        arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS),
                    )
                } else {
                    val current = WalnutAppLinkStore.loadConfig(context)
                    WalnutAppLinkStore.saveConfig(context, current.withListenTargets(smsEnabled = true))
                    refreshAll()
                }
            },
        )

        OnboardingStepCard(
            stepNum = "4",
            title = s.onboardStep3Title,
            desc = s.onboardStep3Desc,
            done = listenReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                if (!WalnutAppLinkStore.isNotificationAccessGranted(context)) {
                    if (!WalnutAppLinkStore.openNotificationListenerSettings(context)) {
                        state.showToast(s.toastNotifSettingsUnavailable)
                    }
                }
            },
        )

        OnboardingStepCard(
            stepNum = "5",
            title = s.onboardStep4Title,
            desc = s.onboardStep4Desc,
            done = crossAppReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                state.updateCrossAppEnabled(context, true)
                val opened = openSystemSettingsIntent(
                    context,
                    Settings.ACTION_ACCESSIBILITY_SETTINGS,
                    Settings.ACTION_SETTINGS,
                )
                if (!opened) state.showToast(s.crossAppOpenA11yFailed)
            },
        )

        val pairBusy = setupState.phase == WalnutPhoneSetupManager.Phase.Preparing ||
            setupState.phase == WalnutPhoneSetupManager.Phase.AwaitingConfirm ||
            setupState.phase == WalnutPhoneSetupManager.Phase.WaitingForWindow ||
            setupState.phase == WalnutPhoneSetupManager.Phase.Pairing ||
            setupState.phase == WalnutPhoneSetupManager.Phase.Connecting
        val pairStatus = when (setupState.phase) {
            WalnutPhoneSetupManager.Phase.Preparing -> s.onboardPairPreparing
            WalnutPhoneSetupManager.Phase.AwaitingConfirm -> s.onboardPairConfirm
            WalnutPhoneSetupManager.Phase.WaitingForWindow -> s.onboardPairWaiting
            WalnutPhoneSetupManager.Phase.Pairing -> s.onboardPairPairing
            WalnutPhoneSetupManager.Phase.Connecting -> s.onboardPairConnecting
            WalnutPhoneSetupManager.Phase.Manual -> when (setupState.failure) {
                WalnutPhoneSetupManager.Failure.PairingFailed -> s.onboardPairFailPairing
                WalnutPhoneSetupManager.Failure.ConnectFailed -> s.onboardPairFailConnect
                else -> s.onboardPairManual
            }
            WalnutPhoneSetupManager.Phase.Failed -> when (setupState.failure) {
                WalnutPhoneSetupManager.Failure.A11yMissing -> s.onboardPairFailA11y
                WalnutPhoneSetupManager.Failure.AndroidTooOld -> s.onboardPairFailOld
                WalnutPhoneSetupManager.Failure.SettingsUnavailable -> s.onboardPairFailSettings
                else -> s.onboardPairFailPairing
            }
            else -> null
        }

        OnboardingStepCard(
            stepNum = "6",
            title = s.onboardStep5Title,
            desc = s.onboardStep5Desc,
            done = backgroundReady,
            enableLabel = if (WalnutPhoneSetupManager.isPaired(context)) s.onboardStep5Repair else s.onboardStep5Action,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                if (!pairBusy && !backgroundReady) {
                    codeError = false
                    codeDraft = ""
                    portDraft = ""
                    WalnutPhoneSetupManager.startPairing(context)
                }
            },
        )

        if (!backgroundReady && pairStatus != null) {
            Text(
                text = pairStatus,
                color = c.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }

        if (!backgroundReady && setupState.phase == WalnutPhoneSetupManager.Phase.Manual) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(c.surfaceCard)
                    .border(1.dp, c.hairline, RoundedCornerShape(18.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WalnutTextField(
                    value = codeDraft,
                    onValueChange = { codeDraft = it.filter { ch -> ch.isDigit() }.take(6); codeError = false },
                    placeholder = s.onboardPairCodeHint,
                )
                WalnutTextField(
                    value = portDraft,
                    onValueChange = { portDraft = it.filter { ch -> ch.isDigit() }.take(5); codeError = false },
                    placeholder = s.onboardPairPortHint,
                )
                if (codeError) {
                    Text(s.onboardPairInvalid, color = c.amber, fontSize = 12.sp)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.accent.primary)
                        .clickable {
                            if (codeDraft.isBlank()) {
                                codeError = true
                            } else {
                                codeError = false
                                WalnutPhoneSetupManager.submitCode(context, codeDraft, portDraft) { codeError = true }
                            }
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = s.onboardPairSubmit,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        val allDone = doneCount == 6
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(if (allDone) c.accent.primary else c.surfaceCard)
                .then(
                    if (allDone) Modifier
                    else Modifier.border(1.dp, c.hairlineStrong, RoundedCornerShape(18.dp)),
                )
                .clickable {
                    if (notifyReady) state.updateRemindersEnabled(context, true)
                    if (crossAppReady) state.updateCrossAppEnabled(context, true)
                    onboardingStep = 1
                }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (allDone) "下一步：设置呼唤词与声纹" else "下一步：设置呼唤词与声纹",
                color = if (allDone) Color.White else c.textPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (notifyReady) state.updateRemindersEnabled(context, true)
                    if (crossAppReady) state.updateCrossAppEnabled(context, true)
                    state.completeOnboarding(context)
                }
                .padding(vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = s.onboardSkipEnter,
                color = c.textSecondary,
                fontSize = 13.sp,
            )
        }
    }
}

/**
 * 二次进入时的无障碍授权引导：
 * 首次「快速启用」完成后，应用更新/重装会丢失系统无障碍授权。
 * 只要「允许操作手机」处于开启状态且系统里未启用无障碍服务，就显示这一项授权提示。
 * 授权后返回自动消失；本次也可跳过进入应用。
 */
@Composable
fun PhoneControlReauthOverlay(state: WalnutUiState, onSkip: () -> Unit) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var granted by remember { mutableStateOf(PhoneA11yService.isEnabled(context)) }

    fun refresh() {
        granted = PhoneA11yService.isEnabled(context)
        state.phoneControlReady = PhoneA11yService.isConnected()
    }

    LaunchedEffect(Unit) { refresh() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (granted) return

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = s.crossAppToggleTitle,
                color = c.textPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = s.phoneReauthHint,
                color = c.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }

        OnboardingStepCard(
            stepNum = "5",
            title = s.onboardStep4Title,
            desc = s.crossAppNeedAuthBody,
            done = false,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                val opened = openSystemSettingsIntent(
                    context,
                    Settings.ACTION_ACCESSIBILITY_SETTINGS,
                    Settings.ACTION_SETTINGS,
                )
                if (!opened) state.showToast(s.crossAppOpenA11yFailed)
            },
        )

        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(c.surfaceCard)
                .border(1.dp, c.hairlineStrong, RoundedCornerShape(18.dp))
                .clickable { onSkip() }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = s.onboardSkipEnter,
                color = c.textPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun OnboardingStepCard(
    stepNum: String,
    title: String,
    desc: String,
    done: Boolean,
    enableLabel: String,
    enabledLabel: String,
    autoHint: String,
    onEnable: () -> Unit,
) {
    val c = LocalWalnutColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(c.surfaceCard)
            .border(
                width = 1.dp,
                color = if (done) c.emerald.copy(alpha = 0.65f) else c.hairline,
                shape = RoundedCornerShape(20.dp),
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (done) c.emerald else c.surfaceElevated)
                    .then(
                        if (done) Modifier else Modifier.border(1.dp, c.hairlineStrong, CircleShape),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (done) "✓" else stepNum,
                    color = if (done) Color.White else c.textPrimary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = title,
                color = c.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = desc,
            color = c.textSecondary,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            modifier = Modifier.padding(start = 32.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 32.dp, top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (done) {
                Text(
                    text = enabledLabel,
                    color = c.emerald,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                Text(
                    text = enableLabel,
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.primary)
                        .clickable { onEnable() }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
                Text(
                    text = autoHint,
                    color = c.textMuted,
                    fontSize = 11.5.sp,
                )
            }
        }
    }
}

@Composable
private fun AppearancePage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val langs = listOf(
        AppLanguage.System,
        AppLanguage.SimplifiedChinese,
        AppLanguage.TraditionalChinese,
        AppLanguage.English,
    )
    val themeModes = listOf(ThemeMode.System, ThemeMode.Dark, ThemeMode.Light)

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.appearanceTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionLanguage)
                TonalGroupCard {
                    langs.forEachIndexed { idx, lang ->
                        val label = s.languageLabel(lang)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    state.updateLanguage(context, lang)
                                    val nextStrings = ai.walnut.app.i18n.WalnutStrings.forLanguage(
                                        AppLanguage.resolved(context, lang),
                                    )
                                    state.showToast(nextStrings.toastLangSet(nextStrings.languageLabel(lang)))
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, color = c.textPrimary, fontSize = 15.sp)
                            if (state.selectedLanguage == lang) {
                                WalnutIcon(IconKind.Check, tint = c.accent.primary, size = 16.dp)
                            }
                        }
                        if (idx < langs.lastIndex) HairlineDivider()
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(s.sectionThemeMode)
                val labels = themeModes.map { s.themeModeLabel(it) }
                SegmentedRow(
                    options = labels,
                    selected = s.themeModeLabel(state.selectedThemeMode),
                    onSelect = { pickedLabel ->
                        val idx = labels.indexOf(pickedLabel).coerceAtLeast(0)
                        val mode = themeModes[idx]
                        state.updateThemeMode(context, mode)
                        state.showToast(s.toastThemeSet(pickedLabel))
                    },
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(s.sectionAccent)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(c.surfaceCard)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    AccentOption.entries.forEach { opt ->
                        val picked = state.selectedAccent == opt
                        val label = s.accentLabel(opt)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.clickable {
                                state.updateAccent(context, opt)
                                state.showToast(s.toastAccentSet(label))
                            },
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (picked) Modifier.border(2.dp, c.textPrimary, CircleShape).padding(3.dp)
                                        else Modifier.padding(2.dp),
                                    )
                                    .clip(CircleShape)
                                    .background(opt.primary),
                            )
                            Text(
                                text = label,
                                color = if (picked) c.textPrimary else c.textSecondary,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun readBackupBytesChecked(
    context: Context,
    uri: Uri,
    cannotReadMessage: String,
    tooLargeMessage: (Long) -> String,
    maxBytes: Long = WalnutBackupEngine.MAX_BACKUP_BYTES,
): ByteArray {
    val maxMb = maxBytes / (1024L * 1024L)
    val declaredLength = runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
    }.getOrNull() ?: -1L
    if (declaredLength > maxBytes) {
        throw BackupException(tooLargeMessage(maxMb))
    }
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IOException(cannotReadMessage)
    return input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw BackupException(tooLargeMessage(maxMb))
            }
            out.write(buf, 0, read)
        }
        out.toByteArray()
    }
}

@Composable
private fun BackupPage(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportEngine = remember(context) {
        WalnutBackupEngine.create(
            context = context,
            beforeDataAccess = { WalnutRuntimeController.stopAndWait(context) },
        )
    }
    val importEngine = remember(context) {
        WalnutBackupEngine.create(
            context = context,
            beforeDataAccess = { WalnutRuntimeController.stopAndWait(context) },
            afterDataAccess = {},
        )
    }

    var busyLabel by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingManifest by remember { mutableStateOf<WalnutBackupManifest?>(null) }

    suspend fun performImport(uri: Uri, replace: Boolean) {
        try {
            val manifest = withContext(Dispatchers.IO) {
                val bytes = readBackupBytesChecked(context, uri, s.backupCannotReadFile, s.backupFileTooLarge)
                importEngine.import(ByteArrayInputStream(bytes), replace = replace)
            }
            val msg = s.backupRestoredCount(manifest.entries.size)
            statusText = msg
            statusIsError = false
            state.showToast(msg)
            delay(600L)
            WalnutBackupEngine.restartAppProcess(context)
        } catch (e: BackupException) {
            runCatching { WalnutRuntimeController.start(context) }
            val msg = e.message ?: s.backupRestoreFailed
            statusText = msg
            statusIsError = true
            state.showToast(msg)
        } catch (e: Exception) {
            runCatching { WalnutRuntimeController.start(context) }
            val msg = e.message?.takeIf { it.isNotBlank() } ?: s.backupRestoreFailed
            statusText = msg
            statusIsError = true
            state.showToast(msg)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyLabel = s.backupBusyExporting
            statusText = null
            statusIsError = false
            try {
                val manifest = withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        exportEngine.export(out)
                    } ?: throw IOException(s.backupCannotWriteFile)
                }
                val msg = s.backupExportedCount(manifest.entries.size)
                statusText = msg
                statusIsError = false
                state.showToast(msg)
            } catch (e: Exception) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                val msg = e.message?.takeIf { it.isNotBlank() } ?: s.backupExportFailed
                statusText = msg
                statusIsError = true
                state.showToast(msg)
            } finally {
                busyLabel = null
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyLabel = s.backupBusyRestoring
            statusText = null
            statusIsError = false
            try {
                val (manifest, hasExisting) = withContext(Dispatchers.IO) {
                    val bytes = readBackupBytesChecked(context, uri, s.backupCannotReadFile, s.backupFileTooLarge)
                    importEngine.inspect(ByteArrayInputStream(bytes)) to importEngine.hasExistingData()
                }
                if (hasExisting) {
                    pendingImportUri = uri
                    pendingManifest = manifest
                } else {
                    performImport(uri, replace = false)
                }
            } catch (e: BackupException) {
                val msg = e.message ?: s.backupRestoreFailed
                statusText = msg
                statusIsError = true
                state.showToast(msg)
            } catch (e: Exception) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: s.backupRestoreFailed
                statusText = msg
                statusIsError = true
                state.showToast(msg)
            } finally {
                busyLabel = null
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(
            title = s.backupTitle,
            trailingText = busyLabel,
            onBack = { state.popSubpage() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(c.surfaceCard)
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Top,
            ) {
                WalnutIcon(IconKind.Shield, tint = c.amber, size = 20.dp)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.backupUnencryptedTitle, color = c.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = s.backupUnencryptedBody,
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(s.sectionActions)
                TonalGroupCard {
                    NavRow(IconKind.Download, s.backupExportZip, null) {
                        if (busyLabel == null) {
                            val fileName = "walnut-backup-${BuildConfig.VERSION_NAME}-${LocalDate.now()}.zip"
                            exportLauncher.launch(fileName)
                        }
                    }
                    HairlineDivider()
                    NavRow(IconKind.Refresh, s.backupRestoreZip, null) {
                        if (busyLabel == null) {
                            importLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                        }
                    }
                }
            }

            if (statusText != null) {
                Text(
                    text = statusText!!,
                    color = if (statusIsError) c.danger else c.emerald,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }

            Text(
                text = s.backupRestartNote,
                color = c.textMuted,
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
    }

    val confirmManifest = pendingManifest
    if (confirmManifest != null) {
        AlertDialog(
            onDismissRequest = {
                pendingManifest = null
                pendingImportUri = null
            },
            containerColor = c.surfaceCard,
            titleContentColor = c.textPrimary,
            textContentColor = c.textSecondary,
            title = { Text(s.backupConfirmTitle) },
            text = { Text(s.backupConfirmBody(confirmManifest.entries.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val uri = pendingImportUri
                        pendingManifest = null
                        pendingImportUri = null
                        if (uri != null) {
                            scope.launch {
                                busyLabel = s.backupBusyRestoring
                                try {
                                    performImport(uri, replace = true)
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                ) {
                    Text(s.backupReplaceAction, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingManifest = null
                        pendingImportUri = null
                    },
                ) {
                    Text(s.cancel, color = c.textSecondary)
                }
            },
        )
    }
}

@Composable
private fun NavRow(
    icon: IconKind?,
    title: String,
    value: String?,
    valueColor: Color? = null,
    forceStack: Boolean = false,
    onClick: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val stackValueBelow = value != null && (
        forceStack || value.length > 14 || (title.length + value.length) > 24
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            WalnutIcon(icon, tint = c.textPrimary, size = 17.dp)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = c.textPrimary,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (stackValueBelow && value != null) {
                Text(
                    text = value,
                    color = valueColor ?: c.textSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!stackValueBelow && value != null) {
                Text(
                    text = value,
                    color = valueColor ?: c.textSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            WalnutIcon(IconKind.ChevronRight, tint = c.textMuted, size = 16.dp)
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = LocalWalnutColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = c.textPrimary, fontSize = 15.sp)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, color = c.textMuted, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
        DotToggle(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SegmentedRow(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val c = LocalWalnutColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(c.surfaceCard)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { opt ->
            val active = opt == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(15.dp))
                    .background(if (active) c.surfaceElevated else Color.Transparent)
                    .clickable { onSelect(opt) }
                    .padding(horizontal = 6.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt,
                    color = if (active) c.textPrimary else c.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
