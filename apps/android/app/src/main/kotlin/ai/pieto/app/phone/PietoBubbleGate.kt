package ai.pieto.app.phone

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Pieto's [UserGate] implementation bridging DSH-Go's [PhoneCore] / [SafetyGate] directly into
 * Pieto's fixed embedded `PhoneLiveBubbleCard` (via `PhoneBridgeServer`'s `/state`, `/confirm`,
 * `/resume`, `/stop` endpoints) plus high-priority background notifications.
 *
 * Deliberately draws ZERO floating overlay windows/balls/capsules on top of other apps.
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
        @Volatile var note: String = "",
    )

    @Volatile
    var attentionListener: AttentionListener? = null

    /** The Pieto chat-task id currently executing inside the bridge's active PhoneCore call. */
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

    override fun confirm(request: ConfirmRequest): Decision {
        val taskId = activeTaskId.ifBlank { "default" }
        if (isAborted(taskId) || Thread.currentThread().isInterrupted) {
            return Decision.STOP
        }
        val promptId = "cfm-${UUID.randomUUID().toString().take(8)}"
        val prompt = PendingConfirmation(
            promptId = promptId,
            taskId = taskId,
            action = if (request.firstInApp) "首次操作确认" else "敏感操作确认",
            target = request.sentence.take(120),
            appName = request.appLabel.orEmpty(),
            packageName = request.packageName.orEmpty(),
            reason = request.sentence,
            allowRound = request.allowRound,
        )
        val future = CompletableFuture<Decision>()
        pendingConfirmations[promptId] = PendingConfirmEntry(prompt, future)
        runCatching { attentionListener?.onConfirmationRequested(prompt) }

        return try {
            future.get(request.timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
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
        handoff(reason, timeoutMs, cause = null)

    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?): HandoffResult {
        val taskId = activeTaskId.ifBlank { "default" }
        if (isAborted(taskId) || Thread.currentThread().isInterrupted) {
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
        pendingHandoffs[taskId] = PendingHandoffEntry(taskId, fullReason, future)
        runCatching { attentionListener?.onHandoffRequested(taskId, fullReason) }

        return try {
            future.get(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            HandoffResult.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            HandoffResult.STOP
        } finally {
            pendingHandoffs.remove(taskId)
            runCatching { attentionListener?.onAttentionCleared(taskId) }
        }
    }

    fun resolveConfirmation(
        taskId: String?,
        promptId: String?,
        allow: Boolean,
        waiveApp: Boolean = false,
    ): Boolean {
        val entry = when {
            !promptId.isNullOrBlank() -> pendingConfirmations.remove(promptId)
            !taskId.isNullOrBlank() -> {
                val match = pendingConfirmations.entries.firstOrNull { it.value.prompt.taskId == taskId }
                match?.let { pendingConfirmations.remove(it.key) }
            }
            else -> {
                val firstKey = pendingConfirmations.keys.firstOrNull()
                firstKey?.let { pendingConfirmations.remove(it) }
            }
        } ?: return false

        val decision = when {
            !allow -> Decision.DENY
            waiveApp && entry.prompt.allowRound -> Decision.ALLOW_APP_FOR_TASK
            else -> Decision.ALLOW_ONCE
        }
        entry.future.complete(decision)
        return true
    }

    fun resolveHandoff(taskId: String?, note: String = ""): Boolean {
        val entry = when {
            !taskId.isNullOrBlank() -> pendingHandoffs.remove(taskId)
            else -> {
                val firstKey = pendingHandoffs.keys.firstOrNull()
                firstKey?.let { pendingHandoffs.remove(it) }
            }
        } ?: return false

        if (note.isNotBlank()) {
            lastHandoffNotes[entry.taskId] = note
        }
        entry.future.complete(HandoffResult.CONTINUE)
        return true
    }

    fun abortTask(taskId: String, reason: String = "stopped") {
        if (taskId.isNotBlank()) abortedTasks[taskId] = reason
        for ((key, entry) in pendingConfirmations.entries.toList()) {
            if (taskId.isBlank() || entry.prompt.taskId == taskId) {
                pendingConfirmations.remove(key)
                entry.future.complete(Decision.STOP)
            }
        }
        if (taskId.isBlank()) {
            for ((key, entry) in pendingHandoffs.entries.toList()) {
                pendingHandoffs.remove(key)
                entry.future.complete(HandoffResult.STOP)
            }
        } else {
            pendingHandoffs.remove(taskId)?.future?.complete(HandoffResult.STOP)
        }
    }

    fun abortAll(reason: String = "screen_off") {
        for ((key, entry) in pendingConfirmations.entries.toList()) {
            if (entry.prompt.taskId.isNotBlank()) abortedTasks[entry.prompt.taskId] = reason
            pendingConfirmations.remove(key)
            entry.future.complete(Decision.STOP)
        }
        for ((key, entry) in pendingHandoffs.entries.toList()) {
            abortedTasks[entry.taskId] = reason
            pendingHandoffs.remove(key)
            entry.future.complete(HandoffResult.STOP)
        }
    }
}
