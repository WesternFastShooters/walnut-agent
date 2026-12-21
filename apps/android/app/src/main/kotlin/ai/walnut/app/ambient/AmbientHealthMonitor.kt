package ai.walnut.app.ambient

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「听你所听」对外如实展示的运行状态（Spec 6.5 / 7.4）：
 * 设置页与通知栏严格绑定此状态，绝不“假装在听”。
 */
enum class AmbientRuntimeState(val labelZh: String) {
    Stopped("未开启"),
    Running("正在旁听"),
    WaitingEngine("等待引擎就绪"),
    PausedConflict("已暂停（通话/录音中）"),
    PausedPlayback("已暂停（媒体外放中）"),
    PausedLowBattery("已暂停（电量低）"),
    PausedQuietHours("已暂停（夜间静默）"),
    NeedsUserResume("需要点一下恢复"),
    ModelMissing("语音模型未就绪"),
    Degraded("推理异常，已降级");

    val isActivelyListening: Boolean
        get() = this == Running
}

/**
 * 纯 JVM 可测的健康状态机（Spec 7.3 / 7.4）：
 * - 引擎探活：连续 [engineFailureThreshold] 次失败进入 WaitingEngine，恢复后回调 [onEngineRecovered]；
 * - 假活判定：录音连续全零触发 NeedsUserResume；
 * - 推理看门狗：1 小时内超时达 [inferenceTimeoutLimit] 次进入 Degraded。
 */
class AmbientHealthMonitor(
    private val engineFailureThreshold: Int = 3,
    private val inferenceTimeoutLimit: Int = 3,
    private val inferenceTimeoutWindowMs: Long = 60 * 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val _state = MutableStateFlow(AmbientRuntimeState.Stopped)
    val state: StateFlow<AmbientRuntimeState> = _state.asStateFlow()

    private val lock = Any()
    private var engineFailures = 0
    private var engineWasDown = false
    private val timeoutTimestamps = ArrayDeque<Long>()

    fun setState(newState: AmbientRuntimeState) {
        _state.value = newState
    }

    /**
     * 记录一次 `/api/ambient/status` 探活结果。
     * @return 当引擎从离线恢复为在线时返回 true，调用方可立即补发积压队列并同步模式。
     */
    fun recordEngineProbe(ok: Boolean): Boolean {
        synchronized(lock) {
            if (ok) {
                val recovered = engineWasDown
                engineFailures = 0
                engineWasDown = false
                if (_state.value == AmbientRuntimeState.WaitingEngine) {
                    _state.value = AmbientRuntimeState.Running
                }
                return recovered
            } else {
                engineFailures += 1
                if (engineFailures >= engineFailureThreshold) {
                    engineWasDown = true
                    if (_state.value == AmbientRuntimeState.Running) {
                        _state.value = AmbientRuntimeState.WaitingEngine
                    }
                }
                return false
            }
        }
    }

    /** 录音层连续 10s 全零，标记为假活，要求用户点按恢复。 */
    fun reportDeadMic() {
        synchronized(lock) {
            _state.value = AmbientRuntimeState.NeedsUserResume
        }
    }

    /**
     * 记录一次单句转写超时（> 5s）。
     * @return 若 1 小时内超时次数达到上限并进入降级态，返回 true。
     */
    fun recordInferenceTimeout(): Boolean {
        synchronized(lock) {
            val now = clock()
            val cutoff = now - inferenceTimeoutWindowMs
            while (timeoutTimestamps.isNotEmpty() && timeoutTimestamps.first() < cutoff) {
                timeoutTimestamps.removeFirst()
            }
            timeoutTimestamps.addLast(now)
            if (timeoutTimestamps.size >= inferenceTimeoutLimit) {
                _state.value = AmbientRuntimeState.Degraded
                return true
            }
            return false
        }
    }

    fun reset() {
        synchronized(lock) {
            engineFailures = 0
            engineWasDown = false
            timeoutTimestamps.clear()
            _state.value = AmbientRuntimeState.Stopped
        }
    }
}
