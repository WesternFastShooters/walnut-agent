package ai.walnut.app.ambient

import java.util.ArrayDeque
import kotlin.math.sqrt

/**
 * 低延迟连续音频流门控。
 *
 * 输入一帧就立即输出一帧：本地 VAD 判定为说话时输出原声（必要时做音量归一），否则输出等长静音。
 * 声纹分类在后台并行运行，只给后续音频帧补说话人标签，不再让声音等声纹结果。
 * 最近音频只保留有限时长，用于声纹分类和音量归一。
 */
class StreamingAudioGate(
    private val retainMs: Long = 2_000L,
    private val classifyWindowMs: Long = 1_600L,
    private val minSpeechMsForClassify: Long = 1_300L,
    private val classifyIntervalMs: Long = 300L,
    private val targetRms: Float = 0.30f,
    private val maxGain: Float = 12f,
    private val minAudibleRms: Float = 0.0008f,
) {
    data class ClassifyRequest(
        val samples: FloatArray,
        val sampleRate: Int,
        val session: Long,
        val fromSeq: Long,
        val toSeq: Long,
        val requestedAtMs: Long = 0L,
    )

    /** 输出帧附带说话人标签（已知时为说话人，尚未识别时为 null）。 */
    data class LabeledFrame(
        val samples: FloatArray,
        val speaker: String?,
    )

    data class GateStats(
        val inputFrames: Long,
        val outputFrames: Long,
        val outputAudioFrames: Long,
        val outputSilenceFrames: Long,
        val outputUndecidedFrames: Long,
        val classifyRequests: Long,
        val decisionUser: Long,
        val decisionOther: Long,
        val decisionKnown: Long,
        val decisionUnknown: Long,
        val lastDecisionLatencyMs: Long,
        val maxDecisionLatencyMs: Long,
        val lastDecision: String,
    )

    private class BufferedFrame(
        val seq: Long,
        val samples: FloatArray,
        val endMs: Long,
        val speech: Boolean,
    )

    private val buffered = ArrayDeque<BufferedFrame>()
    private var sampleRate = 16_000
    private var timelineMs = 0L
    private var seqCounter = 0L
    private var vadSpeaking = false
    private var speechMsInSession = 0L
    private var session = 0L
    private var classifyInFlight = false
    private var lastClassifyMs = Long.MIN_VALUE
    private var lastDecision: String = "unknown"
    private var currentSpeaker: String? = null
    private var cachedGain = 1f
    private var framesSinceGain = 0
    private var statInputFrames = 0L
    private var statOutputFrames = 0L
    private var statOutputAudioFrames = 0L
    private var statOutputSilenceFrames = 0L
    private var statOutputUndecidedFrames = 0L
    private var statClassifyRequests = 0L
    private var statDecisionUser = 0L
    private var statDecisionOther = 0L
    private var statDecisionKnown = 0L
    private var statDecisionUnknown = 0L
    private var statLastDecisionLatencyMs = 0L
    private var statMaxDecisionLatencyMs = 0L

    val lastSpeakerDecision: String
        @Synchronized get() = lastDecision

    /**
     * 喂入一帧采集音频，并立即返回对应的输出帧。
     *
     * @param speakingNow 本地 VAD 在当前帧之后是否处于说话态。
     * @return 与输入等长的一帧；说话帧为原声，非说话帧为等长静音。
     */
    fun onFrame(
        frame: FloatArray,
        sr: Int,
        speakingNow: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<FloatArray> = onFrameLabeled(frame, sr, speakingNow, nowMs).map { it.samples }

    /** 与 [onFrame] 相同，但输出帧同时携带当前已识别的说话人标签。 */
    fun onFrameLabeled(
        frame: FloatArray,
        sr: Int,
        speakingNow: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<LabeledFrame> {
        if (frame.isEmpty()) return emptyList()
        synchronized(this) {
            if (sampleRate != sr) {
                sampleRate = sr
                resetState()
            }
            val frameMs = frameMsOf(frame)
            val audible = speakingNow && rmsOf(frame) >= minAudibleRms
            statInputFrames += 1L
            timelineMs += frameMs
            seqCounter += 1L
            buffered.addLast(BufferedFrame(seqCounter, frame.copyOf(), timelineMs, audible))

            if (speakingNow) {
                if (!vadSpeaking) {
                    session += 1L
                    speechMsInSession = 0L
                    classifyInFlight = false
                    lastClassifyMs = Long.MIN_VALUE
                }
                vadSpeaking = true
                speechMsInSession += frameMs
            } else {
                if (vadSpeaking) {
                    session += 1L
                    speechMsInSession = 0L
                    classifyInFlight = false
                    lastClassifyMs = Long.MIN_VALUE
                }
                vadSpeaking = false
            }

            val keepFromMs = timelineMs - retainMs
            while (buffered.isNotEmpty() && buffered.first().endMs <= keepFromMs) {
                buffered.removeFirst()
            }

            val output = if (!audible) {
                statOutputSilenceFrames += 1L
                LabeledFrame(FloatArray(frame.size), null)
            } else {
                framesSinceGain += 1
                if (framesSinceGain >= 10) {
                    framesSinceGain = 0
                    cachedGain = gainForRecentSpeech(1_000L)
                }
                val gain = cachedGain
                val samples = if (gain <= 1.01f) {
                    frame.copyOf()
                } else {
                    FloatArray(frame.size) { (frame[it] * gain).coerceIn(-1f, 1f) }
                }
                if (currentSpeaker == null) statOutputUndecidedFrames += 1L
                statOutputAudioFrames += 1L
                LabeledFrame(samples, currentSpeaker)
            }
            statOutputFrames += 1L
            return listOf(output)
        }
    }

    /** 到达分类间隔且本次说话时长足够时返回快照；同时标记分类进行中。 */
    fun takeClassifyRequest(nowMs: Long = System.currentTimeMillis()): ClassifyRequest? {
        synchronized(this) {
            if (!vadSpeaking || classifyInFlight) return null
            if (speechMsInSession < minSpeechMsForClassify) return null
            if (lastClassifyMs != Long.MIN_VALUE && nowMs - lastClassifyMs < classifyIntervalMs) return null
            val picked = pickWindow(classifyWindowMs, speechOnly = false) ?: return null
            if (picked.isEmpty()) return null
            var total = 0
            for (f in picked) total += f.samples.size
            if (total <= 0) return null
            val samples = FloatArray(total)
            var offset = 0
            for (f in picked) {
                System.arraycopy(f.samples, 0, samples, offset, f.samples.size)
                offset += f.samples.size
            }
            classifyInFlight = true
            lastClassifyMs = nowMs
            statClassifyRequests += 1L
            return ClassifyRequest(
                samples = samples,
                sampleRate = sampleRate,
                session = session,
                fromSeq = picked.first().seq,
                toSeq = picked.last().seq,
                requestedAtMs = nowMs,
            )
        }
    }

    /**
     * 记录声纹分类结果。声音已经实时发给云端，这里只更新后续音频帧的说话人标记。
     * 主动响应需要同时听到用户本人和周围旁人的声音，因此四类说话人身份都放行原声；
     * 声纹分类只用于身份标记、本地事件和统计，不把任何说话人的声音替换成静音。
     */
    fun onDecision(
        speaker: String,
        request: ClassifyRequest,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(this) {
            classifyInFlight = false
            lastDecision = speaker
            currentSpeaker = speaker
            when (speaker) {
                "user" -> statDecisionUser += 1L
                "other" -> statDecisionOther += 1L
                "known" -> statDecisionKnown += 1L
                else -> statDecisionUnknown += 1L
            }
            if (request.requestedAtMs > 0L) {
                val latency = (nowMs - request.requestedAtMs).coerceAtLeast(0L)
                statLastDecisionLatencyMs = latency
                if (latency > statMaxDecisionLatencyMs) {
                    statMaxDecisionLatencyMs = latency
                }
            }
        }
    }

    /** 模式切换、暂停或停止采集时清空历史缓冲和说话人状态。 */
    fun reset(emitTail: Boolean = false): List<FloatArray> {
        synchronized(this) {
            resetState()
            return emptyList()
        }
    }

    fun snapshotStats(): GateStats = synchronized(this) {
        GateStats(
            inputFrames = statInputFrames,
            outputFrames = statOutputFrames,
            outputAudioFrames = statOutputAudioFrames,
            outputSilenceFrames = statOutputSilenceFrames,
            outputUndecidedFrames = statOutputUndecidedFrames,
            classifyRequests = statClassifyRequests,
            decisionUser = statDecisionUser,
            decisionOther = statDecisionOther,
            decisionKnown = statDecisionKnown,
            decisionUnknown = statDecisionUnknown,
            lastDecisionLatencyMs = statLastDecisionLatencyMs,
            maxDecisionLatencyMs = statMaxDecisionLatencyMs,
            lastDecision = lastDecision,
        )
    }

    private fun resetState() {
        buffered.clear()
        timelineMs = 0L
        vadSpeaking = false
        speechMsInSession = 0L
        session += 1L
        classifyInFlight = false
        lastClassifyMs = Long.MIN_VALUE
        lastDecision = "unknown"
        currentSpeaker = null
        cachedGain = 1f
        framesSinceGain = 0
    }

    private fun pickWindow(windowMs: Long, speechOnly: Boolean): List<BufferedFrame>? {
        if (buffered.isEmpty()) return null
        val target = ((windowMs * sampleRate) / 1_000L).toInt().coerceAtLeast(1)
        val all = buffered.toList()
        var total = 0
        var startIndex = all.size
        for (i in all.indices.reversed()) {
            if (speechOnly && !all[i].speech) continue
            total += all[i].samples.size
            startIndex = i
            if (total >= target) break
        }
        if (total <= 0) return null
        return all.subList(startIndex, all.size).filter { !speechOnly || it.speech }
    }

    private fun gainForRecentSpeech(windowMs: Long): Float {
        val picked = pickWindow(windowMs, speechOnly = true) ?: return 1f
        var sumSq = 0.0
        var count = 0
        for (f in picked) {
            for (s in f.samples) sumSq += s.toDouble() * s.toDouble()
            count += f.samples.size
        }
        if (count <= 0) return 1f
        val rms = sqrt(sumSq / count).toFloat()
        if (rms <= 1e-4f) return 1f
        return (targetRms / rms).coerceIn(1f, maxGain)
    }

    private fun rmsOf(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) sumSq += s.toDouble() * s.toDouble()
        return sqrt(sumSq / samples.size).toFloat()
    }

    private fun frameMsOf(samples: FloatArray): Long =
        ((samples.size * 1_000L) / sampleRate).coerceAtLeast(1L)
}
