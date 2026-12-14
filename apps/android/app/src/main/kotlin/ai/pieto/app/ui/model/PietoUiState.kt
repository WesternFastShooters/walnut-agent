package ai.pieto.app.ui.model

import ai.pieto.app.data.BootstrapPayload
import ai.pieto.app.data.MessageSegmentDto
import ai.pieto.app.data.PhoneLiveStateDto
import ai.pieto.app.data.PhonePendingPromptDto
import ai.pieto.app.data.PhoneStepDto
import ai.pieto.app.data.PietoApiClient
import ai.pieto.app.data.ServerApprovalDto
import ai.pieto.app.data.ServerChannelDto
import ai.pieto.app.data.ServerMessageDto
import ai.pieto.app.data.ServerSummaryDto
import ai.pieto.app.data.ServerTaskDto
import ai.pieto.app.i18n.AppLanguage
import ai.pieto.app.settings.AppLinkConfig
import ai.pieto.app.settings.PietoAppLinkStore
import ai.pieto.app.settings.PietoNotifications
import ai.pieto.app.settings.PietoPreferences
import ai.pieto.app.settings.ScheduledQuietHours
import ai.pieto.app.settings.ThemeMode
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.theme.AccentOption
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HomeTab {
    Chat,
    Todo,
    Summary,
}

enum class SummaryViewMode {
    Grid,
    Calendar,
}

enum class TaskTone {
    Amber,
    Emerald,
    Blue,
    Rose,
}

data class ChannelItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val isRoot: Boolean = false,
    val iconKind: IconKind = IconKind.Dot,
    val iconTint: Color = Color(0xFF7EA8D6),
)

data class ActiveTaskItem(
    val id: String,
    val channelId: String,
    val title: String,
    val rawStatus: String,
    val statusLabel: String,
    val tone: TaskTone,
    val latestReport: String = "",
    val originMessage: String = "",
    val questionText: String? = null,
    val questionOptions: List<String> = emptyList(),
    val updatedLabel: String = "刚刚",
    val done: Boolean = false,
    val cardType: String? = null,
)

data class LivingSummaryItem(
    val id: String,
    val channelId: String,
    val title: String,
    val updatedLabel: String,
    val dateDay: Int,
    val markdown: String,
    val pinned: Boolean = false,
)

data class QuoteRef(
    val label: String,
    val snippet: String,
    val messageId: Long? = null,
)

data class PendingApprovalItem(
    val id: String,
    val sessionId: String = "",
    val taskId: String? = null,
    val channelId: String? = null,
    val title: String = "",
    val description: String = "",
    val toolName: String = "",
    val reason: String = "",
    val argsPreview: String = "",
    val status: String = "pending",
    val createdAt: Long = 0L,
)

sealed class MessageSegment {
    data class Text(val text: String) : MessageSegment()

    data class Image(
        val id: String,
        val uri: String,
        val mimeType: String = "image/jpeg",
        val label: String = "图片",
        val width: Int = 0,
        val height: Int = 0,
        val dataBase64: String? = null,
    ) : MessageSegment()

    data class File(
        val id: String,
        val uri: String,
        val name: String,
        val mimeType: String = "application/octet-stream",
        val sizeBytes: Long = 0L,
    ) : MessageSegment()
}

data class PhonePendingPrompt(
    val promptId: String,
    val action: String,
    val target: String,
    val appName: String,
    val packageName: String,
    val reason: String,
    val createdAt: Long = 0L,
)

data class PhoneStepItem(
    val id: String,
    val tool: String,
    val summary: String,
    val status: String,
    val timestamp: Long = 0L,
)

data class PhoneLiveCardState(
    val taskId: String,
    val cardType: String = "phone_live",
    val status: String = "idle",
    val screenMode: String = "main",
    val appName: String = "",
    val packageName: String = "",
    val currentAction: String = "",
    val steps: List<PhoneStepItem> = emptyList(),
    val frameSeq: Long = 0L,
    val pendingPrompt: PhonePendingPrompt? = null,
    val handoffReason: String? = null,
    val updatedAt: Long = 0L,
) {
    val isTerminal: Boolean
        get() = status == "completed" || status == "stopped" || status == "failed"

    val needsAttention: Boolean
        get() = pendingPrompt != null || !handoffReason.isNullOrBlank() || status == "confirm" || status == "handoff"
}

sealed class ChatMessage(
    open val id: Long,
    open val channelId: String,
    open val time: String,
    open val timestampMs: Long,
    open val replyToMessageId: Long?,
) {
    data class User(
        override val id: Long,
        override val channelId: String,
        override val time: String,
        val text: String,
        val quote: String? = null,
        val segments: List<MessageSegment> = emptyList(),
        override val replyToMessageId: Long? = null,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : ChatMessage(id, channelId, time, timestampMs, replyToMessageId)

    data class AiPlain(
        override val id: Long,
        override val channelId: String,
        override val time: String,
        val text: String,
        val quote: String? = null,
        override val replyToMessageId: Long? = null,
        val phoneTaskId: String? = null,
        val cardType: String? = null,
        val fromTaskId: String? = null,
        val taskTitle: String? = null,
        val artifacts: List<String> = emptyList(),
        val isPending: Boolean = false,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : ChatMessage(id, channelId, time, timestampMs, replyToMessageId)
}

enum class Subpage {
    Settings,
    Listen,
    CrossApp,
    Reminders,
    Appearance,
    Backup,
}

const val PENDING_AI_MESSAGE_ID = -9_876_543_210L

fun ChatMessage.previewText(): String = when (this) {
    is ChatMessage.User -> text
    is ChatMessage.AiPlain -> text
}

fun ChatMessage.searchText(): String = previewText()

fun MessageSegment.toDto(): MessageSegmentDto = when (this) {
    is MessageSegment.Text -> MessageSegmentDto.Text(text)
    is MessageSegment.Image -> MessageSegmentDto.Image(
        id = id,
        uri = uri,
        mimeType = mimeType,
        label = label,
        width = width,
        height = height,
        dataBase64 = dataBase64,
    )
    is MessageSegment.File -> MessageSegmentDto.File(
        id = id,
        uri = uri,
        name = name,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
    )
}

fun MessageSegmentDto.toUi(): MessageSegment = when (this) {
    is MessageSegmentDto.Text -> MessageSegment.Text(text)
    is MessageSegmentDto.Image -> MessageSegment.Image(
        id = id,
        uri = uri,
        mimeType = mimeType,
        label = label,
        width = width,
        height = height,
        dataBase64 = dataBase64,
    )
    is MessageSegmentDto.File -> MessageSegment.File(
        id = id,
        uri = uri,
        name = name,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
    )
}

fun synthesizeSegmentsPlainText(segments: List<MessageSegment>): String {
    if (segments.isEmpty()) return ""
    val sb = StringBuilder()
    for (seg in segments) {
        when (seg) {
            is MessageSegment.Text -> sb.append(seg.text)
            is MessageSegment.Image -> sb.append("[图片: ${seg.label.ifBlank { "图片" }}]")
            is MessageSegment.File -> sb.append("[文件: ${seg.name.ifBlank { "文件" }}]")
        }
    }
    return sb.toString().trim()
}

private fun channelVisuals(id: String, isRoot: Boolean): Pair<IconKind, Color> = when {
    isRoot || id == "everything" -> IconKind.Layers to Color(0xFFD18C72)
    id.contains("meeting") -> IconKind.Calendar to Color(0xFFC78CA6)
    id.contains("interview") -> IconKind.Briefcase to Color(0xFF7EA8D6)
    id.contains("house") -> IconKind.Home to Color(0xFF82B89A)
    else -> IconKind.Dot to Color(0xFF8BB3DB)
}

private fun ServerChannelDto.toUi(): ChannelItem {
    val (icon, tint) = channelVisuals(id, isRoot)
    return ChannelItem(
        id = id,
        name = name,
        subtitle = description.ifBlank { if (isRoot) "跨频道全局视角 · 默认入口" else "专属聚焦频道" },
        isRoot = isRoot,
        iconKind = icon,
        iconTint = tint,
    )
}

private fun ServerMessageDto.toUi(): ChatMessage {
    val t = PietoApiClient.formatShortTime(createdAt)
    return if (role == "user") {
        ChatMessage.User(
            id = id,
            channelId = channelId,
            time = t,
            text = content,
            segments = meta.segments.map { it.toUi() },
            replyToMessageId = meta.replyToMessageId,
            timestampMs = createdAt,
        )
    } else {
        ChatMessage.AiPlain(
            id = id,
            channelId = channelId,
            time = t,
            text = content,
            replyToMessageId = meta.replyToMessageId,
            phoneTaskId = meta.taskId,
            cardType = meta.cardType,
            fromTaskId = meta.fromTaskId,
            taskTitle = meta.taskTitle,
            artifacts = meta.artifacts,
            isPending = false,
            timestampMs = createdAt,
        )
    }
}

private fun PhonePendingPromptDto.toUi(): PhonePendingPrompt = PhonePendingPrompt(
    promptId = promptId,
    action = action,
    target = target,
    appName = appName,
    packageName = packageName,
    reason = reason,
    createdAt = createdAt,
)

private fun PhoneStepDto.toUi(): PhoneStepItem = PhoneStepItem(
    id = id,
    tool = tool,
    summary = summary,
    status = status,
    timestamp = timestamp,
)

private fun PhoneLiveStateDto.toUi(): PhoneLiveCardState = PhoneLiveCardState(
    taskId = taskId,
    cardType = cardType,
    status = status,
    screenMode = screenMode,
    appName = appName,
    packageName = packageName,
    currentAction = currentAction,
    steps = steps.map { it.toUi() },
    frameSeq = frameSeq,
    pendingPrompt = pendingPrompt?.toUi(),
    handoffReason = handoffReason,
    updatedAt = updatedAt,
)

private fun ServerTaskDto.toUi(): ActiveTaskItem {
    val (label, tone) = when (status) {
        "ready" -> "待查看" to TaskTone.Emerald
        "needs_input" -> "等你确认" to TaskTone.Amber
        "failed" -> "失败" to TaskTone.Rose
        "stopped" -> "已停止" to TaskTone.Blue
        "queued" -> "排队中" to TaskTone.Blue
        else -> "进行中" to TaskTone.Blue
    }
    return ActiveTaskItem(
        id = id,
        channelId = channelId,
        title = title,
        rawStatus = status,
        statusLabel = label,
        tone = tone,
        latestReport = latestReport,
        originMessage = originMessage.ifBlank { brief },
        questionText = questionText,
        questionOptions = questionOptions,
        updatedLabel = PietoApiClient.formatShortTime(updatedAt),
        done = status == "stopped",
        cardType = cardType,
    )
}

private fun ServerSummaryDto.toUi(): LivingSummaryItem {
    val who = if (updatedBy == "user") "你手动编辑" else "Agent 更新"
    return LivingSummaryItem(
        id = id,
        channelId = channelId,
        title = title,
        updatedLabel = "${PietoApiClient.formatShortTime(updatedAt)} · $who",
        dateDay = PietoApiClient.extractDayOfMonth(updatedAt),
        markdown = content,
        pinned = pinned,
    )
}

private fun ServerApprovalDto.toUi(): PendingApprovalItem = PendingApprovalItem(
    id = id,
    sessionId = sessionId,
    taskId = taskId,
    channelId = channelId,
    title = title,
    description = description,
    toolName = toolName,
    reason = reason,
    argsPreview = argsPreview,
    status = status,
    createdAt = createdAt,
)

@Stable
class PietoUiState(
    private val scope: CoroutineScope,
    val api: PietoApiClient = PietoApiClient(),
) {
    val channels = mutableStateListOf(
        ChannelItem(
            id = "everything",
            name = "Everything",
            subtitle = "跨频道全局视角 · 默认入口",
            isRoot = true,
            iconKind = IconKind.Layers,
            iconTint = Color(0xFFD18C72),
        ),
    )

    val messages = mutableStateListOf<ChatMessage>(
        ChatMessage.AiPlain(
            id = 1L,
            channelId = "everything",
            time = "刚刚",
            text = "正在启动手机本地 DSH 引擎…",
            timestampMs = System.currentTimeMillis(),
        ),
    )

    val activeTasks = mutableStateListOf<ActiveTaskItem>()
    val summaries = mutableStateListOf<LivingSummaryItem>()
    val pendingApprovals = mutableStateListOf<PendingApprovalItem>()

    // Live embedded phone control card states keyed by taskId
    val phoneLiveStates = mutableStateMapOf<String, PhoneLiveCardState>()

    // Channels awaiting the first assistant reply after user send (shows subtle breathing placeholder bubble)
    val awaitingReplyChannels = mutableStateMapOf<String, Long>()
    private val pendingTimeoutJobs = mutableMapOf<String, Job>()

    // Backend live connection status
    var serverConnected by mutableStateOf(false)
    var serverMode by mutableStateOf("connecting")
    private var sseStarted = false
    private var summarySaveJob: Job? = null

    // Primary navigation
    var activeChannelId by mutableStateOf("everything")
    var activeHomeTab by mutableStateOf(HomeTab.Chat)
    var summaryViewMode by mutableStateOf(SummaryViewMode.Grid)
    var selectedCalendarDay by mutableIntStateOf(12)
    var drawerOpen by mutableStateOf(false)
    val subpageStack = mutableStateListOf<Subpage>()
    var plusDrawerOpen by mutableStateOf(false)
    var contextMenuMsg by mutableStateOf<ChatMessage?>(null)
    var expandedSummary by mutableStateOf<LivingSummaryItem?>(null)
    var expandedTask by mutableStateOf<ActiveTaskItem?>(null)
    var highlightedMsgId by mutableStateOf<Long?>(null)
    var scrollToMsgId by mutableStateOf<Long?>(null)
    var forceScrollBottomSeq by mutableIntStateOf(0)
    var incomingMsgSeq by mutableIntStateOf(0)
    var toastMessage by mutableStateOf<String?>(null)
    var toastSeq by mutableIntStateOf(0)

    // Chat & Todo input
    var inputText by mutableStateOf("")
    var newTaskText by mutableStateOf("")
    var quoteRef by mutableStateOf<QuoteRef?>(null)
    var drawerSearchQuery by mutableStateOf("")
    var updateAvailable by mutableStateOf(false)

    // Audio toggle
    var readAloudOn by mutableStateOf(false)

    // Settings state
    var phoneControlReady by mutableStateOf(false)
    var crossAppEnabled by mutableStateOf(true)
    var remindersEnabled by mutableStateOf(true)
    var onboardingCompleted by mutableStateOf(true)
    var appLinkConfig by mutableStateOf(AppLinkConfig())
    var appLinkSearch by mutableStateOf("")

    var selectedLanguage by mutableStateOf(AppLanguage.System)
    var selectedThemeMode by mutableStateOf(ThemeMode.Dark)
    var selectedAccent by mutableStateOf(AccentOption.SlateBlue)
    var scheduledQuietHours by mutableStateOf(ScheduledQuietHours.DEFAULT)

    fun loadPersistedPreferences(context: Context) {
        selectedLanguage = AppLanguage.current(context)
        selectedThemeMode = PietoPreferences.getThemeMode(context)
        selectedAccent = PietoPreferences.getAccent(context)
        scheduledQuietHours = PietoPreferences.getScheduledQuietHours(context)
        crossAppEnabled = PietoPreferences.getCrossAppEnabled(context)
        remindersEnabled = PietoPreferences.getRemindersEnabled(context)
        onboardingCompleted = PietoPreferences.isOnboardingCompleted(context)
        appLinkConfig = PietoAppLinkStore.loadConfig(context)
    }

    fun updateAppLinkConfig(context: Context, next: AppLinkConfig) {
        val normalized = next.copy(enabled = next.allowedPackages.isNotEmpty())
        appLinkConfig = normalized
        PietoAppLinkStore.saveConfig(context, normalized)
    }

    fun setSmsListenEnabled(context: Context, enabled: Boolean) {
        updateAppLinkConfig(context, appLinkConfig.withListenTargets(smsEnabled = enabled))
    }

    fun toggleAppLinkPackage(context: Context, pkg: String) {
        val cur = appLinkConfig.allowedPackages
        val updated = if (pkg in cur) cur - pkg else cur + pkg
        updateAppLinkConfig(context, appLinkConfig.withListenTargets(allowedPackages = updated))
    }

    fun setAllListenTargets(context: Context, smsEnabled: Boolean, allowedPackages: Set<String>) {
        updateAppLinkConfig(
            context,
            appLinkConfig.withListenTargets(
                smsEnabled = smsEnabled,
                allowedPackages = allowedPackages,
            ),
        )
    }

    fun updateCrossAppEnabled(context: Context, enabled: Boolean) {
        crossAppEnabled = enabled
        PietoPreferences.setCrossAppEnabled(context, enabled)
    }

    fun updateRemindersEnabled(context: Context, enabled: Boolean) {
        remindersEnabled = enabled
        PietoPreferences.setRemindersEnabled(context, enabled)
    }

    fun completeOnboarding(context: Context) {
        onboardingCompleted = true
        PietoPreferences.setOnboardingCompleted(context, true)
    }

    fun updateLanguage(context: Context, language: AppLanguage) {
        selectedLanguage = language
        AppLanguage.set(context, language)
        PietoNotifications.ensureChannels(context)
    }

    fun updateThemeMode(context: Context, mode: ThemeMode) {
        selectedThemeMode = mode
        PietoPreferences.setThemeMode(context, mode)
    }

    fun updateAccent(context: Context, accent: AccentOption) {
        selectedAccent = accent
        PietoPreferences.setAccent(context, accent)
    }

    fun updateScheduledQuietHours(context: Context, hours: ScheduledQuietHours) {
        scheduledQuietHours = hours
        PietoPreferences.setScheduledQuietHours(context, hours)
    }

    val currentSubpage: Subpage?
        get() = subpageStack.lastOrNull()

    val currentChannel: ChannelItem
        get() = channels.firstOrNull { it.id == activeChannelId } ?: channels.first()

    val visibleMessages: List<ChatMessage>
        get() {
            val base = messages.filter { it.channelId == activeChannelId }
            val pendingTs = awaitingReplyChannels[activeChannelId]
            return if (pendingTs != null) {
                base + ChatMessage.AiPlain(
                    id = PENDING_AI_MESSAGE_ID,
                    channelId = activeChannelId,
                    time = "刚刚",
                    text = "",
                    isPending = true,
                    timestampMs = pendingTs,
                )
            } else {
                base
            }
        }

    val visibleTasks: List<ActiveTaskItem>
        get() = if (activeChannelId == "everything") activeTasks else activeTasks.filter { it.channelId == activeChannelId }

    val openTaskCount: Int
        get() = visibleTasks.count { it.rawStatus == "needs_input" || it.rawStatus == "ready" || it.rawStatus == "failed" }

    val visibleSummaries: List<LivingSummaryItem>
        get() = if (activeChannelId == "everything") summaries else summaries.filter { it.channelId == activeChannelId }

    val visiblePendingApprovals: List<PendingApprovalItem>
        get() = if (activeChannelId == "everything") {
            pendingApprovals
        } else {
            pendingApprovals.filter { it.channelId.isNullOrBlank() || it.channelId == activeChannelId }
        }

    fun findMessageById(id: Long): ChatMessage? = messages.firstOrNull { it.id == id }

    fun showToast(msg: String) {
        toastMessage = msg
        toastSeq++
    }

    fun startBackendSync() {
        if (sseStarted) return
        sseStarted = true

        // 1. 等待机内 Node/DSH 引擎冷启动完成并拉取初始快照
        scope.launch {
            repeat(30) {
                if (syncBootstrap(showConnectToast = true)) return@launch
                delay(500)
            }
        }

        // 2. 启动持久 SSE 实时推送
        scope.launch {
            api.listenEvents(
                onConnected = {
                    scope.launch(Dispatchers.Main) {
                        val wasOffline = !serverConnected
                        serverConnected = true
                        if (wasOffline) {
                            syncBootstrap(showConnectToast = false)
                        }
                    }
                },
                onDisconnected = {
                    scope.launch(Dispatchers.Main) {
                        serverConnected = false
                    }
                },
                onEvent = { eventType, payload ->
                    scope.launch(Dispatchers.Main) {
                        handleSseEvent(eventType, payload)
                    }
                },
            )
        }
    }

    private suspend fun syncBootstrap(showConnectToast: Boolean): Boolean {
        val result = runCatching { api.fetchBootstrap() }
        return withContext(Dispatchers.Main) {
            result.fold(
                onSuccess = { boot ->
                    applyBootstrap(boot)
                    serverConnected = true
                    serverMode = boot.mode
                    if (showConnectToast) {
                        val label = if (boot.mode == "deepseek") "DeepSeek 真模型" else "本地演示引擎"
                        showToast("机内 DSH 引擎已就绪（$label）")
                    }
                    true
                },
                onFailure = {
                    serverConnected = false
                    serverMode = "starting"
                    false
                },
            )
        }
    }

    private fun applyBootstrap(boot: BootstrapPayload) {
        channels.clear()
        channels.addAll(boot.channels.map { it.toUi() })
        if (channels.none { it.id == activeChannelId } && channels.isNotEmpty()) {
            activeChannelId = channels.first().id
        }

        messages.clear()
        messages.addAll(boot.messages.map { it.toUi() })

        activeTasks.clear()
        activeTasks.addAll(boot.tasks.map { it.toUi() })

        summaries.clear()
        summaries.addAll(boot.summaries.map { it.toUi() })

        pendingApprovals.clear()
        pendingApprovals.addAll(
            boot.approvals
                .filter { it.status == "pending" || it.status.isBlank() }
                .map { it.toUi() },
        )

        // Warm up phone_live states for any messages already bound to a phone task
        val boundTaskIds = messages.mapNotNull { (it as? ChatMessage.AiPlain)?.phoneTaskId }.distinct()
        for (tid in boundTaskIds) {
            refreshPhoneState(tid)
        }
    }

    private fun clearAwaitingReply(channelId: String) {
        awaitingReplyChannels.remove(channelId)
        pendingTimeoutJobs.remove(channelId)?.cancel()
    }

    private fun markAwaitingReply(channelId: String) {
        awaitingReplyChannels[channelId] = System.currentTimeMillis()
        pendingTimeoutJobs.remove(channelId)?.cancel()
        pendingTimeoutJobs[channelId] = scope.launch {
            delay(45_000L)
            awaitingReplyChannels.remove(channelId)
        }
    }

    private fun handleSseEvent(eventType: String, payload: org.json.JSONObject) {
        when (eventType) {
            "message.created" -> {
                val msgObj = payload.optJSONObject("message") ?: return
                val uiMsg = PietoApiClient.parseMessage(msgObj).toUi()
                val existed = messages.any { it.id == uiMsg.id }
                upsertMessage(uiMsg)
                if (uiMsg is ChatMessage.AiPlain) {
                    clearAwaitingReply(uiMsg.channelId)
                    if (!uiMsg.phoneTaskId.isNullOrBlank() && !phoneLiveStates.containsKey(uiMsg.phoneTaskId)) {
                        refreshPhoneState(uiMsg.phoneTaskId)
                    }
                    if (!existed && readAloudOn && uiMsg.text.isNotBlank()) {
                        showToast("自动朗读：「${uiMsg.text.take(14)}…」")
                    }
                }
                if (!existed && uiMsg.channelId == activeChannelId) {
                    incomingMsgSeq++
                }
            }
            "channel.created" -> {
                val chObj = payload.optJSONObject("channel") ?: return
                val ch = PietoApiClient.parseChannel(chObj).toUi()
                if (channels.none { it.id == ch.id }) {
                    channels.add(ch)
                }
                payload.optJSONObject("welcome")?.let {
                    upsertMessage(PietoApiClient.parseMessage(it).toUi())
                }
            }
            "task.updated" -> {
                val taskObj = payload.optJSONObject("task") ?: return
                val uiTask = PietoApiClient.parseTask(taskObj).toUi()
                upsertTask(uiTask)
            }
            "phone.state" -> {
                val stateObj = payload.optJSONObject("state") ?: payload
                val dto = PietoApiClient.parsePhoneLiveState(stateObj)
                if (dto.taskId.isNotBlank()) {
                    phoneLiveStates[dto.taskId] = dto.toUi()
                }
            }
            "approval.requested" -> {
                val appObj = payload.optJSONObject("approval") ?: payload
                val item = PietoApiClient.parseApproval(appObj).toUi()
                if (item.id.isNotBlank() && (item.status == "pending" || item.status.isBlank())) {
                    val idx = pendingApprovals.indexOfFirst { it.id == item.id }
                    if (idx >= 0) pendingApprovals[idx] = item else pendingApprovals.add(0, item)
                }
            }
            "approval.resolved" -> {
                val appObj = payload.optJSONObject("approval") ?: payload
                val id = appObj.optString("id", "").ifBlank { payload.optString("id", "") }
                if (id.isNotBlank()) {
                    pendingApprovals.removeAll { it.id == id }
                }
            }
            "summary.updated" -> {
                val action = payload.optString("action")
                if (action == "delete") {
                    val id = payload.optString("id")
                    summaries.removeAll { it.id == id }
                    if (expandedSummary?.id == id) expandedSummary = null
                } else {
                    val sumObj = payload.optJSONObject("summary") ?: return
                    val uiSum = PietoApiClient.parseSummary(sumObj).toUi()
                    upsertSummaryLocal(uiSum)
                }
            }
        }
    }

    private fun upsertMessage(msg: ChatMessage) {
        val idx = messages.indexOfFirst { it.id == msg.id }
        if (idx >= 0) messages[idx] = msg else messages.add(msg)
    }

    private fun upsertTask(task: ActiveTaskItem) {
        val idx = activeTasks.indexOfFirst { it.id == task.id }
        if (idx >= 0) activeTasks[idx] = task else activeTasks.add(0, task)
        if (expandedTask?.id == task.id) expandedTask = task
    }

    private fun upsertSummaryLocal(summary: LivingSummaryItem) {
        val idx = summaries.indexOfFirst { it.id == summary.id }
        if (idx >= 0) summaries[idx] = summary else summaries.add(0, summary)
        if (expandedSummary?.id == summary.id) expandedSummary = summary
    }

    fun refreshPhoneState(taskId: String) {
        if (taskId.isBlank()) return
        scope.launch {
            runCatching { api.getPhoneState(taskId) }
                .onSuccess { dto ->
                    if (dto.taskId.isNotBlank()) {
                        phoneLiveStates[dto.taskId] = dto.toUi()
                    }
                }
        }
    }

    fun confirmPhonePrompt(taskId: String, promptId: String?, allow: Boolean, waiveApp: Boolean = false) {
        scope.launch {
            runCatching { api.confirmPhone(taskId, promptId, allow, waiveApp) }
                .onSuccess {
                    showToast(if (allow) "已允许本次操作，继续执行" else "已拒绝该敏感操作")
                    refreshPhoneState(taskId)
                }
                .onFailure {
                    showToast("提交确认失败：${it.message ?: "请重试"}")
                }
        }
    }

    fun resumePhoneHandoff(taskId: String, note: String = "") {
        scope.launch {
            runCatching { api.resumePhone(taskId, note) }
                .onSuccess {
                    showToast("已通知 Agent 继续执行")
                    refreshPhoneState(taskId)
                }
                .onFailure {
                    showToast("恢复执行失败：${it.message ?: "请重试"}")
                }
        }
    }

    fun stopPhoneTask(taskId: String, reason: String = "user_stop") {
        scope.launch {
            runCatching { api.stopPhone(taskId, reason) }
                .onSuccess {
                    showToast("已急停手机操控")
                    refreshPhoneState(taskId)
                }
                .onFailure {
                    showToast("急停失败：${it.message ?: "请重试"}")
                }
        }
    }

    fun respondApproval(approvalId: String, approved: Boolean, note: String = "") {
        if (approvalId.isBlank()) return
        pendingApprovals.removeAll { it.id == approvalId }
        scope.launch {
            runCatching { api.respondApproval(approvalId, approved, note) }
                .onSuccess {
                    showToast(if (approved) "已允许该操作" else "已拒绝该操作")
                }
                .onFailure {
                    showToast("审批提交失败：${it.message ?: "请重试"}")
                    runCatching { api.fetchApprovals() }.onSuccess { list ->
                        pendingApprovals.clear()
                        pendingApprovals.addAll(
                            list.filter { a -> a.status == "pending" || a.status.isBlank() }.map { a -> a.toUi() },
                        )
                    }
                }
        }
    }

    fun selectChannel(channelId: String) {
        activeChannelId = channelId
        drawerOpen = false
    }

    fun channelNameOf(channelId: String): String =
        channels.firstOrNull { it.id == channelId }?.name ?: "Everything"

    fun addChannel(name: String, subtitle: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        val cleanDesc = subtitle.trim().ifEmpty { "专属聚焦频道" }

        scope.launch {
            runCatching { api.createChannel(cleanName, cleanDesc) }
                .onSuccess { (chDto, welcome) ->
                    val ch = chDto.toUi()
                    if (channels.none { it.id == ch.id }) channels.add(ch)
                    welcome?.let { upsertMessage(it.toUi()) }
                    activeChannelId = ch.id
                    activeHomeTab = HomeTab.Chat
                    drawerOpen = false
                    showToast("已新建频道「${ch.name}」")
                }
                .onFailure {
                    showToast("后台未连接，新建频道失败")
                }
        }
    }

    fun openSubpage(page: Subpage) {
        drawerOpen = false
        if (subpageStack.lastOrNull() != page) {
            subpageStack.add(page)
        }
    }

    fun popSubpage(): Boolean {
        if (subpageStack.isNotEmpty()) {
            subpageStack.removeAt(subpageStack.lastIndex)
            return true
        }
        return false
    }

    fun toggleReadAloud() {
        readAloudOn = !readAloudOn
        showToast(if (readAloudOn) "已开启自动朗读" else "已关闭自动朗读")
    }

    fun sendCurrentMessage() {
        val trimmed = inputText.trim()
        if (trimmed.isEmpty()) return
        inputText = ""
        sendSegmentsMessage(segments = emptyList(), rawText = trimmed)
    }

    fun sendSegmentsMessage(
        segments: List<MessageSegment>,
        rawText: String = "",
    ) {
        val hasMedia = segments.any { it !is MessageSegment.Text }
        val activeQuote = quoteRef
        val quoteMsgId = activeQuote?.messageId

        // If quoting a non-message (e.g. Living Summary), prepend compact quote prefix into text
        val quotePrefix = if (activeQuote != null && quoteMsgId == null) {
            "[引用 ${activeQuote.label}：${activeQuote.snippet.take(40)}]\n"
        } else {
            ""
        }

        val finalSegments = if (hasMedia) {
            if (quotePrefix.isNotEmpty()) {
                listOf(MessageSegment.Text(quotePrefix)) + segments
            } else {
                segments
            }
        } else {
            emptyList()
        }

        val plainText = if (finalSegments.isNotEmpty()) {
            synthesizeSegmentsPlainText(finalSegments)
        } else {
            (quotePrefix + rawText.trim()).trim()
        }
        if (plainText.isEmpty()) return

        val channelId = activeChannelId
        quoteRef = null
        markAwaitingReply(channelId)
        forceScrollBottomSeq++

        scope.launch {
            runCatching {
                api.sendMessage(
                    channelId = channelId,
                    text = plainText,
                    segments = finalSegments.map { it.toDto() },
                    quoteMessageId = quoteMsgId,
                )
            }
                .onSuccess { sentDto ->
                    val uiMsg = sentDto.toUi()
                    upsertMessage(uiMsg)
                    forceScrollBottomSeq++
                }
                .onFailure {
                    clearAwaitingReply(channelId)
                    val fallback = ChatMessage.User(
                        id = -System.currentTimeMillis(),
                        channelId = channelId,
                        time = "刚刚",
                        text = plainText,
                        segments = finalSegments,
                        replyToMessageId = quoteMsgId,
                        timestampMs = System.currentTimeMillis(),
                    )
                    messages.add(fallback)
                    forceScrollBottomSeq++
                    showToast("未连上本地 DSH 后台（127.0.0.1:8787）")
                }
        }
    }

    fun dispatchNewTodoTask() {
        val text = newTaskText.trim()
        if (text.isEmpty()) return
        val channelId = activeChannelId
        newTaskText = ""

        scope.launch {
            runCatching { api.createTask(channelId, text.take(20), text) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi())
                    showToast("已派发给后台 Worker")
                }
                .onFailure {
                    showToast("后台未连接，派发任务失败")
                }
        }
    }

    fun replyToTask(taskId: String, replyText: String) {
        val clean = replyText.trim()
        if (clean.isEmpty()) return
        scope.launch {
            runCatching { api.replyToTask(taskId, clean) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi())
                    showToast("已直达该后台 Worker 继续执行")
                }
                .onFailure {
                    showToast("回复任务失败：${it.message}")
                }
        }
    }

    fun stopTask(taskId: String) {
        scope.launch {
            runCatching { api.stopTask(taskId) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi())
                    showToast("已停止任务")
                }
                .onFailure {
                    showToast("停止任务失败")
                }
        }
    }

    fun createBlankSummary() {
        val channelId = activeChannelId
        scope.launch {
            runCatching { api.createSummary(channelId, "无标题摘要", "", false) }
                .onSuccess { dto ->
                    val ui = dto.toUi()
                    upsertSummaryLocal(ui)
                    expandedSummary = ui
                }
                .onFailure {
                    showToast("后台未连接，新建摘要失败")
                }
        }
    }

    fun updateSummary(summaryId: String, title: String, markdown: String) {
        val idx = summaries.indexOfFirst { it.id == summaryId }
        if (idx >= 0) {
            val cur = summaries[idx]
            val updated = cur.copy(
                title = title,
                markdown = markdown,
                updatedLabel = "刚刚 · 你手动编辑",
            )
            summaries[idx] = updated
            if (expandedSummary?.id == summaryId) expandedSummary = updated
        }
        summarySaveJob?.cancel()
        summarySaveJob = scope.launch {
            delay(350)
            runCatching { api.updateSummary(summaryId, title = title, content = markdown) }
        }
    }

    fun deleteSummary(summaryId: String) {
        summaries.removeAll { it.id == summaryId }
        if (expandedSummary?.id == summaryId) expandedSummary = null
        scope.launch {
            runCatching { api.deleteSummary(summaryId) }
            showToast("已删除摘要")
        }
    }

    fun toggleSummaryPin(summaryId: String) {
        val idx = summaries.indexOfFirst { it.id == summaryId }
        if (idx < 0) return
        val nextPinned = !summaries[idx].pinned
        val updated = summaries[idx].copy(pinned = nextPinned)
        summaries[idx] = updated
        if (expandedSummary?.id == summaryId) expandedSummary = updated
        showToast(if (nextPinned) "已置顶摘要" else "已取消置顶")
        scope.launch {
            runCatching { api.updateSummary(summaryId, pinned = nextPinned) }
        }
    }

    fun quoteSummaryToChat(summary: LivingSummaryItem) {
        val firstLine = summary.markdown.lines().firstOrNull { it.isNotBlank() }
            ?.removePrefix("> ")?.removePrefix("## ")?.removePrefix("- ") ?: summary.title
        quoteRef = QuoteRef(label = "摘要·${summary.title.ifBlank { "无标题摘要" }}", snippet = firstLine, messageId = null)
        expandedSummary = null
        activeHomeTab = HomeTab.Chat
        showToast("已将「${summary.title.ifBlank { "无标题摘要" }}」引用到输入框")
    }

    fun jumpToMessage(msgId: Long) {
        val target = messages.firstOrNull { it.id == msgId }
        if (target != null) {
            activeChannelId = target.channelId
        }
        drawerSearchQuery = ""
        drawerOpen = false
        activeHomeTab = HomeTab.Chat
        scrollToMsgId = msgId
        highlightedMsgId = msgId
    }
}

@Composable
fun rememberPietoUiState(): PietoUiState {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(scope) {
        PietoUiState(scope).apply {
            loadPersistedPreferences(context)
        }
    }
}
