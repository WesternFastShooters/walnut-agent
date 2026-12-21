package ai.walnut.app.phone.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 任务级安全熔断器：
 * - 拒绝按**时间窗口累计**（默认 10 分钟内 4 次即熔断），放行一次写操作**不会**清零；
 * - 写操作总步数到上限也熔断；
 * - 只有用户亲手点「好了，继续」（[resetAfterUserHandoff]）或任务结束（[reset]）才清零。
 *
 * 状态挂在 taskId 上（见 [TaskSafetyStore]），虚拟屏会话被回收/重建不影响计数。
 */
class SessionCircuitBreaker(
    val maxWriteActions: Int = 60,
    val maxConsecutiveRefusals: Int = 4,
    val refusalWindowMs: Long = 10 * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var writeActions: Int = 0
    private val refusals = ArrayDeque<Long>()

    private fun prune(now: Long) {
        while (refusals.isNotEmpty() && now - refusals.first() > refusalWindowMs) refusals.removeFirst()
    }

    @Synchronized
    fun refusalsInWindow(): Int {
        prune(clock())
        return refusals.size
    }

    @Synchronized
    fun checkBeforeWrite(): String? {
        prune(clock())
        if (refusals.size >= maxConsecutiveRefusals) {
            return "【安全熔断】本任务短时间内多次触发安全拦截（${refusals.size} 次），已自动锁定操控以防失控。请停止重试，调用 phone_handoff 向用户说明情况，由用户确认后再继续。"
        }
        if (writeActions >= maxWriteActions) {
            return "【安全熔断】本任务连续操控步骤已达上限（$maxWriteActions 步），已暂停自动操作，请调用 phone_handoff 请用户确认进度后再继续。"
        }
        return null
    }

    @Synchronized
    fun recordWriteAllowed() {
        writeActions++
    }

    @Synchronized
    fun recordSafetyRefusal() {
        val now = clock()
        prune(now)
        refusals.addLast(now)
    }

    @Synchronized
    fun resetAfterUserHandoff() {
        writeActions = 0
        refusals.clear()
    }

    @Synchronized
    fun reset() {
        writeActions = 0
        refusals.clear()
    }
}

/** 一个任务的安全状态：熔断器 + 「用户已拒绝」记忆。 */
class TaskSafetyState(
    val breaker: SessionCircuitBreaker,
    val guard: SessionSafetyGuard = SessionSafetyGuard(),
)

/**
 * 按 taskId 保存安全状态，与虚拟屏会话生命周期解耦：会话因空闲回收、rebind、被别的任务顶掉后重建，
 * 熔断计数与拒绝记忆都还在；只有任务 stop（[clear]）才清掉。容量有上限，按最近使用淘汰最旧的任务。
 */
class TaskSafetyStore(
    private val maxTasks: Int = 64,
    private val breakerFactory: () -> SessionCircuitBreaker = { SessionCircuitBreaker() },
) {
    private val states = object : LinkedHashMap<String, TaskSafetyState>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TaskSafetyState>?): Boolean = size > maxTasks
    }

    @Synchronized
    fun of(taskId: String): TaskSafetyState = states.getOrPut(taskId.ifBlank { "default" }) { TaskSafetyState(breakerFactory()) }

    @Synchronized
    fun clear(taskId: String?) {
        if (taskId.isNullOrBlank()) states.clear() else states.remove(taskId)
    }

    @Synchronized
    fun contains(taskId: String): Boolean = states.containsKey(taskId)
}

/**
 * Bounded, secret-redacting security audit trail for Phone Use and Android Shell actions.
 */
object PhoneSecurityAudit {
    private const val MAX_ENTRIES = 200
    private const val MAX_DETAIL_CHARS = 160

    data class AuditEvent(
        val timestampMs: Long,
        val taskId: String,
        val tool: String,
        val packageName: String,
        val decision: String,
        val category: String,
        val detail: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("timestampMs", timestampMs)
            put("taskId", taskId)
            put("tool", tool)
            put("packageName", packageName)
            put("decision", decision)
            put("category", category)
            put("detail", detail)
        }
    }

    private val OTP_REGEX = Regex(
        "(验证码|校验码|动态码|动态密码|确认码|安全码|口令码|verification\\s*code|passcode|otp)\\s*[:：]?\\s*(\\d{4,8})",
        RegexOption.IGNORE_CASE,
    )
    private val PASSWORD_REGEX = Regex(
        "(密码|口令|password|passcode|pin|cvv)\\s*[:：=]?\\s*([^\\s,，;；\"'」】]{3,32})",
        RegexOption.IGNORE_CASE,
    )

    private val buffer = ArrayDeque<AuditEvent>(MAX_ENTRIES)

    fun redact(text: String): String {
        if (text.isBlank()) return ""
        var out = text.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        out = OTP_REGEX.replace(out) { m -> "${m.groupValues[1]}:***" }
        out = PASSWORD_REGEX.replace(out) { m -> "${m.groupValues[1]}:***" }
        return if (out.length <= MAX_DETAIL_CHARS) out else out.take(MAX_DETAIL_CHARS - 1) + "…"
    }

    /** 给用户看的确认预览：只打码验证码/密码，不截断（截断会让尾部藏内容）。 */
    fun redactForPreview(text: String): String {
        if (text.isBlank()) return ""
        var out = text.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        out = OTP_REGEX.replace(out) { m -> "${m.groupValues[1]}:***" }
        out = PASSWORD_REGEX.replace(out) { m -> "${m.groupValues[1]}:***" }
        return out
    }

    @Synchronized
    fun record(
        taskId: String,
        tool: String,
        packageName: String,
        decision: String,
        category: String,
        detail: String,
    ) {
        if (buffer.size >= MAX_ENTRIES) {
            buffer.removeFirst()
        }
        buffer.addLast(
            AuditEvent(
                timestampMs = System.currentTimeMillis(),
                taskId = taskId,
                tool = tool,
                packageName = packageName,
                decision = decision,
                category = category,
                detail = redact(detail),
            ),
        )
    }

    @Synchronized
    fun recent(taskId: String? = null, limit: Int = 50): List<AuditEvent> {
        val capped = limit.coerceIn(1, MAX_ENTRIES)
        val filtered = if (taskId.isNullOrBlank()) buffer.toList() else buffer.filter { it.taskId == taskId }
        return if (filtered.size <= capped) filtered else filtered.takeLast(capped)
    }

    @Synchronized
    fun toJsonArray(taskId: String? = null, limit: Int = 50): JSONArray = JSONArray().apply {
        for (event in recent(taskId, limit)) {
            put(event.toJson())
        }
    }

    @Synchronized
    fun clear() {
        buffer.clear()
    }
}
