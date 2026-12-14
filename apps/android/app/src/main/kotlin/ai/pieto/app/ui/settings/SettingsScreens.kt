package ai.pieto.app.ui.settings

import ai.pieto.app.BuildConfig
import ai.pieto.app.i18n.AppLanguage
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.phone.PietoPhoneEnv
import ai.pieto.app.phone.a11y.PhoneA11yService
import ai.pieto.app.phone.background.BackgroundControl
import ai.pieto.app.runtime.PietoRuntimeController
import ai.pieto.app.settings.BackupException
import ai.pieto.app.settings.InstalledAppEntry
import ai.pieto.app.settings.PietoAppLinkStore
import ai.pieto.app.settings.PietoBackupEngine
import ai.pieto.app.settings.PietoBackupManifest
import ai.pieto.app.settings.PietoNoticeListenerService
import ai.pieto.app.settings.PietoNotifications
import ai.pieto.app.settings.ScheduledQuietHours
import ai.pieto.app.settings.ThemeMode
import ai.pieto.app.ui.components.DotToggle
import ai.pieto.app.ui.components.HairlineDivider
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.components.SectionLabel
import ai.pieto.app.ui.components.SubpageTopBar
import ai.pieto.app.ui.components.TonalGroupCard
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.model.Subpage
import ai.pieto.app.ui.theme.AccentOption
import ai.pieto.app.ui.theme.LocalPietoColors
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime

@Composable
fun SubpageHost(
    page: Subpage,
    state: PietoUiState,
) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .navigationBarsPadding(),
    ) {
        when (page) {
            Subpage.Settings -> SettingsCenterPage(state)
            Subpage.Listen -> ListenCapabilityPage(state)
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
    val isReady: Boolean
        get() = a11yConnected || a11yEnabled || bgReady
}

private fun resolveBackgroundControl(context: Context): BackgroundControl? {
    val envBg = PietoPhoneEnv.peek()?.background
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

@Composable
private fun SettingsCenterPage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val appLinkCfg = state.appLinkConfig
    var editingKey by remember { mutableStateOf(false) }
    var keyDraft by remember { mutableStateOf(PietoRuntimeController.getApiKey(context)) }
    val savedKey = remember(editingKey, state.serverMode) { PietoRuntimeController.getApiKey(context) }
    var notifOverview by remember { mutableStateOf(PietoNotifications.readOverview(context)) }

    val engineStatus = when (state.serverMode) {
        "deepseek" -> s.engineStatusLive
        "local-demo" -> s.engineStatusDemo
        else -> s.engineStatusBooting
    }

    fun refreshStatus() {
        notifOverview = PietoNotifications.readOverview(context)
        scope.launch {
            val snap = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            state.phoneControlReady = snap.isReady
        }
    }

    LaunchedEffect(Unit) {
        PietoNotifications.ensureChannels(context, s)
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

    val listenCount = appLinkCfg.activeListenCount
    val listenSummary = if (listenCount == 0) s.listenSummaryAllOff else s.listenSummaryCount(listenCount)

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
        SubpageTopBar(title = s.settingsTitle, trailingText = "v0.1.0", onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 1. 模型与引擎
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionEngine)
                TonalGroupCard {
                    NavRow(
                        icon = IconKind.Settings,
                        title = s.engineApiKey,
                        value = if (savedKey.length > 8) "${savedKey.take(5)}…${savedKey.takeLast(4)} · $engineStatus" else engineStatus,
                        onClick = {
                            keyDraft = PietoRuntimeController.getApiKey(context)
                            editingKey = !editingKey
                        },
                    )
                    if (editingKey) {
                        HairlineDivider()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            PietoTextField(
                                value = keyDraft,
                                onValueChange = { keyDraft = it },
                                placeholder = s.apiKeyPlaceholder,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(c.inputPill)
                                    .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = s.cancel,
                                    color = c.textMuted,
                                    fontSize = 13.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { editingKey = false }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = s.saveAndRestartEngine,
                                    color = c.accent.primary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(c.accent.primary.copy(alpha = 0.14f))
                                        .clickable {
                                            PietoRuntimeController.saveApiKey(context, keyDraft)
                                            editingKey = false
                                            state.showToast(s.toastApiKeySaved)
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 2. 智能与隐私（监听能力 + 跨应用操作；首版隐藏记忆管理入口）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.sectionSmartPrivacy)
                TonalGroupCard {
                    NavRow(
                        icon = IconKind.Link,
                        title = s.listenTitle,
                        value = listenSummary,
                        onClick = { state.openSubpage(Subpage.Listen) },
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

            // 3. 通用（消息提醒 + 外观与语言 + 数据与备份）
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
private fun ListenCapabilityPage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val config = state.appLinkConfig

    var accessGranted by remember { mutableStateOf(PietoAppLinkStore.isNotificationAccessGranted(context)) }
    var smsGranted by remember { mutableStateOf(PietoAppLinkStore.hasSmsPermission(context)) }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val ok = result.values.all { it } || PietoAppLinkStore.hasSmsPermission(context)
        smsGranted = ok
        if (!ok) {
            state.showToast(s.listenToastSmsDenied)
        }
    }

    fun requestSmsPermissionIfNeeded() {
        if (!PietoAppLinkStore.hasSmsPermission(context)) {
            smsPermissionLauncher.launch(
                arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS),
            )
        }
    }

    fun refreshAccess() {
        accessGranted = PietoAppLinkStore.isNotificationAccessGranted(context)
        smsGranted = PietoAppLinkStore.hasSmsPermission(context)
        if (state.appLinkConfig.shouldBindNoticeListener && accessGranted) {
            PietoNoticeListenerService.syncBinding(context, true)
        }
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            PietoAppLinkStore.loadInstalledApps(context, state.appLinkConfig.allowedPackages)
        }
        installedApps = loaded
        loadingApps = false
        refreshAccess()
    }

    LaunchedEffect(config.allowedPackages, config.smsEnabled) {
        if (!loadingApps) {
            installedApps = installedApps.map { it.copy(enabled = it.pkg in config.allowedPackages) }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val totalCount = 1 + installedApps.size
    val enabledCount = (if (config.smsEnabled) 1 else 0) + installedApps.count { it.enabled }
    val allOn = !loadingApps && totalCount > 0 && enabledCount == totalCount

    val q = state.appLinkSearch.trim()
    val showSmsRow = q.isEmpty() ||
        s.listenSmsName.contains(q, ignoreCase = true) ||
        s.listenSmsTag.contains(q, ignoreCase = true) ||
        "sms".contains(q, ignoreCase = true)
    val filteredApps = installedApps.filter {
        q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.listenTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 顶部快捷操作栏：已允许 X / Y + 一键全部开启 / 全部关闭
            TonalGroupCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = s.listenAllowedRatio(enabledCount, totalCount),
                        color = c.textSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = s.listenEnableAll,
                            color = if (allOn) c.textSecondary else Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (allOn) c.surfaceElevated else c.accent.primary)
                                .clickable {
                                    val allPkgs = installedApps.map { it.pkg }.toSet()
                                    state.setAllListenTargets(context, smsEnabled = true, allowedPackages = allPkgs)
                                    state.showToast(s.listenToastAllOn)
                                    if (!smsGranted) {
                                        requestSmsPermissionIfNeeded()
                                    }
                                    if (allPkgs.isNotEmpty() && !accessGranted) {
                                        PietoAppLinkStore.openNotificationListenerSettings(context)
                                    }
                                }
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                        )
                        Text(
                            text = s.listenDisableAll,
                            color = c.textPrimary,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.surfaceElevated)
                                .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                                .clickable {
                                    state.setAllListenTargets(context, smsEnabled = false, allowedPackages = emptySet())
                                    state.showToast(s.listenToastAllOff)
                                }
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            // 仅当存在已勾选应用且未授予系统通知使用权时，给出 1 张简洁跳转卡
            if (config.allowedPackages.isNotEmpty() && !accessGranted) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(c.surfaceCard)
                        .border(1.dp, c.amber.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = s.listenNoticeAccessTitle,
                        color = c.amber,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = s.listenNoticeAccessBody,
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                    Text(
                        text = s.listenGoGrant,
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.accent.primary)
                            .clickable {
                                if (!PietoAppLinkStore.openNotificationListenerSettings(context)) {
                                    state.showToast(s.toastNotifSettingsUnavailable)
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }

            // 搜索框
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.inputPill)
                    .border(1.dp, c.hairlineStrong, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PietoIcon(IconKind.Search, tint = c.textMuted, size = 15.dp)
                PietoTextField(
                    value = state.appLinkSearch,
                    onValueChange = { state.appLinkSearch = it },
                    placeholder = s.listenSearchPlaceholder,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            // 统一列表：系统短信 + 手机已安装应用
            TonalGroupCard {
                if (showSmsRow) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(s.listenSmsName, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    text = s.listenSmsTag,
                                    color = c.textSecondary,
                                    fontSize = 10.5.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(c.surfaceElevated)
                                        .border(0.8.dp, c.hairlineStrong, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = s.listenSmsTip,
                                color = c.textMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DotToggle(
                            checked = config.smsEnabled,
                            onCheckedChange = { on ->
                                state.setSmsListenEnabled(context, on)
                                if (on && !smsGranted) {
                                    requestSmsPermissionIfNeeded()
                                }
                            },
                        )
                    }
                    if (loadingApps || filteredApps.isNotEmpty()) {
                        HairlineDivider()
                    }
                }

                when {
                    loadingApps -> {
                        Text(
                            text = s.appLinkLoadingApps,
                            color = c.textMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                        )
                    }
                    filteredApps.isEmpty() && !showSmsRow -> {
                        Text(
                            text = s.appLinkNoAppsFound,
                            color = c.textMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                        )
                    }
                    else -> {
                        filteredApps.forEachIndexed { idx, app ->
                            ToggleRow(
                                title = app.name,
                                subtitle = app.pkg,
                                checked = app.enabled,
                            ) { on ->
                                state.toggleAppLinkPackage(context, app.pkg)
                                if (on && !accessGranted) {
                                    PietoAppLinkStore.openNotificationListenerSettings(context)
                                }
                            }
                            if (idx < filteredApps.lastIndex) HairlineDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CrossAppPage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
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
        SubpageTopBar(title = s.crossAppTitle, onBack = { state.popSubpage() })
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
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(s.crossAppSystemAuthLabel, color = c.textSecondary, fontSize = 13.sp)
                            Text(
                                text = s.crossAppSystemReady,
                                color = c.emerald,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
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

            // 底部安全底线说明
            TonalGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = s.crossAppSafetyTitle,
                        color = c.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = s.crossAppSafetyRule1,
                        color = c.textMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                    Text(
                        text = s.crossAppSafetyRule2,
                        color = c.textMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemindersPage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var overview by remember { mutableStateOf(PietoNotifications.readOverview(context)) }
    val quietHours = state.scheduledQuietHours

    fun refreshOverview() {
        overview = PietoNotifications.readOverview(context)
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            state.showToast(s.toastNotifPermissionDenied)
            PietoNotifications.openAppNotificationSettings(context)
        }
        refreshOverview()
    }

    LaunchedEffect(s) {
        PietoNotifications.ensureChannels(context, s)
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
                        if (PietoNotifications.needsRuntimePermission(context)) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else if (!PietoNotifications.openAppNotificationSettings(context)) {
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
fun QuickSetupOnboardingOverlay(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var notifyReady by remember { mutableStateOf(PietoNotifications.readOverview(context).appAllowed) }
    var listenReady by remember { mutableStateOf(PietoAppLinkStore.isNotificationAccessGranted(context)) }
    var crossAppReady by remember { mutableStateOf(false) }

    fun refreshAll() {
        notifyReady = PietoNotifications.readOverview(context).appAllowed
        listenReady = PietoAppLinkStore.isNotificationAccessGranted(context)
        scope.launch {
            val snap = withContext(Dispatchers.IO) { readCrossAppReadiness(context) }
            crossAppReady = snap.isReady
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
            PietoNotifications.openAppNotificationSettings(context)
        }
        refreshAll()
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.all { it } || PietoAppLinkStore.hasSmsPermission(context)) {
            state.setSmsListenEnabled(context, true)
        }
        refreshAll()
    }

    LaunchedEffect(Unit) {
        PietoNotifications.ensureChannels(context, s)
        refreshAll()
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

    val doneCount = (if (notifyReady) 1 else 0) + (if (listenReady) 1 else 0) + (if (crossAppReady) 1 else 0)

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
                                .fillMaxWidth(doneCount / 3f)
                                .height(6.dp)
                                .clip(CircleShape)
                                .background(c.accent.primary),
                        )
                    }
                }
                Text(
                    text = "$doneCount/3",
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
                if (PietoNotifications.needsRuntimePermission(context)) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else if (!PietoNotifications.openAppNotificationSettings(context)) {
                    state.showToast(s.toastNotifSettingsUnavailable)
                }
            },
        )

        OnboardingStepCard(
            stepNum = "2",
            title = s.onboardStep2Title,
            desc = s.onboardStep2Desc,
            done = listenReady,
            enableLabel = s.onboardGoEnable,
            enabledLabel = s.onboardEnabled,
            autoHint = s.onboardAutoEffective,
            onEnable = {
                if (!PietoAppLinkStore.hasSmsPermission(context)) {
                    smsPermissionLauncher.launch(
                        arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS),
                    )
                } else {
                    state.setSmsListenEnabled(context, true)
                }
                if (!PietoAppLinkStore.isNotificationAccessGranted(context)) {
                    if (!PietoAppLinkStore.openNotificationListenerSettings(context)) {
                        state.showToast(s.toastNotifSettingsUnavailable)
                    }
                }
            },
        )

        OnboardingStepCard(
            stepNum = "3",
            title = s.onboardStep3Title,
            desc = s.onboardStep3Desc,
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

        Spacer(Modifier.height(6.dp))

        val allDone = doneCount == 3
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
                    state.completeOnboarding(context)
                }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (allDone) s.onboardFinishAllReady else s.onboardSkipEnter,
                color = if (allDone) Color.White else c.textPrimary,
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
    val c = LocalPietoColors.current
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
private fun AppearancePage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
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
                                    val nextStrings = ai.pieto.app.i18n.PietoStrings.forLanguage(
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
                                PietoIcon(IconKind.Check, tint = c.accent.primary, size = 16.dp)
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

@Composable
private fun BackupPage(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember(context) { PietoBackupEngine.create(context) }

    var busyLabel by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingManifest by remember { mutableStateOf<PietoBackupManifest?>(null) }

    suspend fun performImport(uri: Uri, replace: Boolean) {
        try {
            val manifest = withContext(Dispatchers.IO) {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IOException("无法读取所选文件")
                engine.import(ByteArrayInputStream(bytes), replace = replace)
            }
            state.loadPersistedPreferences(context)
            PietoRuntimeController.restart(context)
            val msg = s.backupRestoredCount(manifest.entries.size)
            statusText = msg
            statusIsError = false
            state.showToast(msg)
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
                        engine.export(out)
                    } ?: throw IOException("无法写入目标文件")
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
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IOException("无法读取所选文件")
                    engine.inspect(ByteArrayInputStream(bytes)) to engine.hasExistingData()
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
                PietoIcon(IconKind.Shield, tint = c.amber, size = 20.dp)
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
                            val fileName = "pieto-backup-${BuildConfig.VERSION_NAME}-${LocalDate.now()}.zip"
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
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (icon != null) {
                PietoIcon(icon, tint = c.textPrimary, size = 17.dp)
            }
            Text(title, color = c.textPrimary, fontSize = 15.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (value != null) {
                Text(value, color = valueColor ?: c.textSecondary, fontSize = 12.5.sp)
            }
            PietoIcon(IconKind.ChevronRight, tint = c.textMuted, size = 16.dp)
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
    val c = LocalPietoColors.current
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
    val c = LocalPietoColors.current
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
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt,
                    color = if (active) c.textPrimary else c.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
