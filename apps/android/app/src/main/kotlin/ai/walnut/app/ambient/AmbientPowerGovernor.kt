package ai.walnut.app.ambient

import ai.walnut.app.settings.WalnutPreferences
import ai.walnut.app.settings.ScheduledQuietHours
import android.content.Context
import java.time.LocalTime

/**
 * 纯 JVM 可测的 7×24 功耗与防空转护栏（Spec 6.3）：
 * - 低电量保护：电量 < 20% 且未充电 → PausedLowBattery；
 * - 夜间静默：默认 00:30–07:00，接入 Context 时优先读取用户配置的 [ScheduledQuietHours] → PausedQuietHours；
 * - 本机外放避让：isMusicActive → PausedPlayback；
 * - 持续噪声降级：1 分钟内人声占比 > 80% 且大多为无效噪声时，切换为“每 30 秒抽检 5 秒”的稀疏模式。
 */
class AmbientPowerGovernor(
    private val lowBatteryThreshold: Int = 20,
    private val quietStartMinutes: Int = 0 * 60 + 30, // 00:30
    private val quietEndMinutes: Int = 7 * 60,        // 07:00
    private val sparseCycleMs: Long = 30_000L,
    private val sparseActiveMs: Long = 5_000L,
    private val noiseWindowMs: Long = 60_000L,
    private val quietHoursProvider: (() -> ScheduledQuietHours?)? = null,
) {
    constructor(context: Context) : this(
        quietHoursProvider = {
            WalnutPreferences.getScheduledQuietHours(context.applicationContext ?: context)
        },
    )
    data class Signals(
        val batteryPercent: Int = 100,
        val isCharging: Boolean = false,
        val minuteOfDay: Int = 12 * 60,
        val isMusicActive: Boolean = false,
    )

    private val lock = Any()
    private var windowStartMs = -1L
    private var windowSpeechMs = 0L
    private var windowTotalSegments = 0
    private var windowNoiseSegments = 0
    private var sparseDegraded = false

    fun isQuietHour(minuteOfDay: Int): Boolean {
        val m = minuteOfDay.coerceIn(0, 24 * 60 - 1)
        val configured = quietHoursProvider?.invoke()
        if (configured != null) {
            return configured.isQuietAt(LocalTime.of(m / 60, m % 60))
        }
        return if (quietStartMinutes <= quietEndMinutes) {
            m in quietStartMinutes until quietEndMinutes
        } else {
            m >= quietStartMinutes || m < quietEndMinutes
        }
    }

    /** 若触发功耗暂停护栏，返回对应的暂停态；返回 null 表示允许正常监听。 */
    fun evaluatePauseReason(signals: Signals): AmbientRuntimeState? {
        if (signals.batteryPercent in 0 until lowBatteryThreshold && !signals.isCharging) {
            return AmbientRuntimeState.PausedLowBattery
        }
        if (isQuietHour(signals.minuteOfDay)) {
            return AmbientRuntimeState.PausedQuietHours
        }
        if (signals.isMusicActive) {
            return AmbientRuntimeState.PausedPlayback
        }
        return null
    }

    /** 记录一段切出的语音及其是否被判定为有效文本，用于持续嘈杂环境自动降级。 */
    fun recordSegmentOutcome(durationMs: Long, usefulText: Boolean, nowMs: Long) {
        synchronized(lock) {
            if (windowStartMs < 0L) {
                windowStartMs = nowMs
            }
            windowSpeechMs += durationMs.coerceAtLeast(0L)
            windowTotalSegments += 1
            if (!usefulText) windowNoiseSegments += 1

            val elapsed = nowMs - windowStartMs
            if (elapsed >= noiseWindowMs) {
                val speechRatio = windowSpeechMs.toDouble() / elapsed.coerceAtLeast(1L).toDouble()
                val noiseRatio = if (windowTotalSegments > 0) {
                    windowNoiseSegments.toDouble() / windowTotalSegments.toDouble()
                } else 0.0
                sparseDegraded = speechRatio > 0.80 && noiseRatio >= 0.70
                windowStartMs = nowMs
                windowSpeechMs = 0L
                windowTotalSegments = 0
                windowNoiseSegments = 0
            }
        }
    }

    fun isSparseDegraded(): Boolean = synchronized(lock) { sparseDegraded }

    /** 处于持续噪声降级态时，仅在每个 30 秒周期的前 5 秒放行采集与 VAD。 */
    fun shouldProcessFrame(nowMs: Long): Boolean = synchronized(lock) {
        if (!sparseDegraded) return true
        (nowMs % sparseCycleMs) < sparseActiveMs
    }

    fun reset() {
        synchronized(lock) {
            windowStartMs = -1L
            windowSpeechMs = 0L
            windowTotalSegments = 0
            windowNoiseSegments = 0
            sparseDegraded = false
        }
    }
}
