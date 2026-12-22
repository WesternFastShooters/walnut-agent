package ai.walnut.app.ui.model

import ai.walnut.app.data.BalanceResult
import ai.walnut.app.data.BalanceStatus
import ai.walnut.app.data.BalanceUiState
import ai.walnut.app.data.DeepSeekBalanceClient
import ai.walnut.app.data.MessageSegmentDto
import ai.walnut.app.data.PhoneLiveStateDto
import ai.walnut.app.data.PhonePendingPromptDto
import ai.walnut.app.data.PhoneStepDto
import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.data.WalnutChatCache
import ai.walnut.app.data.ChannelsPayload
import ai.walnut.app.data.WalnutApiException
import ai.walnut.app.data.ServerApprovalDto
import ai.walnut.app.data.ServerConnectCardDto
import ai.walnut.app.data.ServerChannelDto
import ai.walnut.app.data.ServerMessageDto
import ai.walnut.app.data.ServerMessageSearchMatchDto
import ai.walnut.app.data.ServerScheduleDto
import ai.walnut.app.data.ServerSummaryDto
import ai.walnut.app.data.ServerTaskDto
import ai.walnut.app.i18n.AppLanguage
import ai.walnut.app.i18n.WalnutStrings
import ai.walnut.app.runtime.WalnutRuntimeController
import ai.walnut.app.settings.AmbientConsentPolicy
import ai.walnut.app.settings.AmbientMode
import ai.walnut.app.settings.WalnutConsentStore
import ai.walnut.app.settings.AppLinkUsage
import ai.walnut.app.settings.WalnutAmbientAudioService
import ai.walnut.app.settings.WalnutAppLinkStore
import ai.walnut.app.settings.WalnutEventForwarder
import ai.walnut.app.settings.WalnutNoticeListenerService
import ai.walnut.app.settings.WalnutNotifications
import ai.walnut.app.settings.WalnutPreferences
import ai.walnut.app.settings.ScheduledQuietHours
import ai.walnut.app.settings.ThemeMode
import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.theme.AccentOption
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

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

data class TaskChecklistItem(
    val content: String,
    val status: String = "pending",
) {
    val isDone: Boolean
        get() = status == "completed" || status == "done"
    val isInProgress: Boolean
        get() = status == "in_progress" || status == "working"
}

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
    val updatedLabel: String = "",
    val done: Boolean = false,
    val cardType: String? = null,
    val checklist: List<TaskChecklistItem> = emptyList(),
)

data class LivingSummaryItem(
    val id: String,
    val channelId: String,
    val title: String,
    val updatedLabel: String,
    val date: LocalDate,
    val markdown: String,
    val pinned: Boolean = false,
)

data class QuoteRef(
    val label: String,
    val snippet: String,
    val messageId: Long? = null,
)

data class MessageSearchHit(
    val id: Long,
    val channelId: String,
    val channelName: String,
    val role: String,
    val text: String,
    val time: String,
    val timestampMs: Long,
)

enum class GlobalAttentionKind {
    Approval,
    TaskNeedsInput,
    PhoneAttention,
}

data class GlobalAttentionItem(
    val kind: GlobalAttentionKind,
    val title: String,
    val subtitle: String,
    val channelId: String?,
    val taskId: String? = null,
    val createdAtMs: Long = 0L,
    val totalCount: Int = 1,
)

data class ScheduledTaskItem(
    val id: String,
    val kind: String,
    val title: String,
    val prompt: String,
    val status: String, // active | paused | ended
    val scheduledAt: String,
    val ruleLabel: String,
    val nextRunLabel: String,
    val lastRunLabel: String?,
    val channelId: String,
    val channelName: String,
    val executionActive: Boolean = false,
)

private fun formatIsoLocal(iso: String?): String? {
    val raw = iso?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return runCatching {
        val instant = java.time.Instant.parse(raw)
        val local = instant.atZone(java.time.ZoneId.systemDefault())
        val now = java.time.ZonedDateTime.now()
        val timeStr = String.format("%02d:%02d", local.hour, local.minute)
        when (local.toLocalDate()) {
            now.toLocalDate() -> timeStr
            now.toLocalDate().plusDays(1) -> "明天 $timeStr"
            else -> "${local.monthValue}/${local.dayOfMonth} $timeStr"
        }
    }.getOrNull() ?: raw.take(16).replace("T", " ")
}

private fun formatScheduleRule(dto: ServerScheduleDto): String {
    val hhmm = dto.time?.take(5)
    return when (dto.kind) {
        "daily" -> if (!hhmm.isNullOrBlank()) "每天 $hhmm" else "每天"
        "weekly" -> {
            val days = dto.weekdays.joinToString("、") {
                when (it) {
                    1 -> "一"
                    2 -> "二"
                    3 -> "三"
                    4 -> "四"
                    5 -> "五"
                    6 -> "六"
                    7 -> "日"
                    else -> it.toString()
                }
            }
            val prefix = if (days.isNotBlank()) "每周$days" else "每周"
            if (!hhmm.isNullOrBlank()) "$prefix $hhmm" else prefix
        }
        "every" -> {
            val sec = dto.everySeconds ?: 0
            when {
                sec >= 3600 && sec % 3600 == 0 -> "每 ${sec / 3600} 小时"
                sec >= 60 && sec % 60 == 0 -> "每 ${sec / 60} 分钟"
                sec > 0 -> "每 $sec 秒"
                else -> "周期提醒"
            }
        }
        "cron" -> dto.expression?.takeIf { it.isNotBlank() }?.let { "Cron: $it" } ?: "定时规则"
        "rrule" -> dto.rrule?.takeIf { it.isNotBlank() } ?: "重复规则"
        "after", "at" -> formatIsoLocal(dto.scheduledAt)?.let { "单次 · $it" } ?: "单次提醒"
        else -> formatIsoLocal(dto.scheduledAt) ?: "定时提醒"
    }
}

internal fun ServerScheduleDto.toUi(): ScheduledTaskItem = ScheduledTaskItem(
    id = id,
    kind = kind,
    title = title.ifBlank { prompt.take(24) },
    prompt = prompt,
    status = status,
    scheduledAt = scheduledAt,
    ruleLabel = formatScheduleRule(this),
    nextRunLabel = formatIsoLocal(scheduledAt) ?: scheduledAt,
    lastRunLabel = formatIsoLocal(lastDeliveredAt),
    channelId = channelId.ifBlank { "everything" },
    channelName = channelName,
    executionActive = executionActive,
)

data class ConnectCardItem(
    val id: String,
    val kind: String = "oauth",
    val taskId: String? = null,
    val channelId: String? = null,
    val appId: String = "",
    val appName: String = "",
    val title: String = "",
    val purpose: String = "",
    val instruction: String = "",
    val actionLabel: String = "",
    val url: String? = null,
    val code: String? = null,
    val status: String = "pending",
    val accountLabel: String? = null,
    val reason: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
)

private fun ServerConnectCardDto.toUi(): ConnectCardItem = ConnectCardItem(
    id = id,
    kind = kind.ifBlank { "oauth" },
    taskId = taskId,
    channelId = channelId,
    appId = appId,
    appName = appName.ifBlank { appId },
    title = title,
    purpose = purpose,
    instruction = instruction,
    actionLabel = actionLabel,
    url = url,
    code = code,
    status = status,
    accountLabel = accountLabel,
    reason = reason,
    createdAt = createdAt,
    expiresAt = expiresAt,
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

enum class ReceiptTone { Ok, Muted, Warn, Bad }

object ReceiptAction {
    const val OpenTask = "open_task"
    const val ReopenConnect = "reopen_connect"
    const val ResendLast = "resend_last"
}

/** 聊天流里的一行处理回执：图标 + 原问题 + 结果 + 可选动作。 */
data class ReceiptItem(
    val id: String,
    val channelId: String,
    val timestampMs: Long,
    val tone: ReceiptTone,
    val icon: String,
    val subject: String,
    val result: String,
    val actionLabel: String? = null,
    val actionKind: String? = null,
    val actionRef: String? = null,
)

sealed interface ChatFlowEntry {
    val key: String
    val timestampMs: Long

    data class Message(val msg: ChatMessage) : ChatFlowEntry {
        override val key: String get() = "msg_${msg.id}"
        override val timestampMs: Long get() = msg.timestampMs
    }

    data class Receipt(val receipt: ReceiptItem) : ChatFlowEntry {
        override val key: String get() = "receipt_${receipt.id}"
        override val timestampMs: Long get() = receipt.timestampMs
    }
}

sealed class MessageSegment {
    data class Text(val text: String) : MessageSegment()

    data class Image(
        val id: String,
        val uri: String,
        val mimeType: String = "image/jpeg",
        val label: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val dataBase64: String? = null,
        val attachmentId: String? = null,
        val storedPath: String? = null,
    ) : MessageSegment()

    data class File(
        val id: String,
        val uri: String,
        val name: String,
        val mimeType: String = "application/octet-stream",
        val sizeBytes: Long = 0L,
        val dataBase64: String? = null,
        val attachmentId: String? = null,
        val storedPath: String? = null,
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
        val dispatchedTaskId: String? = null,
        val dispatchedTaskTitle: String? = null,
        val taskTitle: String? = null,
        val taskState: String? = null,
        val artifacts: List<String> = emptyList(),
        val isPending: Boolean = false,
        val isError: Boolean = false,
        val errorCode: String? = null,
        val errorDetail: String? = null,
        val retryable: Boolean = false,
        val actionHint: String? = null,
        val isAmbientCue: Boolean = false,
        override val timestampMs: Long = System.currentTimeMillis(),
    ) : ChatMessage(id, channelId, time, timestampMs, replyToMessageId)
}

enum class Subpage {
    Settings,
    DeepSeekModel,
    UsageBalance,
    EventListening,
    AmbientListening,
    VoiceWakeWord,
    DoubaoModel,
    VoiceprintManagement,
    CrossApp,
    Reminders,
    Appearance,
    Backup,
}

sealed interface EngineState {
    data object Starting : EngineState
    data object Offline : EngineState
    data object NeedsApiKey : EngineState
    data object Ready : EngineState
}

enum class SummarySaveState {
    Saved,
    Saving,
    Failed,
}

fun resolveEngineStateFromBootstrap(mode: String, configured: Boolean): EngineState {
    val normalizedMode = mode.trim().lowercase(Locale.ROOT)
    return if (!configured || normalizedMode == "unconfigured") {
        EngineState.NeedsApiKey
    } else {
        EngineState.Ready
    }
}

const val PENDING_AI_MESSAGE_ID = -9_876_543_210L
private const val CACHED_CHANNEL_MESSAGES = 100
private const val MAX_CACHED_RECEIPTS = 120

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
        attachmentId = attachmentId,
        storedPath = storedPath,
    )
    is MessageSegment.File -> MessageSegmentDto.File(
        id = id,
        uri = uri,
        name = name,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        dataBase64 = dataBase64,
        attachmentId = attachmentId,
        storedPath = storedPath,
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
        attachmentId = attachmentId,
        storedPath = storedPath,
    )
    is MessageSegmentDto.File -> MessageSegment.File(
        id = id,
        uri = uri,
        name = name,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        dataBase64 = dataBase64,
        attachmentId = attachmentId,
        storedPath = storedPath,
    )
}

fun synthesizeSegmentsPlainText(
    segments: List<MessageSegment>,
    strings: WalnutStrings = WalnutStrings.ZH_HANS,
): String {
    if (segments.isEmpty()) return ""
    val sb = StringBuilder()
    for (seg in segments) {
        when (seg) {
            is MessageSegment.Text -> sb.append(seg.text)
            is MessageSegment.Image -> sb.append("[${strings.chatPhoto}: ${seg.label.ifBlank { strings.chatPhoto }}]")
            is MessageSegment.File -> sb.append("[${strings.chatFile}: ${seg.name.ifBlank { strings.chatFile }}]")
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

private fun ServerChannelDto.toUi(strings: WalnutStrings): ChannelItem {
    val (icon, tint) = channelVisuals(id, isRoot)
    val displayName = if (
        id == "everything" &&
        (name.isBlank() || name.equals("Everything", ignoreCase = true))
    ) {
        strings.channelRootName
    } else {
        name
    }
    return ChannelItem(
        id = id,
        name = displayName,
        subtitle = description.ifBlank { if (isRoot) strings.channelRootSubtitle else strings.channelFocusedSubtitle },
        isRoot = isRoot,
        iconKind = icon,
        iconTint = tint,
    )
}

private fun ServerMessageDto.toUi(strings: WalnutStrings): ChatMessage {
    val t = WalnutApiClient.formatShortTime(createdAt, strings)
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
        val isTurnError = meta.delivery == "turn-error"
        ChatMessage.AiPlain(
            id = id,
            channelId = channelId,
            time = t,
            text = content,
            replyToMessageId = meta.replyToMessageId,
            phoneTaskId = meta.taskId,
            cardType = meta.cardType,
            fromTaskId = meta.fromTaskId,
            dispatchedTaskId = meta.dispatchedTaskId,
            dispatchedTaskTitle = meta.dispatchedTaskTitle,
            taskTitle = meta.taskTitle,
            taskState = meta.taskState,
            artifacts = meta.artifacts,
            isPending = false,
            isError = isTurnError,
            errorCode = meta.errorCode,
            errorDetail = meta.errorDetail,
            retryable = meta.retryable ?: (isTurnError && meta.errorCode != "MISSING_CREDENTIAL" && meta.errorCode != "AUTH" && meta.errorCode != "QUOTA"),
            isAmbientCue = meta.agentKind == "ambient.cue",
            actionHint = meta.actionHint ?: when (meta.errorCode) {
                "MISSING_CREDENTIAL", "AUTH" -> "configure_key"
                "QUOTA" -> "check_balance"
                else -> when {
                    isTurnError -> "retry"
                    (meta.taskState == "needs_input" || meta.taskState == "failed") &&
                        (content.contains("Shizuku", ignoreCase = true) ||
                            content.contains("跨应用操作") ||
                            content.contains("手机操控") ||
                            content.contains("虚拟屏") ||
                            content.contains("无障碍")) -> "open_phone_control"
                    else -> null
                }
            },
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

private fun ServerTaskDto.toUi(strings: WalnutStrings): ActiveTaskItem {
    val tone = when (status) {
        "ready" -> TaskTone.Emerald
        "needs_input" -> TaskTone.Amber
        "failed" -> TaskTone.Rose
        else -> TaskTone.Blue
    }
    return ActiveTaskItem(
        id = id,
        channelId = channelId,
        title = title,
        rawStatus = status,
        statusLabel = strings.taskStatusLabel(status),
        tone = tone,
        latestReport = latestReport,
        originMessage = originMessage.ifBlank { brief },
        questionText = questionText,
        questionOptions = questionOptions,
        updatedLabel = WalnutApiClient.formatShortTime(updatedAt, strings),
        done = status == "stopped",
        cardType = cardType,
        checklist = checklist.map { TaskChecklistItem(content = it.content, status = it.status) },
    )
}

private fun ServerSummaryDto.toUi(strings: WalnutStrings): LivingSummaryItem {
    val who = if (updatedBy == "user") strings.summaryUpdatedByUser else strings.summaryUpdatedByAgent
    return LivingSummaryItem(
        id = id,
        channelId = channelId,
        title = title,
        updatedLabel = "${WalnutApiClient.formatShortTime(updatedAt, strings)} · $who",
        date = WalnutApiClient.extractLocalDate(updatedAt),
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

private fun ServerMessageSearchMatchDto.toUi(
    strings: WalnutStrings,
    fallbackChannelName: String,
): MessageSearchHit {
    val resolvedName = if (
        channelId == "everything" &&
        (channelName.isBlank() || channelName.equals("Everything", ignoreCase = true))
    ) {
        strings.channelRootName
    } else {
        channelName.ifBlank { fallbackChannelName }
    }
    return MessageSearchHit(
        id = id,
        channelId = channelId,
        channelName = resolvedName,
        role = role,
        text = content,
        time = WalnutApiClient.formatShortTime(createdAt, strings),
        timestampMs = createdAt,
    )
}

internal fun formatTokenCount(tokens: Long): String {
    val safe = tokens.coerceAtLeast(0L)
    return when {
        safe < 1_000L -> safe.toString()
        safe < 999_950L -> "${String.format(Locale.US, "%.1f", safe / 1_000.0).removeSuffix(".0")}K"
        else -> "${String.format(Locale.US, "%.2f", safe / 1_000_000.0).trimEnd('0').trimEnd('.')}M"
    }
}

internal fun formatPercent(fraction: Float): String {
    val clamped = fraction.coerceIn(0f, 1f)
    if (clamped > 0f && clamped < 0.01f) return "<1%"
    return "${(clamped * 100f).roundToInt()}%"
}

@Stable
class WalnutUiState(
    private val scope: CoroutineScope,
    val api: WalnutApiClient = WalnutApiClient(),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val bootstrapRetryCount: Int = 30,
    private val bootstrapRetryDelayMs: Long = 500L,
    private val summaryDebounceMs: Long = 350L,
    val balanceClient: DeepSeekBalanceClient = DeepSeekBalanceClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val cacheIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** 手机操控确认/接管的进程内通道（不经 Node / HTTP，Agent 无法伪造）。 */
    private val phoneGate: () -> ai.walnut.app.phone.WalnutBubbleGate? = {
        ai.walnut.app.phone.WalnutPhoneEnv.peek()?.bubbleGate ?: ai.walnut.app.phone.WalnutBubbleGate.shared
    },
) {
    val channels = mutableStateListOf(
        ChannelItem(
            id = "everything",
            name = WalnutStrings.ZH_HANS.channelRootName,
            subtitle = WalnutStrings.ZH_HANS.channelRootSubtitle,
            isRoot = true,
            iconKind = IconKind.Layers,
            iconTint = Color(0xFFD18C72),
        ),
    )

    // Real persisted backend messages only (no fake placeholder rows).
    val messages = mutableStateListOf<ChatMessage>()

    // Older-history paging per channel (scroll-to-top loads the previous page via beforeId).
    val olderHistoryLoadingChannels = mutableStateMapOf<String, Boolean>()
    private val olderHistoryExhaustedChannels = mutableSetOf<String>()

    fun isLoadingOlderHistory(channelId: String): Boolean = olderHistoryLoadingChannels[channelId] == true

    fun loadOlderMessages(channelId: String = activeChannelId) {
        if (channelId.isBlank()) return
        if (isLoadingOlderHistory(channelId) || channelId in olderHistoryExhaustedChannels) return
        val beforeId = messages
            .filter { it.channelId == channelId && it.id > 0L }
            .minOfOrNull { it.id }
            ?: return
        olderHistoryLoadingChannels[channelId] = true
        scope.launch {
            try {
                val page = api.fetchChannelMessages(channelId, beforeId = beforeId, limit = OLDER_HISTORY_PAGE_SIZE)
                if (page.size < OLDER_HISTORY_PAGE_SIZE) {
                    olderHistoryExhaustedChannels.add(channelId)
                }
                mergeHistoricalMessages(page.map { it.toUi(currentStrings) })
                val rawList = page.mapNotNull { it.raw }
                if (rawList.isNotEmpty()) cacheRawMessages(channelId, rawList)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep not-exhausted so the next scroll to top retries.
            } finally {
                olderHistoryLoadingChannels.remove(channelId)
            }
        }
    }

    val activeTasks = mutableStateListOf<ActiveTaskItem>()
    val scheduledTasks = mutableStateListOf<ScheduledTaskItem>()
    val summaries = mutableStateListOf<LivingSummaryItem>()
    val pendingApprovals = mutableStateListOf<PendingApprovalItem>()
    val connectCards = mutableStateListOf<ConnectCardItem>()
    val receipts = mutableStateListOf<ReceiptItem>()
    val resolvingConnectIds = mutableStateMapOf<String, Boolean>()
    val stoppingChannels = mutableStateMapOf<String, Boolean>()

    // Live embedded phone control card states keyed by taskId
    val phoneLiveStates = mutableStateMapOf<String, PhoneLiveCardState>()

    // Channels awaiting the first assistant reply after user send (shows subtle breathing placeholder bubble)
    val awaitingReplyChannels = mutableStateMapOf<String, Long>()
    private val pendingTimeoutJobs = mutableMapOf<String, Job>()
    val sendingChannels = mutableStateMapOf<String, Boolean>()
    private val pendingSendKeys = mutableMapOf<String, Pair<String, String>>()
    private val resolvingApprovalIds = mutableSetOf<String>()

    fun isSendingInChannel(channelId: String): Boolean = sendingChannels[channelId] == true

    // Backend live connection status (single sealed state machine)
    var engineState by mutableStateOf<EngineState>(EngineState.Starting)
        internal set
    var runtimeErrorMessage by mutableStateOf<String?>(WalnutRuntimeController.lastRuntimeError.value)
        internal set
    private var runtimeErrorObserverStarted = false
    var autoOpenApiKeyEditor by mutableStateOf(false)
    val isApiKeyMissing: Boolean
        get() = engineState == EngineState.NeedsApiKey
    private var sseStarted = false
    private var bootstrapJob: Job? = null

    // 当前已加载首屏消息的频道（切换频道时按需拉取）
    private val loadedChannelIds = mutableSetOf<String>()
    private val loadingChannelIds = mutableSetOf<String>()

    // 轻量本地缓存：冷启动先显示上次频道与消息，引擎就绪后再覆盖
    internal var chatCacheLoader: (() -> org.json.JSONObject?)? = null
    internal var chatCacheWriter: ((String) -> Unit)? = null
    private var chatCacheJson: org.json.JSONObject? = null
    private var chatCacheRestored = false
    private val cachedIdsByChannel = mutableMapOf<String, Set<Long>>()
    private var chatCachePersistJob: Job? = null
    private val summarySaveJobs = mutableMapOf<String, Job>()
    private val summaryBaselineSnapshots = mutableMapOf<String, LivingSummaryItem>()
    private val summaryPinJobs = mutableMapOf<String, Job>()
    private val summaryPinBaselines = mutableMapOf<String, Boolean>()
    var summarySaveState by mutableStateOf(SummarySaveState.Saved)
        internal set
    var summaryRollbackSeq by mutableIntStateOf(0)
        internal set
    var todayUsage by mutableStateOf(AppLinkUsage(date = "", tokensUsed = 0L, callsUsed = 0))
        internal set
    var balanceState by mutableStateOf(BalanceUiState())
        internal set
    var showUsageSheet by mutableStateOf(false)
    internal var apiKeyProvider: () -> String = { "" }
    internal var persistLowBalanceThreshold: (Double) -> Unit = {}
    private var lastBalanceCheckAtMs: Long = -1L
    private var balanceJob: Job? = null

    // Primary navigation
    var activeChannelId by mutableStateOf("everything")
    var activeHomeTab by mutableStateOf(HomeTab.Chat)
    var summaryViewMode by mutableStateOf(SummaryViewMode.Grid)
    var displayedCalendarMonth by mutableStateOf(YearMonth.now())
    var selectedCalendarDate by mutableStateOf(LocalDate.now())
    var drawerOpen by mutableStateOf(false)
    val subpageStack = mutableStateListOf<Subpage>()
    var plusDrawerOpen by mutableStateOf(false)
    var contextMenuMsg by mutableStateOf<ChatMessage?>(null)
    var contextMenuAnchorBounds by mutableStateOf<Rect?>(null)
    var contextMenuTouchOffset by mutableStateOf<Offset?>(null)
    var selectTextMsg by mutableStateOf<ChatMessage?>(null)

    fun openContextMenu(msg: ChatMessage, anchorBounds: Rect?, touchOffset: Offset? = null) {
        selectTextMsg = null
        contextMenuMsg = msg
        contextMenuAnchorBounds = anchorBounds
        contextMenuTouchOffset = touchOffset
    }

    fun dismissContextMenu() {
        contextMenuMsg = null
        contextMenuAnchorBounds = null
        contextMenuTouchOffset = null
    }
    var expandedSummary by mutableStateOf<LivingSummaryItem?>(null)
    var expandedTask by mutableStateOf<ActiveTaskItem?>(null)
    var todoFocusTaskId by mutableStateOf<String?>(null)
    var todoFocusSeq by mutableIntStateOf(0)
    var livePhoneTaskId by mutableStateOf<String?>(null)
    var expandedSchedule by mutableStateOf<ScheduledTaskItem?>(null)
    var highlightedMsgId by mutableStateOf<Long?>(null)
    var scrollToMsgId by mutableStateOf<Long?>(null)
    var forceScrollBottomSeq by mutableIntStateOf(0)
    var incomingMsgSeq by mutableIntStateOf(0)
    var toastMessage by mutableStateOf<String?>(null)
    var toastIsError by mutableStateOf(false)
    var toastSeq by mutableIntStateOf(0)

    // Chat & Todo input (channel-scoped text + quote drafts preserved across channel switches)
    var inputText by mutableStateOf("")
    var newTaskText by mutableStateOf("")
    var quoteRef by mutableStateOf<QuoteRef?>(null)
    private val channelInputDrafts = mutableMapOf<String, String>()
    private val channelQuoteDrafts = mutableMapOf<String, QuoteRef?>()
    var drawerSearchQuery by mutableStateOf("")
    val drawerSearchHits = mutableStateListOf<MessageSearchHit>()
    var drawerSearchLoading by mutableStateOf(false)
    private var drawerSearchJob: Job? = null
    private var jumpToMessageJob: Job? = null

    // Settings state
    var phoneControlReady by mutableStateOf(false)
    var crossAppEnabled by mutableStateOf(true)
    var remindersEnabled by mutableStateOf(true)
    var onboardingCompleted by mutableStateOf(true)
    var skipSummaryDeleteConfirm by mutableStateOf(false)

    var selectedLanguage by mutableStateOf(AppLanguage.System)
    private var _currentStrings by mutableStateOf(WalnutStrings.ZH_HANS)
    var currentStrings: WalnutStrings
        get() = _currentStrings
        set(value) {
            val prev = _currentStrings
            if (prev === value) return
            _currentStrings = value
            syncLocalizedState(prev, value)
        }
    var selectedThemeMode by mutableStateOf(ThemeMode.Dark)
    var selectedAccent by mutableStateOf(AccentOption.Apricot)
    var scheduledQuietHours by mutableStateOf(ScheduledQuietHours.DEFAULT)
    private var appContext: Context? = null

    // Locally deleted task ids (tombstones) so deleted tasks do not reappear on sync
    private val deletedTaskIds = mutableSetOf<String>()

    var ambientEnabled by mutableStateOf(false)
    var ambientMode by mutableStateOf(AmbientMode.Passive)
    var ambientBucketCount by mutableIntStateOf(0)
    var ambientConsentGranted by mutableStateOf(false)
    var ambientQwenConfigured by mutableStateOf(false)
    var proactiveVoiceCapability by mutableStateOf(
        ai.walnut.app.settings.resolveProactiveVoiceCapability(
            providerWire = "doubao",
            cloudApiKeyConfigured = false,
            onDeviceModelReady = false,
        ),
    )
    var ambientQwenConnection by mutableStateOf("disconnected")
    var ambientDegradedReason by mutableStateOf("")
    var ambientSocialSessionId by mutableStateOf<String?>(null)

    private fun persistAmbientMode(mode: AmbientMode) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(AMBIENT_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_AMBIENT_MODE, mode.wireValue)
            .apply()
    }

    fun updateAmbientMode(mode: AmbientMode) {
        val ctx = appContext ?: return
        ambientMode = mode
        persistAmbientMode(mode)
        WalnutEventForwarder.syncAmbientMode(mode, enabled = ambientEnabled)
        WalnutAmbientAudioService.updateCurrentMode(ctx, mode)
    }

    fun toggleAmbientMode() {
        updateAmbientMode(ambientMode.toggled())
    }

    /** 写入/撤回云端音频上传授权，并同步到引擎 consents 表。 */
    fun recordQwenAudioConsent(context: Context, granted: Boolean) {
        val app = context.applicationContext ?: context
        ambientConsentGranted = WalnutConsentStore.setQwenAudioConsent(app, granted)
        if (!granted && ambientEnabled && ambientMode == AmbientMode.Tactical) {
            commitAmbientLocal(app, enabled = true, mode = AmbientMode.Passive)
            runCatching { WalnutAmbientAudioService.updateCurrentMode(app, AmbientMode.Passive) }
            scope.launch { runCatching { api.setAmbientMode("passive") } }
        }
        scope.launch {
            runCatching {
                api.setConsent(
                    AmbientConsentPolicy.KEY_QWEN_AUDIO_UPLOAD,
                    AmbientConsentPolicy.CURRENT_VERSION,
                    granted,
                )
            }
        }
    }

    private fun commitAmbientLocal(context: Context, enabled: Boolean, mode: AmbientMode) {
        val app = context.applicationContext ?: context
        ambientEnabled = enabled
        if (enabled && mode != AmbientMode.Off) {
            ambientMode = mode
            persistAmbientMode(mode)
        }
        val nextConfig = WalnutAppLinkStore.loadConfig(app)
            .withListenTargets(ambientListeningEnabled = enabled)
        WalnutAppLinkStore.saveConfig(app, nextConfig)
        WalnutAmbientAudioService.updateCurrentMode(app, ambientMode)
        WalnutAmbientAudioService.syncWithConfig(app, nextConfig)
    }

    /** 刷新当前主动响应能力状态；UI 只消费该能力对象，不直接感知具体提供方实现。 */
    fun refreshProactiveVoiceCapability(context: Context): ai.walnut.app.settings.ProactiveVoiceCapability {
        val app = context.applicationContext ?: context
        val cap = WalnutRuntimeController.getProactiveVoiceCapability(app)
        proactiveVoiceCapability = cap
        ambientQwenConfigured = cap.available
        return cap
    }

    /**
     * 三态模式切换：off / passive 本地立即生效并尽力同步引擎；
     * tactical 先校验当前主动响应能力与必要授权，再建立实时会话，失败时明确回调错误码，不假装已进入主动响应。
     */
    fun applyAmbientMode(
        context: Context,
        enabled: Boolean,
        mode: AmbientMode,
        onError: ((String, String) -> Unit)? = null,
    ) {
        val app = context.applicationContext ?: context
        val cap = refreshProactiveVoiceCapability(app)
        if (enabled && mode == AmbientMode.Tactical) {
            if (!cap.available) {
                val code = cap.unavailableReason?.errorCode ?: "PROACTIVE_UNAVAILABLE"
                onError?.invoke(code, "当前主动响应能力未就绪")
                return
            }
            if (cap.requiresCloudAudioConsent && !ambientConsentGranted) {
                onError?.invoke("CONSENT_REQUIRED", "开启主动响应前，需要先同意云端音频授权")
                return
            }
        }
        scope.launch {
            val wire = if (!enabled) "off" else mode.wireValue
            if (enabled && mode == AmbientMode.Tactical) {
                try {
                    if (cap.requiresCloudAudioConsent) {
                        api.setConsent(
                            AmbientConsentPolicy.KEY_QWEN_AUDIO_UPLOAD,
                            AmbientConsentPolicy.CURRENT_VERSION,
                            true,
                        )
                    }
                    val status = api.setAmbientMode("tactical")
                    withContext(mainDispatcher) {
                        ambientQwenConnection = status.qwenConnection ?: ambientQwenConnection
                        ambientDegradedReason = status.degradedReason.orEmpty()
                        ambientSocialSessionId = status.socialSessionId
                        status.consentGranted?.let { ambientConsentGranted = it }
                        commitAmbientLocal(app, true, AmbientMode.Tactical)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val code = (e as? WalnutApiException)?.code ?: "ENGINE_UNAVAILABLE"
                    val msg = (e as? WalnutApiException)?.errorMessage ?: (e.message ?: "")
                    withContext(mainDispatcher) { onError?.invoke(code, msg) }
                }
                return@launch
            }
            withContext(mainDispatcher) { commitAmbientLocal(app, enabled, mode) }
            runCatching { api.setAmbientMode(wire) }.onSuccess { status ->
                withContext(mainDispatcher) { applyAmbientStatusDto(status) }
            }
        }
    }

    private fun applyAmbientStatusDto(status: ai.walnut.app.data.ServerAmbientStatusDto) {
        status.mode?.let { raw ->
            val parsed = AmbientMode.parse(raw)
            if (parsed == AmbientMode.Off) {
                ambientEnabled = false
            } else if (parsed != AmbientMode.Off) {
                ambientMode = parsed
                persistAmbientMode(parsed)
            }
        }
        status.bucketCount?.let { ambientBucketCount = it.coerceAtLeast(0) }
        status.consentGranted?.let { ambientConsentGranted = it }
        status.qwenConfigured?.let { ambientQwenConfigured = it }
        status.qwenConnection?.let { ambientQwenConnection = it }
        status.degradedReason?.let { ambientDegradedReason = it }
        status.socialSessionId?.let { ambientSocialSessionId = it }
    }

    private fun applyAmbientStatusJson(obj: JSONObject) {
        obj.optString("mode", "").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val parsed = AmbientMode.parse(raw)
            if (parsed == AmbientMode.Off) {
                ambientEnabled = false
            } else {
                ambientMode = parsed
                persistAmbientMode(parsed)
            }
        }
        if (obj.has("bucketCount") && !obj.isNull("bucketCount")) {
            ambientBucketCount = obj.optInt("bucketCount", ambientBucketCount).coerceAtLeast(0)
        }
        if (obj.has("consentGranted") && !obj.isNull("consentGranted")) {
            ambientConsentGranted = obj.optBoolean("consentGranted", ambientConsentGranted)
        }
        if (obj.has("qwenConfigured") && !obj.isNull("qwenConfigured")) {
            ambientQwenConfigured = obj.optBoolean("qwenConfigured", ambientQwenConfigured)
        }
        obj.optString("qwenConnection", "").trim().takeIf { it.isNotEmpty() }?.let { ambientQwenConnection = it }
        if (obj.has("degradedReason")) {
            ambientDegradedReason = obj.optString("degradedReason", "").orEmpty()
        }
        obj.optString("socialSessionId", "").trim().takeIf { it.isNotEmpty() }?.let { ambientSocialSessionId = it }
    }

    private fun syncLocalizedState(prevStrings: WalnutStrings, nextStrings: WalnutStrings) {
        for (i in channels.indices) {
            val ch = channels[i]
            if (ch.id == "everything") {
                val isDefaultName = ch.name.isBlank() ||
                    ch.name.equals("Everything", ignoreCase = true) ||
                    ch.name == prevStrings.channelRootName
                val isDefaultSub = ch.subtitle.isBlank() ||
                    ch.subtitle == prevStrings.channelRootSubtitle
                channels[i] = ch.copy(
                    name = if (isDefaultName) nextStrings.channelRootName else ch.name,
                    subtitle = if (isDefaultSub) nextStrings.channelRootSubtitle else ch.subtitle,
                )
            }
        }
        for (i in activeTasks.indices) {
            val t = activeTasks[i]
            activeTasks[i] = t.copy(statusLabel = nextStrings.taskStatusLabel(t.rawStatus))
        }
    }

    fun loadPersistedPreferences(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        selectedLanguage = AppLanguage.current(context)
        currentStrings = WalnutStrings.forLanguage(AppLanguage.resolved(context, selectedLanguage))
        syncLocalizedState(WalnutStrings.ZH_HANS, currentStrings)
        selectedThemeMode = WalnutPreferences.getThemeMode(context)
        selectedAccent = WalnutPreferences.getAccent(context)
        scheduledQuietHours = WalnutPreferences.getScheduledQuietHours(context)
        crossAppEnabled = WalnutPreferences.getCrossAppEnabled(context)
        remindersEnabled = WalnutPreferences.getRemindersEnabled(context)
        onboardingCompleted = WalnutPreferences.isOnboardingCompleted(context)
        skipSummaryDeleteConfirm = WalnutPreferences.getSkipSummaryDeleteConfirm(context)
        apiKeyProvider = { WalnutRuntimeController.getApiKey(app) }
        chatCacheLoader = { WalnutChatCache.load(app) }
        chatCacheWriter = { text -> WalnutChatCache.save(app, text) }
        restoreCachedChatSync()
        persistLowBalanceThreshold = { WalnutPreferences.setLowBalanceThreshold(app, it) }
        balanceState = balanceState.copy(threshold = WalnutPreferences.getLowBalanceThreshold(app))
        ambientEnabled = WalnutAppLinkStore.loadConfig(app).ambientListeningEnabled
        val savedAmbient = app.getSharedPreferences(AMBIENT_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AMBIENT_MODE, null)
        if (!savedAmbient.isNullOrBlank()) {
            ambientMode = AmbientMode.parse(savedAmbient)
        }
        ambientConsentGranted = WalnutConsentStore.hasQwenAudioConsent(app)
        val initialCap = refreshProactiveVoiceCapability(app)
        if (!initialCap.available && ambientMode == AmbientMode.Tactical) {
            ambientMode = AmbientMode.Passive
            persistAmbientMode(AmbientMode.Passive)
        }
        val deletedPrefs = app.getSharedPreferences(AMBIENT_PREFS_NAME, Context.MODE_PRIVATE)
        deletedTaskIds.clear()
        deletedTaskIds.addAll(deletedPrefs.getStringSet(KEY_DELETED_TASK_IDS, emptySet()).orEmpty())
        WalnutAmbientAudioService.updateCurrentMode(app, ambientMode)
        WalnutNoticeListenerService.syncBinding(context, true)
    }

    fun updateCrossAppEnabled(context: Context, enabled: Boolean) {
        crossAppEnabled = enabled
        WalnutPreferences.setCrossAppEnabled(context, enabled)
    }

    fun updateRemindersEnabled(context: Context, enabled: Boolean) {
        remindersEnabled = enabled
        WalnutPreferences.setRemindersEnabled(context, enabled)
    }

    fun completeOnboarding(context: Context) {
        onboardingCompleted = true
        WalnutPreferences.setOnboardingCompleted(context, true)
    }

    fun updateSkipSummaryDeleteConfirm(context: Context, skip: Boolean) {
        skipSummaryDeleteConfirm = skip
        WalnutPreferences.setSkipSummaryDeleteConfirm(context, skip)
    }

    fun updateLanguage(context: Context, language: AppLanguage) {
        val nextStrings = WalnutStrings.forLanguage(AppLanguage.resolved(context, language))
        selectedLanguage = language
        currentStrings = nextStrings
        AppLanguage.set(context, language)
        WalnutNotifications.ensureChannels(context, nextStrings)
    }

    fun updateThemeMode(context: Context, mode: ThemeMode) {
        selectedThemeMode = mode
        WalnutPreferences.setThemeMode(context, mode)
    }

    fun updateAccent(context: Context, accent: AccentOption) {
        selectedAccent = accent
        WalnutPreferences.setAccent(context, accent)
    }

    fun updateScheduledQuietHours(context: Context, hours: ScheduledQuietHours) {
        scheduledQuietHours = hours
        WalnutPreferences.setScheduledQuietHours(context, hours)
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
                    time = currentStrings.justNow,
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

    val visibleSchedules: List<ScheduledTaskItem>
        get() = if (activeChannelId == "everything") scheduledTasks else scheduledTasks.filter { it.channelId == activeChannelId }

    val visibleNeedsInputTasks: List<ActiveTaskItem>
        get() = visibleTasks.filter { it.rawStatus == "needs_input" }

    val openTaskCount: Int
        get() = visibleTasks.count { it.rawStatus == "needs_input" || it.rawStatus == "ready" || it.rawStatus == "failed" }

    val runningTaskCount: Int
        get() = visibleTasks.count { it.rawStatus == "working" || it.rawStatus == "queued" }

    val visibleSummaries: List<LivingSummaryItem>
        get() = if (activeChannelId == "everything") summaries else summaries.filter { it.channelId == activeChannelId }

    val visiblePendingApprovals: List<PendingApprovalItem>
        get() = if (activeChannelId == "everything") {
            pendingApprovals
        } else {
            pendingApprovals.filter { it.channelId.isNullOrBlank() || it.channelId == activeChannelId }
        }

    val visibleConnectCards: List<ConnectCardItem>
        get() = if (activeChannelId == "everything") {
            connectCards
        } else {
            connectCards.filter { it.channelId.isNullOrBlank() || it.channelId == activeChannelId }
        }

    val visiblePendingConnectCards: List<ConnectCardItem>
        get() = visibleConnectCards.filter { it.status.isBlank() || it.status == "pending" }

    val visibleReceipts: List<ReceiptItem>
        get() = if (activeChannelId == "everything") {
            receipts
        } else {
            receipts.filter { it.channelId.isBlank() || it.channelId == activeChannelId }
        }

    /** 消息与处理回执按时间合并后的聊天流（同一毫秒时消息在前、回执在后）。 */
    val visibleChatFlow: List<ChatFlowEntry>
        get() {
            val msgs = visibleMessages.map { ChatFlowEntry.Message(it) }
            val rs = visibleReceipts.map { ChatFlowEntry.Receipt(it) }
            return (msgs + rs).sortedWith(
                compareBy<ChatFlowEntry> { it.timestampMs }
                    .thenBy { if (it is ChatFlowEntry.Message) 0 else 1 },
            )
        }

    fun isResolvingConnect(connectId: String): Boolean = resolvingConnectIds[connectId] == true

    fun isStoppingChannel(channelId: String): Boolean = stoppingChannels[channelId] == true

    /**
     * 跨频道 / 跨 Tab / 子页面防错过提醒：
     * 当用户不在待处理项所在的聊天视图时，在全局顶层透出高优先级待介入提醒。
     */
    val globalAttentionBanner: GlobalAttentionItem?
        get() {
            val isOnChatTab = currentSubpage == null && activeHomeTab == HomeTab.Chat

            // 1. 最高优先级：待审批（不在当前聊天页，或属于其他频道）
            val hiddenApprovals = if (!isOnChatTab) {
                pendingApprovals.toList()
            } else if (activeChannelId == "everything") {
                emptyList()
            } else {
                pendingApprovals.filter { !it.channelId.isNullOrBlank() && it.channelId != activeChannelId }
            }
            hiddenApprovals.firstOrNull()?.let { apr ->
                val chName = channels.firstOrNull { it.id == apr.channelId }?.name
                val prefix = if (!chName.isNullOrBlank()) "「$chName」" else ""
                val titleText = apr.title.ifBlank { currentStrings.chatApprovalRequestTitle }
                return GlobalAttentionItem(
                    kind = GlobalAttentionKind.Approval,
                    title = "${prefix}有操作待审批",
                    subtitle = titleText,
                    channelId = apr.channelId,
                    taskId = apr.taskId,
                    createdAtMs = apr.createdAt,
                    totalCount = hiddenApprovals.size,
                )
            }

            // 2. 次优先级：手机操控待确认 / 接管
            val attentionPhoneStates = phoneLiveStates.values.filter { it.needsAttention }
            val hiddenPhone = attentionPhoneStates.firstOrNull { st ->
                if (!isOnChatTab) {
                    true
                } else if (activeChannelId == "everything") {
                    false
                } else {
                    val taskChannel = activeTasks.firstOrNull { it.id == st.taskId }?.channelId
                    !taskChannel.isNullOrBlank() && taskChannel != activeChannelId
                }
            }
            if (hiddenPhone != null) {
                val task = activeTasks.firstOrNull { it.id == hiddenPhone.taskId }
                val chName = channels.firstOrNull { it.id == task?.channelId }?.name
                val prefix = if (!chName.isNullOrBlank()) "「$chName」" else ""
                val label = if (hiddenPhone.status == "handoff" || !hiddenPhone.handoffReason.isNullOrBlank()) {
                    "手机操控需要你接管"
                } else {
                    "手机操控待确认"
                }
                return GlobalAttentionItem(
                    kind = GlobalAttentionKind.PhoneAttention,
                    title = "$prefix$label",
                    subtitle = hiddenPhone.pendingPrompt?.reason?.ifBlank { hiddenPhone.pendingPrompt.action }
                        ?: hiddenPhone.handoffReason
                        ?: task?.title
                        ?: hiddenPhone.appName.ifBlank { "点击查看" },
                    channelId = task?.channelId,
                    taskId = hiddenPhone.taskId,
                    totalCount = attentionPhoneStates.size,
                )
            }

            // 3. 第三优先级：后台任务 needs_input（等你做决定）
            val hiddenNeedsInput = if (!isOnChatTab) {
                activeTasks.filter { it.rawStatus == "needs_input" }
            } else if (activeChannelId == "everything") {
                emptyList()
            } else {
                activeTasks.filter { it.rawStatus == "needs_input" && it.channelId != activeChannelId }
            }
            hiddenNeedsInput.firstOrNull()?.let { task ->
                val chName = channels.firstOrNull { it.id == task.channelId }?.name
                val prefix = if (!chName.isNullOrBlank()) "「$chName」" else ""
                return GlobalAttentionItem(
                    kind = GlobalAttentionKind.TaskNeedsInput,
                    title = "${prefix}有任务等你拍板",
                    subtitle = task.questionText?.ifBlank { task.title } ?: task.title,
                    channelId = task.channelId,
                    taskId = task.id,
                    totalCount = hiddenNeedsInput.size,
                )
            }

            return null
        }

    fun jumpToAttention(item: GlobalAttentionItem) {
        subpageStack.clear()
        activeHomeTab = HomeTab.Chat
        drawerOpen = false
        val targetChannel = item.channelId?.takeIf { cid -> channels.any { it.id == cid } }
        if (targetChannel != null && targetChannel != activeChannelId) {
            selectChannel(targetChannel)
        }
        forceScrollBottomSeq++
    }

    fun findMessageById(id: Long): ChatMessage? = messages.firstOrNull { it.id == id }

    fun showToast(msg: String, isError: Boolean = false) {
        toastMessage = msg
        toastIsError = isError
        toastSeq++
    }

    fun restartBackendSync() {
        engineState = EngineState.Starting
        startBackendSync(forceRestart = true)
    }

    fun startBackendSync(forceRestart: Boolean = false) {
        if (!runtimeErrorObserverStarted) {
            runtimeErrorObserverStarted = true
            scope.launch(mainDispatcher) {
                WalnutRuntimeController.lastRuntimeError.collect { errMsg ->
                    runtimeErrorMessage = errMsg
                    if (!errMsg.isNullOrBlank() && engineState == EngineState.Starting) {
                        engineState = EngineState.Offline
                    }
                }
            }
        }
        restoreCachedChat()

        // 1. 等待机内 Node/DSH 引擎冷启动完成并拉取初始快照（未连接或重启时允许触发重试）
        if (forceRestart || engineState == EngineState.Starting || engineState == EngineState.Offline) {
            engineState = EngineState.Starting
            bootstrapJob?.cancel()
            bootstrapJob = scope.launch(mainDispatcher) {
                val attempts = bootstrapRetryCount.coerceAtLeast(1)
                repeat(attempts) { attempt ->
                    if (syncInitialState(showConnectToast = true)) return@launch
                    if (attempt < attempts - 1) {
                        delay(bootstrapRetryDelayMs)
                    }
                }
                if (engineState == EngineState.Starting) {
                    engineState = EngineState.Offline
                }
            }
        }

        if (sseStarted) return
        sseStarted = true

        // 2. 启动持久 SSE 实时推送
        scope.launch(mainDispatcher) {
            api.listenEvents(
                onConnected = {
                    scope.launch(mainDispatcher) {
                        handleSseConnected()
                    }
                },
                onDisconnected = {
                    scope.launch(mainDispatcher) {
                        handleSseDisconnected()
                    }
                },
                onEvent = { eventType, payload ->
                    scope.launch(mainDispatcher) {
                        handleSseEvent(eventType, payload)
                    }
                },
            )
        }
    }

    private data class CachedChat(
        val raw: org.json.JSONObject,
        val channels: List<ServerChannelDto>,
        val byChannel: Map<String, List<ServerMessageDto>>,
        val idsByChannel: Map<String, Set<Long>>,
    )

    private fun parseCachedChat(raw: org.json.JSONObject): CachedChat {
        val chs = WalnutApiClient.parseChannels(raw.optJSONArray("channels"))
        val byChannel = mutableMapOf<String, List<ServerMessageDto>>()
        val idsByChannel = mutableMapOf<String, Set<Long>>()
        val msgObj = raw.optJSONObject("messagesByChannel") ?: org.json.JSONObject()
        for (ch in chs) {
            val msgs = WalnutApiClient.parseMessages(msgObj.optJSONArray(ch.id))
            byChannel[ch.id] = msgs
            idsByChannel[ch.id] = msgs.map { it.id }.toSet()
        }
        return CachedChat(raw, chs, byChannel, idsByChannel)
    }

    private fun applyCachedChat(parsed: CachedChat) {
        if (messages.isNotEmpty() || engineState != EngineState.Starting) return
        if (parsed.channels.isEmpty()) return
        chatCacheJson = parsed.raw
        cachedIdsByChannel.clear()
        cachedIdsByChannel.putAll(parsed.idsByChannel)
        channels.clear()
        channels.addAll(parsed.channels.map { it.toUi(currentStrings) })
        if (channels.none { it.id == activeChannelId } && channels.isNotEmpty()) {
            activeChannelId = channels.first().id
        }
        val cachedMsgs = parsed.byChannel[activeChannelId].orEmpty()
        for (dto in cachedMsgs) {
            upsertMessage(dto.toUi(currentStrings))
        }
        restoreCachedReceipts(parsed.raw)
        if (cachedMsgs.isNotEmpty()) {
            loadedChannelIds.add(activeChannelId)
        }
    }

    /** 首帧前同步恢复缓存，保证打开应用第一屏就带历史记录。 */
    internal fun restoreCachedChatSync() {
        if (chatCacheRestored) return
        val loader = chatCacheLoader ?: return
        chatCacheRestored = true
        if (messages.isNotEmpty() || engineState != EngineState.Starting) return
        val raw = runCatching { loader() }.getOrNull() ?: return
        val parsed = runCatching { parseCachedChat(raw) }.getOrNull() ?: return
        applyCachedChat(parsed)
    }

    private fun restoreCachedChat() {
        if (chatCacheRestored) return
        val loader = chatCacheLoader ?: return
        chatCacheRestored = true
        scope.launch(mainDispatcher) {
            val parsed = withContext(cacheIoDispatcher) {
                val raw = runCatching { loader() }.getOrNull() ?: return@withContext null
                runCatching { parseCachedChat(raw) }.getOrNull()
            } ?: return@launch
            withContext(mainDispatcher) {
                applyCachedChat(parsed)
            }
        }
    }

    private fun restoreCachedReceipts(raw: org.json.JSONObject) {
        if (receipts.isNotEmpty()) return
        val arr = raw.optJSONArray("receipts") ?: return
        val restored = ArrayList<ReceiptItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val tone = runCatching { ReceiptTone.valueOf(o.optString("tone", "Muted")) }.getOrDefault(ReceiptTone.Muted)
            val id = o.optString("id", "")
            if (id.isBlank()) continue
            restored.add(
                ReceiptItem(
                    id = id,
                    channelId = o.optString("channelId", ""),
                    timestampMs = o.optLong("timestampMs", 0L),
                    tone = tone,
                    icon = o.optString("icon", "—"),
                    subject = o.optString("subject", ""),
                    result = o.optString("result", ""),
                    actionLabel = o.optString("actionLabel", "").takeIf { it.isNotBlank() },
                    actionKind = o.optString("actionKind", "").takeIf { it.isNotBlank() },
                    actionRef = o.optString("actionRef", "").takeIf { it.isNotBlank() },
                ),
            )
        }
        receipts.addAll(restored)
    }

    private fun cacheReceipts() {
        if (chatCacheWriter == null && chatCacheLoader == null) return
        val cache = ensureChatCache()
        val arr = org.json.JSONArray()
        for (r in receipts.takeLast(MAX_CACHED_RECEIPTS)) {
            arr.put(
                org.json.JSONObject()
                    .put("id", r.id)
                    .put("channelId", r.channelId)
                    .put("timestampMs", r.timestampMs)
                    .put("tone", r.tone.name)
                    .put("icon", r.icon)
                    .put("subject", r.subject)
                    .put("result", r.result)
                    .put("actionLabel", r.actionLabel.orEmpty())
                    .put("actionKind", r.actionKind.orEmpty())
                    .put("actionRef", r.actionRef.orEmpty()),
            )
        }
        cache.put("receipts", arr)
        scheduleChatCachePersist()
    }

    private fun upsertReceipt(receipt: ReceiptItem) {
        val idx = receipts.indexOfFirst { it.id == receipt.id }
        if (idx >= 0) receipts[idx] = receipt else receipts.add(receipt)
        if (receipts.size > MAX_CACHED_RECEIPTS) {
            val drop = receipts.take(receipts.size - MAX_CACHED_RECEIPTS).map { it.id }.toSet()
            receipts.removeAll { it.id in drop }
        }
        cacheReceipts()
    }

    private fun ensureChatCache(): org.json.JSONObject {
        val existing = chatCacheJson
        if (existing != null) return existing
        val cache = org.json.JSONObject()
        cache.put("messagesByChannel", org.json.JSONObject())
        chatCacheJson = cache
        return cache
    }

    private fun ensureCacheChannels() {
        if (chatCacheWriter == null && chatCacheLoader == null) return
        val cache = ensureChatCache()
        val arr = org.json.JSONArray()
        for (ch in channels) {
            arr.put(
                org.json.JSONObject()
                    .put("id", ch.id)
                    .put("name", ch.name)
                    .put("description", ch.subtitle)
                    .put("isRoot", ch.isRoot),
            )
        }
        cache.put("channels", arr)
        if (!cache.has("messagesByChannel")) {
            cache.put("messagesByChannel", org.json.JSONObject())
        }
        scheduleChatCachePersist()
    }

    private fun cacheRawMessages(channelId: String, rawMessages: List<org.json.JSONObject>) {
        if (channelId.isBlank() || rawMessages.isEmpty()) return
        if (chatCacheWriter == null && chatCacheLoader == null) return
        val cache = ensureChatCache()
        val byChannel = cache.optJSONObject("messagesByChannel")
            ?: org.json.JSONObject().also { cache.put("messagesByChannel", it) }
        val existing = byChannel.optJSONArray(channelId) ?: org.json.JSONArray()
        val mergedById = LinkedHashMap<Long, org.json.JSONObject>()
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id > 0L) mergedById[id] = item
        }
        for (raw in rawMessages) {
            val id = raw.optLong("id", 0L)
            if (id > 0L) mergedById[id] = raw
        }
        val sorted = mergedById.entries.sortedBy { it.key }.takeLast(CACHED_CHANNEL_MESSAGES)
        val out = org.json.JSONArray()
        for ((_, item) in sorted) out.put(item)
        byChannel.put(channelId, out)
        scheduleChatCachePersist()
    }

    private fun scheduleChatCachePersist() {
        val writer = chatCacheWriter ?: return
        chatCachePersistJob?.cancel()
        chatCachePersistJob = scope.launch(mainDispatcher) {
            delay(300L)
            val text = chatCacheJson?.toString() ?: return@launch
            withContext(cacheIoDispatcher) {
                runCatching { writer(text) }
            }
        }
    }

    private fun adoptFreshChannelCache(channelId: String, incoming: List<ServerMessageDto>) {
        val cachedIds = cachedIdsByChannel.remove(channelId)
        if (!cachedIds.isNullOrEmpty() && incoming.isNotEmpty()) {
            val freshIds = incoming.map { it.id }.toSet()
            val minFresh = freshIds.min()
            val staleIds = cachedIds.filter { it >= minFresh && it !in freshIds }
            if (staleIds.isNotEmpty()) {
                messages.removeAll { it.channelId == channelId && it.id in staleIds }
                pruneCachedMessages(channelId, staleIds)
            }
        }
        val rawList = incoming.mapNotNull { it.raw }
        if (rawList.isNotEmpty()) {
            ensureCacheChannels()
            cacheRawMessages(channelId, rawList)
        }
    }

    private fun pruneCachedMessages(channelId: String, staleIds: Collection<Long>) {
        if (chatCacheWriter == null && chatCacheLoader == null) return
        val cache = chatCacheJson ?: return
        val byChannel = cache.optJSONObject("messagesByChannel") ?: return
        val existing = byChannel.optJSONArray(channelId) ?: return
        val kept = org.json.JSONArray()
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            if (item.optLong("id", 0L) !in staleIds) kept.put(item)
        }
        byChannel.put(channelId, kept)
        scheduleChatCachePersist()
    }

    internal suspend fun handleSseConnected() {
        if (engineState == EngineState.Starting || engineState == EngineState.Offline) {
            val showConnectToast = engineState == EngineState.Starting && bootstrapJob?.isActive == true
            if (syncInitialState(showConnectToast = showConnectToast)) {
                bootstrapJob?.cancel()
            }
        }
        runCatching { api.fetchAmbientStatus() }.getOrNull()?.let { dto ->
            withContext(mainDispatcher) { applyAmbientStatusDto(dto) }
        }
    }

    internal fun handleSseDisconnected() {
        if (engineState != EngineState.Starting) {
            engineState = EngineState.Offline
        }
    }

    private suspend fun syncInitialState(showConnectToast: Boolean): Boolean {
        val runtime = try {
            api.fetchRuntime()
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            null
        } catch (_: Exception) {
            null
        } ?: return false

        val channelsPayload = try {
            api.fetchChannels()
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            null
        } catch (_: Exception) {
            null
        } ?: return false

        val targetChannel = withContext(mainDispatcher) {
            applyChannels(channelsPayload)
            activeChannelId
        }

        val firstPage = try {
            api.fetchChannelMessagesPage(targetChannel, limit = FIRST_PAGE_MESSAGES)
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            null
        } catch (_: Exception) {
            null
        } ?: return false

        val (approvals, connects, tasksPage) = coroutineScope {
            val approvalsDeferred = async {
                try {
                    api.fetchApprovals()
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    null
                } catch (_: Exception) {
                    null
                }
            }
            val connectsDeferred = async {
                try {
                    api.fetchPendingConnects()
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    null
                } catch (_: Exception) {
                    null
                }
            }
            val tasksDeferred = async {
                try {
                    api.fetchTasks(limit = FIRST_PAGE_TASKS)
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    null
                } catch (_: Exception) {
                    null
                }
            }
            Triple(approvalsDeferred.await(), connectsDeferred.await(), tasksDeferred.await())
        }

        return withContext(mainDispatcher) {
            applyChannelMessages(targetChannel, firstPage.messages)
            adoptFreshChannelCache(targetChannel, firstPage.messages)
            approvals?.let { applyApprovals(it) }
            connects?.let { applyConnectCards(it) }
            tasksPage?.let { applyTasksPage(it.tasks) }
            WalnutRuntimeController.clearRuntimeError()
            runtimeErrorMessage = null
            val nextState = resolveEngineStateFromBootstrap(runtime.mode, runtime.configured)
            engineState = nextState
            if (showConnectToast && nextState == EngineState.Ready) {
                showToast(currentStrings.engineReadyToast(currentStrings.engineLabelDeepSeek))
            }
            syncAmbientStatusFromEngine()
            refreshTodayUsage()
            if (nextState == EngineState.Ready) {
                refreshBalance()
            }
            true
        }
    }

    private fun applyChannels(payload: ChannelsPayload) {
        channels.clear()
        channels.addAll(payload.channels.map { it.toUi(currentStrings) })
        if (channels.none { it.id == activeChannelId } && channels.isNotEmpty()) {
            activeChannelId = channels.first().id
        }
        val validChannelIds = channels.map { it.id }.toSet()
        messages.removeAll { it.channelId !in validChannelIds }
        loadedChannelIds.retainAll(validChannelIds)
        applyRunningChannels(payload.runningChannels)
        ensureCacheChannels()
    }

    private fun applyRunningChannels(runningChannels: List<String>) {
        val activeRunning = runningChannels.toSet()
        for (cid in awaitingReplyChannels.keys.toList()) {
            if (cid !in activeRunning) {
                clearAwaitingReply(cid)
            }
        }
        for (cid in activeRunning) {
            markAwaitingReply(cid)
        }
    }

    private fun applyChannelMessages(
        channelId: String,
        incoming: List<ServerMessageDto>,
    ) {
        for (dto in incoming) {
            upsertMessage(dto.toUi(currentStrings))
        }
        loadedChannelIds.add(channelId)
        val rawList = incoming.mapNotNull { it.raw }
        if (rawList.isNotEmpty()) cacheRawMessages(channelId, rawList)
        val boundTaskIds = messages
            .filter { it.channelId == channelId }
            .mapNotNull { (it as? ChatMessage.AiPlain)?.phoneTaskId }
            .distinct()
        for (tid in boundTaskIds) {
            if (!phoneLiveStates.containsKey(tid)) refreshPhoneState(tid)
        }
    }

    private fun applyApprovals(incoming: List<ServerApprovalDto>) {
        pendingApprovals.clear()
        pendingApprovals.addAll(
            incoming
                .filter { it.status == "pending" || it.status.isBlank() }
                .map { it.toUi() },
        )
    }

    private fun applyConnectCards(incoming: List<ServerConnectCardDto>) {
        connectCards.clear()
        connectCards.addAll(
            incoming
                .filter { it.status == "pending" || it.status.isBlank() }
                .map { it.toUi() },
        )
    }

    private fun applyTasksPage(incoming: List<ServerTaskDto>) {
        activeTasks.clear()
        activeTasks.addAll(
            incoming
                .filter { it.id !in deletedTaskIds }
                .map { it.toUi(currentStrings) },
        )
    }

    private fun applySchedules(incoming: List<ServerScheduleDto>) {
        scheduledTasks.clear()
        scheduledTasks.addAll(incoming.map { it.toUi() })
        expandedSchedule?.let { cur ->
            expandedSchedule = scheduledTasks.firstOrNull { it.id == cur.id }
        }
    }

    private fun applySummaries(incoming: List<ServerSummaryDto>) {
        summarySaveJobs.values.forEach { it.cancel() }
        summarySaveJobs.clear()
        summaryBaselineSnapshots.clear()
        summaryPinJobs.values.forEach { it.cancel() }
        summaryPinJobs.clear()
        summaryPinBaselines.clear()
        summarySaveState = SummarySaveState.Saved
        summaries.clear()
        summaries.addAll(incoming.map { it.toUi(currentStrings) })
    }

    fun refreshTasks() {
        scope.launch {
            val page = try {
                api.fetchTasks(limit = 50)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            withContext(mainDispatcher) { applyTasksPage(page.tasks) }
        }
    }

    fun refreshSchedules() {
        scope.launch {
            val list = try {
                api.fetchSchedules()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            withContext(mainDispatcher) { applySchedules(list) }
        }
    }

    fun refreshSummaries() {
        scope.launch {
            val page = try {
                api.fetchSummaries(limit = 20)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            withContext(mainDispatcher) { applySummaries(page.summaries) }
        }
    }

    fun selectHomeTab(tab: HomeTab) {
        activeHomeTab = tab
        if (tab != HomeTab.Todo) {
            expandedTask = null
            todoFocusTaskId = null
            livePhoneTaskId = null
        }
        if (engineState != EngineState.Ready) return
        when (tab) {
            HomeTab.Todo -> {
                refreshTasks()
                refreshSchedules()
            }
            HomeTab.Summary -> refreshSummaries()
            HomeTab.Chat -> Unit
        }
    }

    private fun ensureChannelMessagesLoaded(channelId: String) {
        if (channelId in loadedChannelIds || channelId in loadingChannelIds) return
        loadingChannelIds.add(channelId)
        scope.launch {
            try {
                val page = try {
                    api.fetchChannelMessagesPage(channelId, limit = FIRST_PAGE_MESSAGES)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return@launch
                withContext(mainDispatcher) {
                    if (channels.any { it.id == channelId }) {
                        applyChannelMessages(channelId, page.messages)
                    }
                }
            } finally {
                loadingChannelIds.remove(channelId)
            }
        }
    }

    private fun syncAmbientStatusFromEngine() {
        scope.launch(mainDispatcher) {
            val dto = runCatching { api.fetchAmbientStatus() }.getOrNull() ?: return@launch
            applyAmbientStatusDto(dto)
        }
    }

    fun refreshTodayUsage(fallbackReader: (suspend () -> AppLinkUsage?)? = null) {
        scope.launch(mainDispatcher) {
            val remote = runCatching { api.fetchUsage() }.getOrNull()
            val resolved = remote ?: runCatching { fallbackReader?.invoke() }.getOrNull()
            if (resolved != null) {
                todayUsage = resolved
            }
        }
    }

    fun refreshBalance(force: Boolean = false, explicitApiKey: String? = null) {
        val key = (explicitApiKey ?: apiKeyProvider()).trim()
        if (key.isEmpty()) {
            balanceJob?.cancel()
            lastBalanceCheckAtMs = -1L
            balanceState = balanceState.copy(
                status = BalanceStatus.NoKey,
                balance = null,
                loading = false,
                bannerDismissed = false,
            )
            return
        }
        val now = clockMs()
        if (!force &&
            lastBalanceCheckAtMs >= 0L &&
            (now - lastBalanceCheckAtMs) < 60_000L &&
            balanceState.status != BalanceStatus.NoKey
        ) {
            return
        }
        lastBalanceCheckAtMs = now
        balanceState = balanceState.copy(
            loading = true,
            status = if (balanceState.balance == null) BalanceStatus.Loading else balanceState.status,
        )
        balanceJob?.cancel()
        balanceJob = scope.launch(mainDispatcher) {
            when (val res = balanceClient.fetchBalance(key)) {
                is BalanceResult.Ok -> {
                    balanceState = balanceState.copy(
                        status = BalanceStatus.Ok,
                        balance = res.balance,
                        loading = false,
                    )
                }
                BalanceResult.InvalidKey -> {
                    balanceState = balanceState.copy(
                        status = BalanceStatus.InvalidKey,
                        balance = null,
                        loading = false,
                    )
                }
                BalanceResult.Unavailable -> {
                    balanceState = balanceState.copy(
                        status = if (balanceState.balance != null) BalanceStatus.Ok else BalanceStatus.Unavailable,
                        loading = false,
                    )
                }
            }
        }
    }

    fun setLowBalanceThreshold(threshold: Double) {
        val safe = threshold.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        persistLowBalanceThreshold(safe)
        balanceState = balanceState.copy(threshold = safe, bannerDismissed = false)
    }

    fun dismissLowBalanceBanner() {
        balanceState = balanceState.copy(bannerDismissed = true)
    }

    fun openUsageSheet(fallbackUsageReader: (suspend () -> AppLinkUsage?)? = null) {
        showUsageSheet = false
        openSubpage(Subpage.UsageBalance)
        refreshTodayUsage(fallbackUsageReader)
        refreshBalance(force = true)
    }

    private fun clearAwaitingReply(channelId: String) {
        awaitingReplyChannels.remove(channelId)
        pendingTimeoutJobs.remove(channelId)?.cancel()
    }

    private fun markAwaitingReply(channelId: String) {
        awaitingReplyChannels[channelId] = System.currentTimeMillis()
        pendingTimeoutJobs.remove(channelId)?.cancel()
        pendingTimeoutJobs[channelId] = scope.launch(mainDispatcher) {
            delay(300_000L)
            if (awaitingReplyChannels.remove(channelId) != null) {
                val now = System.currentTimeMillis()
                upsertMessage(
                    ChatMessage.AiPlain(
                        id = -now,
                        channelId = channelId,
                        time = WalnutApiClient.formatShortTime(now, currentStrings),
                        text = "等待回复超时，可能遇到网络中断或模型响应过慢，请重试。",
                        isError = true,
                        errorCode = "CLIENT_TIMEOUT",
                        errorDetail = "5 分钟内未收到回复事件",
                        retryable = true,
                        actionHint = "retry",
                        timestampMs = now,
                    ),
                )
            }
        }
    }

    private fun handleSseEvent(eventType: String, payload: org.json.JSONObject) {
        when (eventType) {
            "message.created" -> {
                val msgObj = payload.optJSONObject("message") ?: return
                val cid = msgObj.optString("channelId", "")
                if (cid.isNotBlank()) cacheRawMessages(cid, listOf(msgObj))
                val uiMsg = WalnutApiClient.parseMessage(msgObj).toUi(currentStrings)
                val existed = messages.any { it.id == uiMsg.id }
                upsertMessage(uiMsg)
                if (uiMsg is ChatMessage.AiPlain) {
                    clearAwaitingReply(uiMsg.channelId)
                    if (!uiMsg.phoneTaskId.isNullOrBlank() && !phoneLiveStates.containsKey(uiMsg.phoneTaskId)) {
                        refreshPhoneState(uiMsg.phoneTaskId)
                    }
                }
                if (!existed && uiMsg.channelId == activeChannelId) {
                    incomingMsgSeq++
                }
            }
            "channel.created" -> {
                val chObj = payload.optJSONObject("channel") ?: return
                val welcome = payload.optJSONObject("welcome")
                val ch = WalnutApiClient.parseChannel(chObj).toUi(currentStrings)
                if (channels.none { it.id == ch.id }) {
                    channels.add(ch)
                }
                welcome?.let {
                    upsertMessage(WalnutApiClient.parseMessage(it).toUi(currentStrings))
                }
            }
            "task.updated" -> {
                val taskObj = payload.optJSONObject("task") ?: return
                val uiTask = WalnutApiClient.parseTask(taskObj).toUi(currentStrings)
                upsertTask(uiTask)
            }
            "schedule.updated" -> {
                val arr = payload.optJSONArray("schedules") ?: return
                val next = WalnutApiClient.parseSchedules(arr).map { it.toUi() }
                scheduledTasks.clear()
                scheduledTasks.addAll(next)
                expandedSchedule?.let { cur ->
                    expandedSchedule = scheduledTasks.firstOrNull { it.id == cur.id }
                }
            }
            "task.handback" -> {
                showToast(currentStrings.toastTaskHandback)
            }
            "channel.turn" -> {
                val cid = payload.optString("channelId", "")
                val status = payload.optString("status", "")
                val errorCode = payload.optString("errorCode", "")
                if (cid.isNotBlank()) {
                    when (status) {
                        "running" -> markAwaitingReply(cid)
                        "idle", "error" -> clearAwaitingReply(cid)
                    }
                }
                if (errorCode == "MISSING_CREDENTIAL") {
                    engineState = EngineState.NeedsApiKey
                    showToast(currentStrings.toastApiKeyRequired)
                }
            }
            "phone.state" -> {
                val stateObj = payload.optJSONObject("state") ?: payload
                val dto = WalnutApiClient.parsePhoneLiveState(stateObj)
                if (dto.taskId.isNotBlank()) {
                    phoneLiveStates[dto.taskId] = dto.toUi()
                }
            }
            "approval.requested" -> {
                val appObj = payload.optJSONObject("approval") ?: payload
                val item = WalnutApiClient.parseApproval(appObj).toUi()
                if (item.id.isNotBlank() && (item.status == "pending" || item.status.isBlank())) {
                    val idx = pendingApprovals.indexOfFirst { it.id == item.id }
                    if (idx >= 0) pendingApprovals[idx] = item else pendingApprovals.add(0, item)
                }
            }
            "approval.resolved" -> {
                val appObj = payload.optJSONObject("approval") ?: payload
                val id = appObj.optString("id", "").ifBlank { payload.optString("id", "") }
                val note = appObj.optString("note", "")
                val status = appObj.optString("status", "")
                if (id.isNotBlank()) {
                    val existing = pendingApprovals.firstOrNull { it.id == id }
                    pendingApprovals.removeAll { it.id == id }
                    if (note == "timeout" || (status == "unavailable" && note.contains("timeout", ignoreCase = true))) {
                        val inline = existing ?: WalnutApiClient.parseApproval(appObj).toUi()
                        val label = inline.title.ifBlank { currentStrings.chatApprovalRequestTitle }
                        if (id !in resolvingApprovalIds) {
                            recordApprovalReceipt(
                                approval = inline,
                                approved = null,
                                commandSummary = approvalCommandSummary(inline),
                            )
                        }
                        showToast("「$label」审批已超时，操作已自动取消", isError = true)
                    }
                }
            }
            "connect.requested" -> {
                val cardObj = payload.optJSONObject("card") ?: payload
                val item = WalnutApiClient.parseConnectCard(cardObj).toUi()
                if (item.id.isNotBlank()) {
                    val idx = connectCards.indexOfFirst { it.id == item.id }
                    if (idx >= 0) connectCards[idx] = item else connectCards.add(item)
                }
            }
            "connect.resolved" -> {
                val cardObj = payload.optJSONObject("card") ?: payload
                val item = WalnutApiClient.parseConnectCard(cardObj).toUi()
                if (item.id.isNotBlank()) {
                    val idx = connectCards.indexOfFirst { it.id == item.id }
                    if (idx >= 0) connectCards[idx] = item else connectCards.add(item)
                    recordConnectReceipt(item)
                }
            }
            "summary.updated" -> {
                val action = payload.optString("action")
                if (action == "delete") {
                    val id = payload.optString("id")
                    summarySaveJobs.remove(id)?.cancel()
                    summaryBaselineSnapshots.remove(id)
                    summaryPinJobs.remove(id)?.cancel()
                    summaryPinBaselines.remove(id)
                    summaries.removeAll { it.id == id }
                    if (expandedSummary?.id == id) expandedSummary = null
                } else {
                    val sumObj = payload.optJSONObject("summary") ?: return
                    val uiSum = WalnutApiClient.parseSummary(sumObj).toUi(currentStrings)
                    if (summarySaveJobs[uiSum.id]?.isActive == true) {
                        summaryBaselineSnapshots[uiSum.id] = uiSum
                    } else {
                        upsertSummaryLocal(uiSum)
                    }
                }
            }
            "ambient.status" -> {
                val statusObj = payload.optJSONObject("status") ?: payload
                applyAmbientStatusJson(statusObj)
            }
            "social.status" -> {
                val statusObj = payload.optJSONObject("status") ?: payload
                applyAmbientStatusJson(statusObj)
            }
            "rsi.dream.finished", "rsi.rollback" -> {
                // 夜间自进化全程无感（Spec 2.5），不打扰用户
            }
            "usage.updated" -> {
                val usageObj = payload.optJSONObject("usage") ?: payload
                todayUsage = WalnutApiClient.parseUsage(usageObj)
            }
        }
    }

    private fun upsertMessage(msg: ChatMessage) {
        val idx = messages.indexOfFirst { it.id == msg.id }
        if (idx >= 0) {
            messages[idx] = msg
            return
        }
        val insertAt = messages.indexOfFirst { it.id > msg.id }
        if (insertAt >= 0) {
            messages.add(insertAt, msg)
        } else {
            messages.add(msg)
        }
    }

    private fun upsertTask(task: ActiveTaskItem) {
        if (task.id in deletedTaskIds) return
        val idx = activeTasks.indexOfFirst { it.id == task.id }
        if (idx >= 0) activeTasks[idx] = task else activeTasks.add(0, task)
        if (expandedTask?.id == task.id) expandedTask = task
        val mappedTerminal = when (task.rawStatus) {
            "ready" -> "completed"
            "failed" -> "failed"
            "stopped" -> "stopped"
            else -> null
        }
        if (mappedTerminal != null) {
            val prevPhone = phoneLiveStates[task.id]
            if (prevPhone != null) {
                phoneLiveStates[task.id] = prevPhone.copy(
                    status = mappedTerminal,
                    currentAction = "",
                    pendingPrompt = null,
                    handoffReason = null,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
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

    /**
     * 用户在气泡卡片上点「允许/拒绝」：进程内直接交给 [ai.walnut.app.phone.WalnutBubbleGate]，
     * 必须带 promptId 且属于该任务。不再经 Node → HTTP `/confirm`（该通道已拒绝，token 可能被 Agent 读到）。
     */
    fun confirmPhonePrompt(taskId: String, promptId: String?, allow: Boolean) {
        runCatching { ai.walnut.app.phone.WalnutDeviceStateTracker.markInteraction() }
        val resolved = runCatching { phoneGate()?.resolveConfirmation(taskId, promptId, allow) == true }.getOrElse { false }
        if (resolved) {
            phoneLiveStates[taskId]?.let { prev ->
                phoneLiveStates[taskId] = prev.copy(status = "running", pendingPrompt = null, updatedAt = clockMs())
            }
            showToast(if (allow) currentStrings.toastPhoneConfirmAllowed else currentStrings.toastPhoneConfirmDenied)
        } else {
            showToast(currentStrings.toastPhoneConfirmFailed(currentStrings.toastRetry))
        }
        refreshPhoneState(taskId)
    }

    /** 用户点「好了，继续」：进程内恢复人工接管，不经 HTTP `/resume`。 */
    fun resumePhoneHandoff(taskId: String, note: String = "") {
        runCatching { ai.walnut.app.phone.WalnutDeviceStateTracker.markInteraction() }
        val resolved = runCatching { phoneGate()?.resolveHandoff(taskId, note) == true }.getOrElse { false }
        if (resolved) {
            phoneLiveStates[taskId]?.let { prev ->
                phoneLiveStates[taskId] = prev.copy(status = "running", handoffReason = null, updatedAt = clockMs())
            }
            showToast(currentStrings.toastPhoneResumed)
        } else {
            showToast(currentStrings.toastPhoneResumeFailed(currentStrings.toastRetry))
        }
        refreshPhoneState(taskId)
    }

    fun stopPhoneTask(taskId: String, reason: String = "user_stop") {
        scope.launch {
            runCatching { api.stopPhone(taskId, reason) }
                .onSuccess {
                    showToast(currentStrings.toastPhoneStopped)
                    refreshPhoneState(taskId)
                }
                .onFailure {
                    showToast(currentStrings.toastPhoneStopFailed(it.message ?: currentStrings.toastRetry))
                }
        }
    }

    private fun connectSubject(card: ConnectCardItem): String =
        card.title.trim().ifBlank {
            card.appName.trim().ifBlank {
                card.appId.trim().ifBlank { currentStrings.chatConnectHelpTitle }
            }
        }

    private fun recordConnectReceipt(card: ConnectCardItem) {
        val status = card.status.lowercase()
        if (status.isBlank() || status == "pending") return
        val s = currentStrings
        val subject = connectSubject(card)
        val channelId = card.channelId?.takeIf { it.isNotBlank() } ?: activeChannelId
        val taskId = card.taskId?.takeIf { it.isNotBlank() }
        val base = ReceiptItem(
            id = "connect_${card.id}",
            channelId = channelId,
            timestampMs = clockMs(),
            tone = ReceiptTone.Muted,
            icon = "⊘",
            subject = subject,
            result = "",
        )
        val receipt = when (status) {
            "connected" -> base.copy(
                tone = ReceiptTone.Ok,
                icon = "✓",
                result = if (!card.accountLabel.isNullOrBlank()) {
                    s.chatReceiptConnectedAccount(card.accountLabel)
                } else {
                    s.chatReceiptConnected
                },
                actionLabel = taskId?.let { s.chatReceiptViewTask },
                actionKind = taskId?.let { ReceiptAction.OpenTask },
                actionRef = taskId,
            )
            "cancelled" -> base.copy(
                tone = ReceiptTone.Muted,
                icon = "⊘",
                result = s.chatReceiptConnectSkipped,
                actionLabel = s.chatReceiptReopen,
                actionKind = ReceiptAction.ReopenConnect,
                actionRef = subject,
            )
            "expired" -> base.copy(
                tone = ReceiptTone.Warn,
                icon = "!",
                result = s.chatReceiptConnectExpired,
                actionLabel = s.chatReceiptReopen,
                actionKind = ReceiptAction.ReopenConnect,
                actionRef = subject,
            )
            else -> base.copy(
                tone = ReceiptTone.Bad,
                icon = "✕",
                result = if (card.reason.isNotBlank()) {
                    s.chatReceiptConnectFailed(card.reason.trim())
                } else {
                    s.chatReceiptConnectFailedGeneric
                },
                actionLabel = s.chatReceiptRetry,
                actionKind = ReceiptAction.ReopenConnect,
                actionRef = subject,
            )
        }
        upsertReceipt(receipt)
    }

    private fun approvalCommandSummary(approval: PendingApprovalItem): String {
        val source = approval.argsPreview.trim().ifBlank { approval.description.trim() }
        if (source.isBlank()) return ""
        val firstLine = source.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
        return if (firstLine.length > 60) firstLine.take(59) + "…" else firstLine
    }

    private fun recordApprovalReceipt(
        approval: PendingApprovalItem,
        approved: Boolean?,
        commandSummary: String,
    ) {
        val s = currentStrings
        val subject = approval.title.trim().ifBlank { s.chatApprovalRequestTitle }
        val channelId = approval.channelId?.takeIf { it.isNotBlank() } ?: activeChannelId
        val taskId = approval.taskId?.takeIf { it.isNotBlank() }
        val receipt = when (approved) {
            true -> ReceiptItem(
                id = "approval_${approval.id}",
                channelId = channelId,
                timestampMs = clockMs(),
                tone = ReceiptTone.Ok,
                icon = "✓",
                subject = subject,
                result = listOf(s.chatReceiptApprovalAllowed, commandSummary)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                actionLabel = taskId?.let { s.chatReceiptViewTask },
                actionKind = taskId?.let { ReceiptAction.OpenTask },
                actionRef = taskId,
            )
            false -> ReceiptItem(
                id = "approval_${approval.id}",
                channelId = channelId,
                timestampMs = clockMs(),
                tone = ReceiptTone.Muted,
                icon = "⊘",
                subject = subject,
                result = s.chatReceiptApprovalDenied,
                actionLabel = taskId?.let { s.chatReceiptViewTask },
                actionKind = taskId?.let { ReceiptAction.OpenTask },
                actionRef = taskId,
            )
            null -> ReceiptItem(
                id = "approval_${approval.id}",
                channelId = channelId,
                timestampMs = clockMs(),
                tone = ReceiptTone.Warn,
                icon = "!",
                subject = subject,
                result = s.chatReceiptApprovalTimeout,
                actionLabel = taskId?.let { s.chatReceiptViewTask },
                actionKind = taskId?.let { ReceiptAction.OpenTask },
                actionRef = taskId,
            )
        }
        upsertReceipt(receipt)
    }

    private fun recordDecisionReceipt(task: ActiveTaskItem, answer: String) {
        val s = currentStrings
        val subject = task.questionText?.trim().orEmpty().ifBlank {
            task.latestReport.trim().ifBlank { task.title.trim().ifBlank { s.chatDecisionFallbackPrompt } }
        }
        val channelId = task.channelId.ifBlank { activeChannelId }
        val receipt = ReceiptItem(
            id = "decision_${task.id}_${clockMs()}",
            channelId = channelId,
            timestampMs = clockMs(),
            tone = ReceiptTone.Ok,
            icon = "✓",
            subject = subject,
            result = answer,
            actionLabel = s.chatReceiptViewTask,
            actionKind = ReceiptAction.OpenTask,
            actionRef = task.id,
        )
        upsertReceipt(receipt)
    }

    fun openTaskById(taskId: String) {
        if (taskId.isBlank()) return
        val task = activeTasks.firstOrNull { it.id == taskId }
        selectHomeTab(HomeTab.Todo)
        todoFocusTaskId = taskId
        todoFocusSeq += 1
        if (task != null) {
            expandedTask = task
            refreshPhoneState(task.id)
        }
    }

    fun clearTodoFocus() {
        todoFocusTaskId = null
    }

    fun onReceiptAction(receipt: ReceiptItem) {
        when (receipt.actionKind) {
            ReceiptAction.OpenTask -> openTaskById(receipt.actionRef.orEmpty())
            ReceiptAction.ReopenConnect -> reopenConnectFromReceipt(receipt)
            ReceiptAction.ResendLast -> retryLastUserMessage(
                receipt.actionRef?.takeIf { it.isNotBlank() } ?: receipt.channelId.ifBlank { activeChannelId },
            )
        }
    }

    fun stopChannelReply(channelId: String = activeChannelId) {
        if (channelId.isBlank()) return
        if (stoppingChannels[channelId] == true) return
        stoppingChannels[channelId] = true
        scope.launch(mainDispatcher) {
            try {
                val stopped = api.stopChannelReply(channelId)
                clearAwaitingReply(channelId)
                if (stopped) {
                    val s = currentStrings
                    val lastUser = messages.lastOrNull { it.channelId == channelId && it is ChatMessage.User } as? ChatMessage.User
                    val subject = lastUser?.previewText()?.trim().orEmpty().take(48).ifBlank {
                        s.chatReceiptStoppedSubjectFallback
                    }
                    upsertReceipt(
                        ReceiptItem(
                            id = "stop_${channelId}_${clockMs()}",
                            channelId = channelId,
                            timestampMs = clockMs(),
                            tone = ReceiptTone.Muted,
                            icon = "■",
                            subject = subject,
                            result = s.chatReceiptReplyStopped,
                            actionLabel = s.chatReceiptResend,
                            actionKind = ReceiptAction.ResendLast,
                            actionRef = channelId,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                showToast(currentStrings.toastStopReplyFailed, isError = true)
            } catch (e: Throwable) {
                showToast(currentStrings.toastStopReplyFailed, isError = true)
            } finally {
                stoppingChannels.remove(channelId)
            }
        }
    }

    fun reopenConnectFromReceipt(receipt: ReceiptItem) {
        val channelId = receipt.channelId.ifBlank { activeChannelId }
        val subject = receipt.actionRef?.takeIf { it.isNotBlank() } ?: receipt.subject
        if (subject.isBlank()) return
        when (engineState) {
            EngineState.NeedsApiKey -> {
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                return
            }
            EngineState.Starting -> {
                showToast(currentStrings.toastSendFailedEngineStarting)
                return
            }
            EngineState.Offline -> {
                showToast(currentStrings.toastBackendDisconnected)
                return
            }
            EngineState.Ready -> Unit
        }
        if (sendingChannels[channelId] == true) return
        sendingChannels[channelId] = true
        scope.launch(mainDispatcher) {
            try {
                val text = currentStrings.chatReceiptReinitiateMessage(subject)
                val sentDto = api.sendMessage(
                    channelId = channelId,
                    text = text,
                    segments = emptyList(),
                    quoteMessageId = null,
                    clientMessageId = "cm-${UUID.randomUUID()}",
                )
                val uiMsg = sentDto.toUi(currentStrings)
                upsertMessage(uiMsg)
                sentDto.raw?.let { cacheRawMessages(channelId, listOf(it)) }
                val replyAlreadyArrived = messages.any {
                    it is ChatMessage.AiPlain && it.channelId == channelId && it.id > uiMsg.id
                }
                if (!replyAlreadyArrived) markAwaitingReply(channelId)
                forceScrollBottomSeq++
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                showToast(currentStrings.toastRetry, isError = true)
            } catch (e: Throwable) {
                showToast(currentStrings.toastRetry, isError = true)
            } finally {
                sendingChannels.remove(channelId)
            }
        }
    }

    fun respondConnect(connectId: String, action: String, value: String = "") {
        if (connectId.isBlank()) return
        if (resolvingConnectIds[connectId] == true) return
        resolvingConnectIds[connectId] = true
        scope.launch(mainDispatcher) {
            try {
                val ok = api.respondConnect(connectId, action, value)
                if (!ok) {
                    showToast(currentStrings.toastRetry, isError = true)
                    return@launch
                }
                if (action == "skip") {
                    val idx = connectCards.indexOfFirst { it.id == connectId }
                    if (idx >= 0) {
                        val current = connectCards[idx]
                        if (current.status.isBlank() || current.status == "pending") {
                            val cancelled = current.copy(status = "cancelled", reason = current.reason.ifBlank { "user_skipped" })
                            connectCards[idx] = cancelled
                            recordConnectReceipt(cancelled)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                showToast(currentStrings.toastRetry, isError = true)
            } catch (e: Throwable) {
                showToast(currentStrings.toastRetry, isError = true)
            } finally {
                resolvingConnectIds.remove(connectId)
            }
        }
    }

    fun respondApproval(approvalId: String, approved: Boolean, note: String = "") {
        if (approvalId.isBlank()) return
        if (!resolvingApprovalIds.add(approvalId)) return
        val previousIndex = pendingApprovals.indexOfFirst { it.id == approvalId }
        val snapshot = if (previousIndex >= 0) pendingApprovals[previousIndex] else null
        pendingApprovals.removeAll { it.id == approvalId }
        scope.launch(mainDispatcher) {
            try {
                api.respondApproval(approvalId, approved, note)
                if (snapshot != null) {
                    recordApprovalReceipt(
                        approval = snapshot,
                        approved = approved,
                        commandSummary = approvalCommandSummary(snapshot),
                    )
                }
                showToast(if (approved) currentStrings.toastApprovalAllowed else currentStrings.toastApprovalDenied)
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                rollbackApproval(approvalId, snapshot, previousIndex, e)
            } catch (e: Throwable) {
                rollbackApproval(approvalId, snapshot, previousIndex, e)
            } finally {
                resolvingApprovalIds.remove(approvalId)
            }
        }
    }

    private suspend fun rollbackApproval(
        approvalId: String,
        snapshot: PendingApprovalItem?,
        previousIndex: Int,
        err: Throwable,
    ) {
        showToast(currentStrings.toastApprovalFailed(err.message ?: currentStrings.toastRetry))
        val synced = runCatching { api.fetchApprovals() }.getOrNull()
        if (synced != null) {
            pendingApprovals.clear()
            pendingApprovals.addAll(
                synced.filter { a -> a.status == "pending" || a.status.isBlank() }.map { a -> a.toUi() },
            )
        } else if (snapshot != null && pendingApprovals.none { it.id == approvalId }) {
            pendingApprovals.add(previousIndex.coerceIn(0, pendingApprovals.size), snapshot)
        }
    }

    fun selectChannel(channelId: String) {
        val previous = activeChannelId
        if (previous != channelId) {
            channelInputDrafts[previous] = inputText
            channelQuoteDrafts[previous] = quoteRef
            activeChannelId = channelId
            inputText = channelInputDrafts[channelId] ?: ""
            quoteRef = channelQuoteDrafts[channelId]
        }
        drawerOpen = false
        if (engineState == EngineState.Ready) {
            ensureChannelMessagesLoaded(channelId)
        }
    }

    fun channelNameOf(channelId: String): String =
        channels.firstOrNull { it.id == channelId }?.name ?: currentStrings.channelRootName

    fun addChannel(name: String, subtitle: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        val cleanDesc = subtitle.trim().ifEmpty { currentStrings.channelFocusedSubtitle }

        scope.launch {
            runCatching { api.createChannel(cleanName, cleanDesc) }
                .onSuccess { (chDto, welcome) ->
                    val ch = chDto.toUi(currentStrings)
                    if (channels.none { it.id == ch.id }) channels.add(ch)
                    welcome?.let { upsertMessage(it.toUi(currentStrings)) }
                    activeChannelId = ch.id
                    activeHomeTab = HomeTab.Chat
                    drawerOpen = false
                    showToast(currentStrings.toastChannelCreated(ch.name))
                }
                .onFailure {
                    showToast(currentStrings.toastChannelCreateFailed)
                }
        }
    }

    fun openApiKeySettings() {
        autoOpenApiKeyEditor = true
        openSubpage(Subpage.Settings)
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

    private fun restoreTextDraftForChannel(channelId: String, savedInput: String) {
        if (activeChannelId == channelId) {
            if (inputText.isEmpty()) {
                inputText = savedInput
            }
        } else if (channelInputDrafts[channelId].isNullOrEmpty()) {
            channelInputDrafts[channelId] = savedInput
        }
    }

    fun sendCurrentMessage() {
        val channelId = activeChannelId
        if (isSendingInChannel(channelId)) return
        val trimmed = inputText.trim()
        if (trimmed.isEmpty()) return
        val savedInput = inputText
        if (engineState == EngineState.Ready) {
            inputText = ""
            channelInputDrafts.remove(channelId)
        }
        sendSegmentsMessage(
            segments = emptyList(),
            rawText = trimmed,
            onRestoreDraft = { restoreTextDraftForChannel(channelId, savedInput) },
        )
    }

    fun sendSegmentsMessage(
        segments: List<MessageSegment>,
        rawText: String = "",
        onRestoreDraft: (() -> Unit)? = null,
    ) {
        val hasMedia = segments.any { it !is MessageSegment.Text }
        val activeQuote = quoteRef
        val quoteMsgId = activeQuote?.messageId

        // If quoting a non-message (e.g. Living Summary), prepend compact quote prefix into text
        val quotePrefix = if (activeQuote != null && quoteMsgId == null) {
            "[${currentStrings.quote} ${activeQuote.label}: ${activeQuote.snippet.take(40)}]\n"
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
            synthesizeSegmentsPlainText(finalSegments, currentStrings)
        } else {
            (quotePrefix + rawText.trim()).trim()
        }
        if (plainText.isEmpty()) return

        when (engineState) {
            EngineState.NeedsApiKey -> {
                onRestoreDraft?.invoke()
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                return
            }
            EngineState.Starting -> {
                onRestoreDraft?.invoke()
                showToast(currentStrings.toastSendFailedEngineStarting)
                return
            }
            EngineState.Offline -> {
                onRestoreDraft?.invoke()
                showToast(currentStrings.toastBackendDisconnected)
                return
            }
            EngineState.Ready -> Unit
        }

        val channelId = activeChannelId
        if (sendingChannels[channelId] == true) {
            onRestoreDraft?.invoke()
            return
        }
        sendingChannels[channelId] = true
        val sendSignature = "$plainText|${quoteMsgId ?: ""}|${finalSegments.size}"
        val existingKey = pendingSendKeys[channelId]
        val clientMessageId = if (existingKey != null && existingKey.first == sendSignature) {
            existingKey.second
        } else {
            "cm-${UUID.randomUUID()}"
        }
        pendingSendKeys[channelId] = sendSignature to clientMessageId
        quoteRef = null
        channelQuoteDrafts.remove(channelId)

        scope.launch(mainDispatcher) {
            try {
                val sentDto = api.sendMessage(
                    channelId = channelId,
                    text = plainText,
                    segments = finalSegments.map { it.toDto() },
                    quoteMessageId = quoteMsgId,
                    clientMessageId = clientMessageId,
                )
                pendingSendKeys.remove(channelId)
                channelInputDrafts.remove(channelId)
                channelQuoteDrafts.remove(channelId)
                val uiMsg = sentDto.toUi(currentStrings)
                upsertMessage(uiMsg)
                sentDto.raw?.let { cacheRawMessages(channelId, listOf(it)) }
                val replyAlreadyArrived = messages.any {
                    it is ChatMessage.AiPlain && it.channelId == channelId && it.id > uiMsg.id
                }
                if (!replyAlreadyArrived) {
                    markAwaitingReply(channelId)
                }
                forceScrollBottomSeq++
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                handleSendFailure(channelId, activeQuote, onRestoreDraft, e)
            } catch (e: Throwable) {
                handleSendFailure(channelId, activeQuote, onRestoreDraft, e)
            } finally {
                sendingChannels.remove(channelId)
            }
        }
    }

    fun retryLastUserMessage(channelId: String = activeChannelId) {
        val lastUser = messages
            .filterIsInstance<ChatMessage.User>()
            .lastOrNull { it.channelId == channelId }
            ?: run {
                showToast("未找到可重试的上一条消息", isError = true)
                return
            }
        if (activeChannelId != channelId) {
            selectChannel(channelId)
        }
        sendSegmentsMessage(
            segments = lastUser.segments,
            rawText = lastUser.text,
        )
    }

    fun retryFailedTask(taskId: String) {
        if (taskId.isBlank()) return
        replyToTask(
            taskId = taskId,
            replyText = "请重新尝试执行该任务。",
            onSuccess = {
                showToast("已重新提交任务重试")
            },
        )
    }

    private fun handleSendFailure(
        channelId: String,
        activeQuote: QuoteRef?,
        onRestoreDraft: (() -> Unit)?,
        err: Throwable,
    ) {
        clearAwaitingReply(channelId)
        if (activeQuote != null) {
            if (activeChannelId == channelId) {
                if (quoteRef == null) quoteRef = activeQuote
            } else if (channelQuoteDrafts[channelId] == null) {
                channelQuoteDrafts[channelId] = activeQuote
            }
        }
        onRestoreDraft?.invoke()

        val apiErr = err as? WalnutApiException
        when {
            apiErr?.code == "MISSING_CREDENTIAL" -> {
                engineState = EngineState.NeedsApiKey
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
            }
            apiErr?.code == "ATTACHMENT_SAVE_FAILED" -> {
                showToast(currentStrings.toastSendFailedAttachment(apiErr.errorMessage), isError = true)
            }
            apiErr != null && apiErr.statusCode >= 500 -> {
                showToast(currentStrings.toastSendFailedServer(apiErr.statusCode, apiErr.errorMessage), isError = true)
            }
            apiErr != null -> {
                showToast(currentStrings.toastSendFailedHttp(apiErr.statusCode, apiErr.errorMessage), isError = true)
            }
            err is SocketTimeoutException || err is TimeoutCancellationException -> {
                showToast(currentStrings.toastSendFailedTimeout, isError = true)
            }
            err is ConnectException || err is UnknownHostException || err is SocketException || err is IOException -> {
                if (engineState == EngineState.Ready) {
                    engineState = EngineState.Offline
                }
                showToast(currentStrings.toastBackendDisconnected, isError = true)
            }
            else -> {
                showToast("消息发送失败，请重试", isError = true)
            }
        }
    }

    fun dispatchNewTodoTask() {
        val text = newTaskText.trim()
        if (text.isEmpty()) return
        when (engineState) {
            EngineState.NeedsApiKey -> {
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                return
            }
            EngineState.Starting -> {
                showToast(currentStrings.toastSendFailedEngineStarting)
                return
            }
            EngineState.Offline -> {
                showToast(currentStrings.toastTaskDispatchFailed)
                return
            }
            EngineState.Ready -> Unit
        }
        val channelId = activeChannelId
        val savedTaskDraft = newTaskText
        newTaskText = ""

        scope.launch(mainDispatcher) {
            runCatching { api.createTask(channelId, text.take(20), text) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi(currentStrings))
                    showToast(currentStrings.toastTaskDispatched)
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    if (newTaskText.isEmpty()) {
                        newTaskText = savedTaskDraft
                    }
                    val apiErr = it as? WalnutApiException
                    if (apiErr?.code == "MISSING_CREDENTIAL") {
                        engineState = EngineState.NeedsApiKey
                        showToast(currentStrings.toastApiKeyRequired)
                        openApiKeySettings()
                        return@onFailure
                    }
                    showToast(currentStrings.toastTaskDispatchFailed)
                }
        }
    }

    fun replyToTask(
        taskId: String,
        replyText: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        val clean = replyText.trim()
        if (clean.isEmpty()) {
            onFailure()
            return
        }
        when (engineState) {
            EngineState.NeedsApiKey -> {
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                onFailure()
                return
            }
            EngineState.Starting -> {
                showToast(currentStrings.toastSendFailedEngineStarting)
                onFailure()
                return
            }
            EngineState.Offline -> {
                showToast(currentStrings.toastTaskReplyFailed(currentStrings.toastBackendDisconnected))
                onFailure()
                return
            }
            EngineState.Ready -> Unit
        }
        val priorTask = activeTasks.firstOrNull { it.id == taskId }
        val wasDecision = priorTask != null && (
            priorTask.rawStatus == "needs_input" ||
                !priorTask.questionText.isNullOrBlank() ||
                priorTask.questionOptions.isNotEmpty()
            )
        scope.launch(mainDispatcher) {
            runCatching { api.replyToTask(taskId, clean) }
                .onSuccess { dto ->
                    val updatedTask = dto.toUi(currentStrings)
                    upsertTask(updatedTask)
                    if (wasDecision && priorTask != null) {
                        recordDecisionReceipt(priorTask, clean)
                    }
                    showToast(currentStrings.toastTaskReplied)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    val apiErr = it as? WalnutApiException
                    if (apiErr?.code == "MISSING_CREDENTIAL") {
                        engineState = EngineState.NeedsApiKey
                        showToast(currentStrings.toastApiKeyRequired)
                        openApiKeySettings()
                        onFailure()
                        return@onFailure
                    }
                    showToast(currentStrings.toastTaskReplyFailed(it.message ?: currentStrings.toastRetry))
                    onFailure()
                }
        }
    }

    fun stopTask(
        taskId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        when (engineState) {
            EngineState.NeedsApiKey -> {
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                onFailure()
                return
            }
            EngineState.Starting -> {
                showToast(currentStrings.toastSendFailedEngineStarting)
                onFailure()
                return
            }
            EngineState.Offline -> {
                showToast(currentStrings.toastTaskStopFailed)
                onFailure()
                return
            }
            EngineState.Ready -> Unit
        }
        scope.launch(mainDispatcher) {
            runCatching { api.stopTask(taskId) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi(currentStrings))
                    showToast(currentStrings.toastTaskStopped)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastTaskStopFailed)
                    onFailure()
                }
        }
    }

    fun resumeTask(
        taskId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        when (engineState) {
            EngineState.NeedsApiKey -> {
                showToast(currentStrings.toastApiKeyRequired)
                openApiKeySettings()
                onFailure()
                return
            }
            EngineState.Starting -> {
                showToast(currentStrings.toastSendFailedEngineStarting)
                onFailure()
                return
            }
            EngineState.Offline -> {
                showToast(currentStrings.toastTaskResumeFailed)
                onFailure()
                return
            }
            EngineState.Ready -> Unit
        }
        scope.launch(mainDispatcher) {
            runCatching { api.resumeTask(taskId) }
                .onSuccess { dto ->
                    upsertTask(dto.toUi(currentStrings))
                    showToast(currentStrings.toastTaskResumed)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastTaskResumeFailed)
                    onFailure()
                }
        }
    }

    private fun persistDeletedTasks() {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(AMBIENT_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_DELETED_TASK_IDS, deletedTaskIds.toSet())
            .apply()
    }

    fun deleteTask(taskId: String) {
        if (taskId.isBlank()) return
        deletedTaskIds.add(taskId)
        activeTasks.removeAll { it.id == taskId }
        if (expandedTask?.id == taskId) expandedTask = null
        if (livePhoneTaskId == taskId) livePhoneTaskId = null
        persistDeletedTasks()
        showToast(currentStrings.toastTaskDeleted)
    }

    private fun upsertSchedule(item: ScheduledTaskItem) {
        val idx = scheduledTasks.indexOfFirst { it.id == item.id }
        if (idx >= 0) scheduledTasks[idx] = item else scheduledTasks.add(0, item)
        if (expandedSchedule?.id == item.id) expandedSchedule = item
    }

    fun pauseSchedule(
        scheduleId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        scope.launch(mainDispatcher) {
            runCatching { api.pauseSchedule(scheduleId) }
                .onSuccess { dto ->
                    upsertSchedule(dto.toUi())
                    showToast(currentStrings.toastSchedulePaused)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastScheduleActionFailed, isError = true)
                    onFailure()
                }
        }
    }

    fun resumeSchedule(
        scheduleId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        scope.launch(mainDispatcher) {
            runCatching { api.resumeSchedule(scheduleId) }
                .onSuccess { dto ->
                    upsertSchedule(dto.toUi())
                    showToast(currentStrings.toastScheduleResumed)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastScheduleActionFailed, isError = true)
                    onFailure()
                }
        }
    }

    fun runScheduleNow(
        scheduleId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        if (engineState == EngineState.NeedsApiKey) {
            showToast(currentStrings.toastApiKeyRequired)
            openApiKeySettings()
            onFailure()
            return
        }
        scope.launch(mainDispatcher) {
            runCatching { api.runSchedule(scheduleId) }
                .onSuccess { dto ->
                    upsertSchedule(dto.toUi())
                    showToast(currentStrings.toastScheduleTriggered)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastScheduleActionFailed, isError = true)
                    onFailure()
                }
        }
    }

    fun deleteSchedule(
        scheduleId: String,
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) {
        scope.launch(mainDispatcher) {
            runCatching { api.deleteSchedule(scheduleId) }
                .onSuccess {
                    scheduledTasks.removeAll { it.id == scheduleId }
                    if (expandedSchedule?.id == scheduleId) expandedSchedule = null
                    showToast(currentStrings.toastScheduleDeleted)
                    onSuccess()
                }
                .onFailure {
                    if (it is CancellationException && it !is TimeoutCancellationException) throw it
                    showToast(currentStrings.toastScheduleActionFailed, isError = true)
                    onFailure()
                }
        }
    }

    fun openSummary(summary: LivingSummaryItem) {
        if (summarySaveJobs[summary.id]?.isActive != true) {
            summarySaveState = SummarySaveState.Saved
        }
        expandedSummary = summary
    }

    fun createBlankSummary() {
        val channelId = activeChannelId
        scope.launch(mainDispatcher) {
            runCatching { api.createSummary(channelId, currentStrings.summaryUntitled, "", false) }
                .onSuccess { dto ->
                    val ui = dto.toUi(currentStrings)
                    upsertSummaryLocal(ui)
                    openSummary(ui)
                }
                .onFailure {
                    showToast(currentStrings.toastSummaryCreateFailed)
                }
        }
    }

    fun updateSummary(summaryId: String, title: String, markdown: String) {
        val idx = summaries.indexOfFirst { it.id == summaryId }
        if (idx < 0) return
        val cur = summaries[idx]
        if (!summaryBaselineSnapshots.containsKey(summaryId)) {
            summaryBaselineSnapshots[summaryId] = cur
        }
        val updated = cur.copy(
            title = title,
            markdown = markdown,
            updatedLabel = "${currentStrings.justNow} · ${currentStrings.summaryUpdatedByUser}",
            date = LocalDate.now(),
        )
        summaries[idx] = updated
        if (expandedSummary?.id == summaryId) expandedSummary = updated
        summarySaveState = SummarySaveState.Saving
        summarySaveJobs.remove(summaryId)?.cancel()
        summarySaveJobs[summaryId] = scope.launch(mainDispatcher) {
            delay(summaryDebounceMs)
            try {
                val savedDto = api.updateSummary(summaryId, title = title, content = markdown)
                summarySaveJobs.remove(summaryId)
                summaryBaselineSnapshots.remove(summaryId)
                upsertSummaryLocal(savedDto.toUi(currentStrings))
                summarySaveState = SummarySaveState.Saved
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                summarySaveJobs.remove(summaryId)
                rollbackSummaryEdit(summaryId)
            } catch (_: Throwable) {
                summarySaveJobs.remove(summaryId)
                rollbackSummaryEdit(summaryId)
            }
        }
    }

    private fun rollbackSummaryEdit(summaryId: String) {
        val baseline = summaryBaselineSnapshots.remove(summaryId)
        if (baseline != null) {
            upsertSummaryLocal(baseline)
            summaryRollbackSeq++
        }
        summarySaveState = SummarySaveState.Failed
        showToast(currentStrings.toastSummaryUpdateFailed)
    }

    fun deleteSummary(summaryId: String) {
        val idx = summaries.indexOfFirst { it.id == summaryId }
        if (idx < 0) return
        summarySaveJobs.remove(summaryId)?.cancel()
        summaryPinJobs.remove(summaryId)?.cancel()
        val baseline = summaryBaselineSnapshots[summaryId] ?: summaries[idx]
        val prevExpanded = expandedSummary?.takeIf { it.id == summaryId }

        summaries.removeAt(idx)
        if (expandedSummary?.id == summaryId) expandedSummary = null

        scope.launch(mainDispatcher) {
            try {
                val deleted = api.deleteSummary(summaryId)
                if (!deleted) {
                    rollbackSummaryDelete(idx, baseline, prevExpanded)
                    return@launch
                }
                summaryBaselineSnapshots.remove(summaryId)
                summaryPinBaselines.remove(summaryId)
                showToast(currentStrings.toastSummaryDeleted)
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                rollbackSummaryDelete(idx, baseline, prevExpanded)
            } catch (_: Throwable) {
                rollbackSummaryDelete(idx, baseline, prevExpanded)
            }
        }
    }

    private fun rollbackSummaryDelete(
        originalIndex: Int,
        snapshot: LivingSummaryItem,
        prevExpanded: LivingSummaryItem?,
    ) {
        summaryBaselineSnapshots.remove(snapshot.id)
        summaryPinBaselines.remove(snapshot.id)
        if (summaries.none { it.id == snapshot.id }) {
            summaries.add(originalIndex.coerceIn(0, summaries.size), snapshot)
        }
        if (expandedSummary == null && prevExpanded != null) {
            expandedSummary = snapshot
            summarySaveState = SummarySaveState.Saved
            summaryRollbackSeq++
        }
        showToast(currentStrings.toastSummaryDeleteFailed)
    }

    fun toggleSummaryPin(summaryId: String) {
        val idx = summaries.indexOfFirst { it.id == summaryId }
        if (idx < 0) return
        val cur = summaries[idx]
        if (!summaryPinBaselines.containsKey(summaryId)) {
            summaryPinBaselines[summaryId] = cur.pinned
        }
        val nextPinned = !cur.pinned
        val updated = cur.copy(pinned = nextPinned)
        summaries[idx] = updated
        if (expandedSummary?.id == summaryId) expandedSummary = updated

        summaryPinJobs.remove(summaryId)?.cancel()
        summaryPinJobs[summaryId] = scope.launch(mainDispatcher) {
            try {
                val savedDto = api.updateSummary(summaryId, pinned = nextPinned)
                summaryPinJobs.remove(summaryId)
                summaryPinBaselines.remove(summaryId)
                val persisted = savedDto.toUi(currentStrings)
                val currentIdx = summaries.indexOfFirst { it.id == summaryId }
                if (currentIdx >= 0) {
                    if (summarySaveJobs[summaryId]?.isActive == true) {
                        val patched = summaries[currentIdx].copy(pinned = persisted.pinned)
                        summaries[currentIdx] = patched
                        if (expandedSummary?.id == summaryId) expandedSummary = patched
                        summaryBaselineSnapshots[summaryId]?.let { base ->
                            summaryBaselineSnapshots[summaryId] = base.copy(pinned = persisted.pinned)
                        }
                    } else {
                        upsertSummaryLocal(persisted)
                    }
                }
                showToast(if (persisted.pinned) currentStrings.toastSummaryPinned else currentStrings.toastSummaryUnpinned)
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                summaryPinJobs.remove(summaryId)
                rollbackSummaryPin(summaryId)
            } catch (_: Throwable) {
                summaryPinJobs.remove(summaryId)
                rollbackSummaryPin(summaryId)
            }
        }
    }

    private fun rollbackSummaryPin(summaryId: String) {
        val prevPinned = summaryPinBaselines.remove(summaryId) ?: return
        val currentIdx = summaries.indexOfFirst { it.id == summaryId }
        if (currentIdx >= 0) {
            val reverted = summaries[currentIdx].copy(pinned = prevPinned)
            summaries[currentIdx] = reverted
            if (expandedSummary?.id == summaryId) expandedSummary = reverted
        }
        showToast(currentStrings.toastSummaryPinFailed)
    }

    fun quoteSummaryToChat(summary: LivingSummaryItem) {
        val firstLine = summary.markdown.lines().firstOrNull { it.isNotBlank() }
            ?.removePrefix("> ")?.removePrefix("## ")?.removePrefix("- ") ?: summary.title
        val resolvedTitle = summary.title.ifBlank { currentStrings.summaryUntitled }
        quoteRef = QuoteRef(label = currentStrings.summaryQuoteLabel(resolvedTitle), snippet = firstLine, messageId = null)
        expandedSummary = null
        activeHomeTab = HomeTab.Chat
        showToast(currentStrings.toastSummaryQuoted(resolvedTitle))
    }

    fun updateDrawerSearchQuery(query: String) {
        drawerSearchQuery = query
        drawerSearchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            drawerSearchHits.clear()
            drawerSearchLoading = false
            return
        }
        drawerSearchLoading = true
        drawerSearchJob = scope.launch {
            delay(200)
            val result = runCatching { api.searchMessages(query = trimmed, limit = 30) }
            if (drawerSearchQuery.trim() != trimmed) return@launch
            result.fold(
                onSuccess = { matches ->
                    drawerSearchHits.clear()
                    drawerSearchHits.addAll(
                        matches.map { it.toUi(currentStrings, channelNameOf(it.channelId)) },
                    )
                },
                onFailure = {
                    val terms = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val localHits = messages
                        .filter { msg ->
                            val hay = msg.searchText()
                            terms.all { term -> hay.contains(term, ignoreCase = true) }
                        }
                        .sortedByDescending { it.id }
                        .take(30)
                        .map { msg ->
                            MessageSearchHit(
                                id = msg.id,
                                channelId = msg.channelId,
                                channelName = channelNameOf(msg.channelId),
                                role = if (msg is ChatMessage.User) "user" else "assistant",
                                text = msg.previewText(),
                                time = msg.time,
                                timestampMs = msg.timestampMs,
                            )
                        }
                    drawerSearchHits.clear()
                    drawerSearchHits.addAll(localHits)
                },
            )
            drawerSearchLoading = false
        }
    }

    private fun mergeHistoricalMessages(fetched: List<ChatMessage>) {
        if (fetched.isEmpty()) return
        val existingById = messages.associateBy { it.id }.toMutableMap()
        var changed = false
        for (m in fetched) {
            if (!existingById.containsKey(m.id)) {
                existingById[m.id] = m
                changed = true
            }
        }
        if (!changed) return
        val sorted = existingById.values.sortedWith(
            compareBy<ChatMessage> { if (it.id > 0L) 0 else 1 }
                .thenBy { if (it.id > 0L) it.id else it.timestampMs },
        )
        messages.clear()
        messages.addAll(sorted)
    }

    fun jumpToMessage(msgId: Long, channelId: String? = null) {
        jumpToMessageJob?.cancel()
        val target = messages.firstOrNull { it.id == msgId }
        val resolvedChannelId = target?.channelId ?: channelId ?: activeChannelId
        if (resolvedChannelId.isNotBlank()) {
            activeChannelId = resolvedChannelId
        }
        updateDrawerSearchQuery("")
        drawerOpen = false
        activeHomeTab = HomeTab.Chat
        scrollToMsgId = msgId
        highlightedMsgId = msgId

        if (target == null && resolvedChannelId.isNotBlank() && msgId > 0L) {
            jumpToMessageJob = scope.launch {
                var loaded = false
                var beforeId: Long? = messages
                    .filter { it.channelId == resolvedChannelId && it.id > 0L }
                    .minOfOrNull { it.id }
                repeat(10) {
                    val page = runCatching {
                        api.fetchChannelMessages(resolvedChannelId, beforeId = beforeId, limit = 100)
                    }.getOrNull().orEmpty()
                    if (page.isEmpty()) return@repeat
                    mergeHistoricalMessages(page.map { it.toUi(currentStrings) })
                    if (messages.any { it.id == msgId }) {
                        loaded = true
                        return@repeat
                    }
                    val nextBeforeId = page.minOfOrNull { it.id }
                    if (nextBeforeId == null || nextBeforeId == beforeId) return@repeat
                    beforeId = nextBeforeId
                }
                if (!loaded && scrollToMsgId == msgId) {
                    scrollToMsgId = null
                }
            }
        }
    }

    companion object {
        private const val AMBIENT_PREFS_NAME = "walnut_ui_prefs"
        private const val KEY_AMBIENT_MODE = "ambient_mode"
        private const val KEY_DELETED_TASK_IDS = "deleted_task_ids"
        private const val OLDER_HISTORY_PAGE_SIZE = 50
        private const val FIRST_PAGE_MESSAGES = 50
        private const val FIRST_PAGE_TASKS = 50
        private const val CACHED_CHANNEL_MESSAGES = 100
    }
}

@Composable
fun rememberWalnutUiState(): WalnutUiState {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(scope) {
        WalnutUiState(scope).apply {
            loadPersistedPreferences(context)
        }
    }
}
