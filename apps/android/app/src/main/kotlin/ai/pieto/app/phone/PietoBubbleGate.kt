package ai.pieto.app.phone

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class Decision {
    ALLOW,
    DENY,
    STOP,
    TIMEOUT,
}

enum class HandoffResult {
    CONTINUE,
    STOP,
    TIMEOUT,
}

enum class HandoffCause {
    SECRET,
    SYSTEM,
    DENY_LIST,
}

data class ConfirmRequest(
    val sentence: String,
    val target: String = "",
    val appLabel: String? = null,
    val packageName: String? = null,
    val firstInApp: Boolean = false,
    val timeoutMs: Long = 120_000L,
    /** 归属任务；为空时用 [PietoBubbleGate.activeTaskId]（/tool 调用期间由桥设置）。 */
    val taskId: String? = null,
)

interface UserGate {
    fun status(text: String?)
    fun status(text: String?, ifCurrent: (() -> Unit) -> Boolean)
    fun confirm(request: ConfirmRequest): Decision
    fun handoff(reason: String, timeoutMs: Long): HandoffResult
    fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?): HandoffResult
}

internal object SafetyRules {
    const val OWN_PACKAGE = "ai.pieto.app"

    fun quoteText(text: String, maxLen: Int = 60): String {
        val clean = text.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        return if (clean.length <= maxLen) clean else clean.take(maxLen - 1) + "…"
    }
}

/**
 * Pieto's [UserGate] implementation bridging Phone Use safety checks directly into
 * Pieto's fixed embedded `PhoneLiveBubbleCard` plus high-priority background notifications.
 *
 * 安全边界：确认（[resolveConfirmation]）与接管恢复（[resolveHandoff]）**只能在 App 进程内**由用户界面直接调用。
 * HTTP 桥的 `/confirm`、`/resume` 已一律拒绝——桥 token 会注入 Node 运行时环境，被注入的 Agent 可能读到，
 * 若还能走 HTTP 批准，用户确认就形同虚设。`/state` 只读展示待确认卡片，`/stop` 只会让任务更安全。
 */
class PietoBubbleGate : UserGate {
    companion object {
        val shared = PietoBubbleGate()
    }

    interface AttentionListener {
        fun onConfirmationRequested(prompt: PendingConfirmation)
        fun onHandoffRequested(taskId: String, reason: String)
        fun onAttentionCleared(taskId: String)
        fun onStatusChanged(taskId: String, statusText: String?)
    }

    private data class PendingConfirmEntry(
        val prompt: PendingConfirmation,
        val future: CompletableFuture<Decision>,
    )

    private data class PendingHandoffEntry(
        val taskId: String,
        val reason: String,
        val future: CompletableFuture<HandoffResult>,
    )

    @Volatile
    var attentionListener: AttentionListener? = null

    @Volatile
    var activeTaskId: String = ""

    @Volatile
    var currentStatusText: String? = null
        private set

    private val pendingConfirmations = ConcurrentHashMap<String, PendingConfirmEntry>()
    private val pendingHandoffs = ConcurrentHashMap<String, PendingHandoffEntry>()
    private val lastHandoffNotes = ConcurrentHashMap<String, String>()
    private val abortedTasks = ConcurrentHashMap<String, String>()

    fun clearAborted(taskId: String) {
        if (taskId.isNotEmpty()) abortedTasks.remove(taskId)
    }

    fun isAborted(taskId: String): Boolean = taskId.isNotEmpty() && abortedTasks.containsKey(taskId)

    fun consumeHandoffNote(taskId: String): String =
        if (taskId.isNotEmpty()) lastHandoffNotes.remove(taskId).orEmpty() else ""

    fun currentPendingConfirmation(taskId: String? = null): PendingConfirmation? {
        if (!taskId.isNullOrBlank()) {
            return pendingConfirmations.values.firstOrNull { it.prompt.taskId == taskId }?.prompt
        }
        return pendingConfirmations.values.firstOrNull()?.prompt
    }

    fun currentHandoffReason(taskId: String? = null): String? {
        if (!taskId.isNullOrBlank()) {
            return pendingHandoffs[taskId]?.reason
        }
        return pendingHandoffs.values.firstOrNull()?.reason
    }

    override fun status(text: String?) {
        currentStatusText = text
        val tid = activeTaskId
        runCatching { attentionListener?.onStatusChanged(tid, text) }
    }

    override fun status(text: String?, ifCurrent: (() -> Unit) -> Boolean) {
        ifCurrent {
            currentStatusText = text
            val tid = activeTaskId
            runCatching { attentionListener?.onStatusChanged(tid, text) }
        }
    }

    fun hasPendingAttention(taskId: String): Boolean =
        pendingHandoffs.containsKey(taskId) || pendingConfirmations.values.any { it.prompt.taskId == taskId }

    override fun confirm(request: ConfirmRequest): Decision {
        val taskId = request.taskId?.takeIf { it.isNotBlank() } ?: activeTaskId.ifBlank { "default" }
        if (isAborted(taskId) || Thread.currentThread().isInterrupted) {
            return Decision.STOP
        }
        val promptId = "cfm-${UUID.randomUUID().toString().take(8)}"
        val prompt = PendingConfirmation(
            promptId = promptId,
            taskId = taskId,
            action = if (request.firstInApp) "首次操作确认" else "敏感操作确认",
            target = request.target.ifBlank { request.sentence.take(120) },
            appName = request.appLabel.orEmpty(),
            packageName = request.packageName.orEmpty(),
            reason = request.sentence,
        )
        val future = CompletableFuture<Decision>()
        pendingConfirmations[promptId] = PendingConfirmEntry(prompt, future)
        runCatching { attentionListener?.onConfirmationRequested(prompt) }

        return try {
            SerialWorker.runUserWait {
                future.get(request.timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            Decision.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Decision.STOP
        } finally {
            pendingConfirmations.remove(promptId)
            runCatching { attentionListener?.onAttentionCleared(taskId) }
        }
    }

    override fun handoff(reason: String, timeoutMs: Long): HandoffResult =
        handoff(reason = reason, timeoutMs = timeoutMs, cause = null, taskId = null)

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?): HandoffResult =
        handoff(reason = reason, timeoutMs = timeoutMs, cause = cause, taskId = null)

    fun handoff(
        reason: String,
        timeoutMs: Long,
        cause: HandoffCause? = null,
        taskId: String?,
    ): HandoffResult {
        val resolvedTaskId = taskId?.takeIf { it.isNotBlank() } ?: activeTaskId.ifBlank { "default" }
        if (isAborted(resolvedTaskId) || Thread.currentThread().isInterrupted) {
            return HandoffResult.STOP
        }
        val prefix = when (cause) {
            HandoffCause.SECRET -> "【密码/验证码需手动输入】"
            HandoffCause.SYSTEM -> "【系统设置页需手动操作】"
            HandoffCause.DENY_LIST -> "【受保护应用需手动操作】"
            null -> ""
        }
        val fullReason = if (prefix.isNotEmpty() && !reason.startsWith(prefix)) "$prefix$reason" else reason
        val future = CompletableFuture<HandoffResult>()
        val entry = PendingHandoffEntry(resolvedTaskId, fullReason, future)
        pendingHandoffs[resolvedTaskId] = entry
        if (isAborted(resolvedTaskId) || Thread.currentThread().isInterrupted) {
            pendingHandoffs.remove(resolvedTaskId, entry)
            return HandoffResult.STOP
        }
        runCatching { attentionListener?.onHandoffRequested(resolvedTaskId, fullReason) }

        return try {
            SerialWorker.runUserWait {
                future.get(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            HandoffResult.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            HandoffResult.STOP
        } finally {
            pendingHandoffs.remove(resolvedTaskId, entry)
            runCatching { attentionListener?.onAttentionCleared(resolvedTaskId) }
        }
    }

    /**
     * 进程内确认：必须带 promptId，且该 prompt 必须属于 [taskId]；不再按 taskId「取第一个」兜底，
     * 防止用户点的是 A、批准的却是 B。确认始终是单次的。
     */
    fun resolveConfirmation(taskId: String?, promptId: String?, allow: Boolean): Boolean {
        if (promptId.isNullOrBlank() || taskId.isNullOrBlank()) return false
        val entry = pendingConfirmations[promptId] ?: return false
        if (entry.prompt.taskId != taskId) return false
        val decision = if (allow) Decision.ALLOW else Decision.DENY
        return entry.future.complete(decision)
    }

    /** 进程内恢复人工接管：必须指明 taskId。 */
    fun resolveHandoff(taskId: String?, note: String): Boolean {
        if (taskId.isNullOrBlank()) return false
        val entry = pendingHandoffs[taskId] ?: return false
        if (note.isNotBlank()) {
            lastHandoffNotes[entry.taskId] = note.trim()
        }
        return entry.future.complete(HandoffResult.CONTINUE)
    }

    fun abortTask(taskId: String?, reason: String) {
        val tid = taskId?.takeIf { it.isNotBlank() } ?: activeTaskId.takeIf { it.isNotBlank() }
        if (!tid.isNullOrBlank()) {
            abortedTasks[tid] = reason
            pendingConfirmations.values
                .filter { it.prompt.taskId == tid }
                .forEach { it.future.complete(Decision.STOP) }
            pendingHandoffs[tid]?.future?.complete(HandoffResult.STOP)
            runCatching { attentionListener?.onAttentionCleared(tid) }
        } else {
            pendingConfirmations.values.forEach { it.future.complete(Decision.STOP) }
            pendingHandoffs.values.forEach { it.future.complete(HandoffResult.STOP) }
        }
    }
}
