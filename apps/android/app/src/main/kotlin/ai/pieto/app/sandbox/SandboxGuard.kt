package ai.pieto.app.sandbox

import org.json.JSONObject

/** Default per-task cumulative sandbox execution budget (30 minutes). */
const val SANDBOX_BUDGET_MS = 30 * 60_000L
private const val SANDBOX_LOOP_WARN = 3
private const val SANDBOX_LOOP_STOP = 5
private const val SANDBOX_LOOP_HINT =
    "This exact command has failed several times in a row. Do not repeat it unchanged: read the error, then try a different approach."

enum class GuardSeverity { Warn, Stop }

data class SandboxGuardVerdict(
    val code: String,
    val severity: GuardSeverity,
    val repeatCount: Int,
    val hint: String,
)

/**
 * Per-task guard for sandbox command execution:
 * - Tracks cumulative command runtime against [budgetMs] and caps requested timeouts.
 * - Detects consecutive identical failing commands (warns at 3, stops at 5).
 */
class SandboxGuard(private val budgetMs: Long = SANDBOX_BUDGET_MS) {
    private var usedMs = 0L
    private var lastSignature: String? = null
    private var repeats = 0

    @Volatile
    var stop: SandboxGuardVerdict? = null
        private set

    @Synchronized
    fun usedMs(): Long = usedMs

    /** Non-null JSON error payload when cumulative budget is exhausted. */
    @Synchronized
    fun exhausted(): JSONObject? {
        if (usedMs < budgetMs) return null
        return JSONObject()
            .put("ok", false)
            .put("error", "sandbox_budget_exhausted")
            .put("message", "Sandbox commands in this task have used their ${budgetMs / 60_000} minutes.")
            .put("recoverable", false)
            .put("usedMs", usedMs)
    }

    /** Caps a requested command timeout (in ms) so a single call cannot overshoot the remaining budget. */
    @Synchronized
    fun capTimeoutMs(requestedMs: Long, minMs: Long = 1_000L, maxMs: Long = 120_000L): Long {
        val clamped = requestedMs.coerceIn(minMs, maxMs)
        val remaining = (budgetMs - usedMs).coerceAtLeast(minMs)
        return minOf(clamped, remaining)
    }

    /** Records a completed command execution and returns any loop-guard verdict. */
    @Synchronized
    fun recordResult(signature: String, ok: Boolean, durationMs: Long): SandboxGuardVerdict? {
        if (durationMs > 0L) usedMs += durationMs
        if (ok) {
            lastSignature = null
            repeats = 0
            return null
        }
        repeats = if (signature == lastSignature) repeats + 1 else 1
        lastSignature = signature
        if (repeats < SANDBOX_LOOP_WARN) return null
        val verdict = SandboxGuardVerdict(
            code = "sandbox_loop",
            severity = if (repeats >= SANDBOX_LOOP_STOP) GuardSeverity.Stop else GuardSeverity.Warn,
            repeatCount = repeats,
            hint = SANDBOX_LOOP_HINT,
        )
        if (verdict.severity == GuardSeverity.Stop) stop = verdict
        return verdict
    }
}
