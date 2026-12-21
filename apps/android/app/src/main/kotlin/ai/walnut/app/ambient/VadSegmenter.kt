package ai.walnut.app.ambient

import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.ArrayDeque
import kotlin.math.sqrt

/** 切出的一段完整人声片段（16kHz 单声道归一化 FloatArray）。 */
data class UtteranceSegment(
    val samples: FloatArray,
    val sampleRate: Int,
    val durationMs: Long,
    val endedAtMs: Long,
)

/** 端侧人声切句器接口（Spec 第三章 L1 + L2）。 */
interface VadSegmenter {
    fun isAvailable(): Boolean = true
    /** 当前是否处于连续说话态（用于流式上行门控，不等整句结束）。 */
    fun isSpeechActive(): Boolean = false
    fun acceptFrame(frame: FloatArray, sampleRate: Int = 16_000, nowMs: Long = System.currentTimeMillis()): List<UtteranceSegment>
    fun flush(sampleRate: Int = 16_000, nowMs: Long = System.currentTimeMillis()): List<UtteranceSegment>
    fun reset()
    fun close() {}
}

/**
 * 纯 JVM 可测的自适应能量 + 停顿切句器：
 * - 静音时自适应追踪底噪，低于底噪直接跳过；
 * - 连续 [minSpeechMs] 超过门槛确认进入说话态（保留 [preRollMs] 前置缓冲避免吞首字）；
 * - 静音持续 [silenceEndMs]（默认 800ms）或单句满 [maxUtteranceMs]（默认 15s）截断输出。
 *
 * 仅供 JVM 单元测试与 debug 回放使用，不作为生产环境神经 VAD 失败的静默回退实现。
 */
class EnergyVadSegmenter(
    private val minSpeechMs: Long = 240L,
    private val silenceEndMs: Long = 800L,
    private val maxUtteranceMs: Long = 15_000L,
    private val preRollFrames: Int = 8,
    private val minRmsFloor: Float = 0.012f,
    private val speechRatio: Float = 2.4f,
) : VadSegmenter {

    private var noiseFloor = minRmsFloor
    private var inSpeech = false
    private var pendingVoiceMs = 0L
    private var silenceMs = 0L
    private var speechMs = 0L

    private val preRoll = ArrayDeque<FloatArray>()
    private val activeChunks = ArrayList<FloatArray>()
    private var activeSampleCount = 0

    override fun isSpeechActive(): Boolean = inSpeech

    override fun acceptFrame(frame: FloatArray, sampleRate: Int, nowMs: Long): List<UtteranceSegment> {
        if (frame.isEmpty()) return emptyList()
        val frameMs = ((frame.size * 1_000L) / sampleRate).coerceAtLeast(1L)
        val rms = computeRms(frame)
        val threshold = maxOf(minRmsFloor, noiseFloor * speechRatio)
        val isVoice = rms >= threshold

        val emitted = ArrayList<UtteranceSegment>(1)

        if (!inSpeech) {
            // 仅在安静段慢速更新自适应底噪
            if (!isVoice) {
                noiseFloor = (noiseFloor * 0.96f + rms * 0.04f).coerceIn(minRmsFloor * 0.5f, 0.08f)
                pendingVoiceMs = 0L
                pushPreRoll(frame)
            } else {
                pushPreRoll(frame)
                pendingVoiceMs += frameMs
                if (pendingVoiceMs >= minSpeechMs) {
                    inSpeech = true
                    silenceMs = 0L
                    speechMs = 0L
                    activeChunks.clear()
                    activeSampleCount = 0
                    while (preRoll.isNotEmpty()) {
                        val c = preRoll.removeFirst()
                        activeChunks.add(c)
                        activeSampleCount += c.size
                        speechMs += ((c.size * 1_000L) / sampleRate).coerceAtLeast(1L)
                    }
                }
            }
        } else {
            activeChunks.add(frame.copyOf())
            activeSampleCount += frame.size
            speechMs += frameMs

            if (isVoice) {
                silenceMs = 0L
            } else {
                silenceMs += frameMs
            }

            if (silenceMs >= silenceEndMs || speechMs >= maxUtteranceMs) {
                emitActive(sampleRate, nowMs)?.let { emitted.add(it) }
            }
        }

        return emitted
    }

    override fun flush(sampleRate: Int, nowMs: Long): List<UtteranceSegment> {
        if (!inSpeech || activeSampleCount == 0) {
            reset()
            return emptyList()
        }
        val seg = emitActive(sampleRate, nowMs)
        return if (seg != null) listOf(seg) else emptyList()
    }

    override fun reset() {
        inSpeech = false
        pendingVoiceMs = 0L
        silenceMs = 0L
        speechMs = 0L
        preRoll.clear()
        activeChunks.clear()
        activeSampleCount = 0
    }

    private fun pushPreRoll(frame: FloatArray) {
        while (preRoll.size >= preRollFrames) {
            preRoll.removeFirst()
        }
        preRoll.addLast(frame.copyOf())
    }

    private fun emitActive(sampleRate: Int, nowMs: Long): UtteranceSegment? {
        if (activeSampleCount <= 0) {
            reset()
            return null
        }
        val merged = FloatArray(activeSampleCount)
        var offset = 0
        for (c in activeChunks) {
            System.arraycopy(c, 0, merged, offset, c.size)
            offset += c.size
        }
        val durMs = ((merged.size * 1_000L) / sampleRate).coerceAtLeast(1L)
        reset()
        return if (durMs >= minSpeechMs) {
            UtteranceSegment(
                samples = merged,
                sampleRate = sampleRate,
                durationMs = durMs,
                endedAtMs = nowMs,
            )
        } else {
            null
        }
    }

    private fun computeRms(samples: FloatArray): Float {
        var sumSq = 0.0
        for (s in samples) sumSq += (s * s).toDouble()
        return sqrt(sumSq / samples.size).toFloat()
    }
}

/**
 * Sherpa-ONNX Silero VAD 切句器（Spec 第三章 L2）：
 * - 先过 L1 极轻音量门限（安静时连 Silero VAD 都不唤醒）；
 * - 模型缺失或加载失败时显式不可用（[isAvailable] 返回 false），绝不静默回退到能量阈值切句。
 */
class SherpaSileroVadSegmenter(
    private val modelFile: File,
    private val sampleRate: Int = 16_000,
    private val minRmsGate: Float = 0.00025f,
    private val minSilenceSec: Float = 0.7f,
    private val minSpeechSec: Float = 0.12f,
    private val maxSpeechSec: Float = 15.0f,
) : VadSegmenter {
    companion object {
        private const val TAG = "SherpaSileroVad"
        private const val WINDOW_SIZE = 512
    }

    private val lock = Any()
    private var vad: Vad? = null
    private var closed = false
    private var loadFailed = false
    private var failedModelStamp: String? = null
    private val pendingSamples = FloatArray(WINDOW_SIZE)
    private var pendingOffset = 0
    private var inSpeech = false
    // 流式上行用的连续人声状态：只用 Silero 的判定结果驱动，避免环境噪声把说话态置真。
    // 短停顿由 hold 窗口桥接，hold 时长短于引擎一次提交所需的最小语音时长，防止噪声尾帧凑成一句话。
    private var speechActive = false
    private var lastSpeechAtMs = Long.MIN_VALUE
    private val speechHoldMs = 220L
    // 远场/小音量时把送检音频自适应放大，让 Silero 在小音量下也能判定人声（上限 12 倍，避免放大底噪）。
    private var vadGain = 1f
    private val scaledWindow = FloatArray(WINDOW_SIZE)

    override fun isAvailable(): Boolean = ensureVad() != null

    override fun isSpeechActive(): Boolean = synchronized(lock) { speechActive }

    private fun ensureVad(): Vad? {
        synchronized(lock) {
            if (closed) return null
            vad?.let { return it }
            if (!modelFile.isFile || modelFile.length() < 1024) return null
            val stamp = "${modelFile.length()}:${modelFile.lastModified()}"
            if (loadFailed && failedModelStamp == stamp) return null
            return try {
                val cfg = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = modelFile.absolutePath,
                        threshold = 0.45f,
                        minSilenceDuration = minSilenceSec,
                        minSpeechDuration = minSpeechSec,
                        windowSize = WINDOW_SIZE,
                        maxSpeechDuration = maxSpeechSec,
                    ),
                    sampleRate = sampleRate,
                    numThreads = 1,
                    provider = "cpu",
                )
                Vad(assetManager = null, config = cfg).also {
                    vad = it
                    loadFailed = false
                    failedModelStamp = null
                    Log.i(TAG, "Loaded Silero VAD from ${modelFile.absolutePath}")
                }
            } catch (t: Throwable) {
                loadFailed = true
                failedModelStamp = stamp
                Log.e(TAG, "Failed to load Silero VAD (no silent energy fallback): ${t.message}")
                null
            }
        }
    }

    override fun acceptFrame(frame: FloatArray, sampleRate: Int, nowMs: Long): List<UtteranceSegment> {
        synchronized(lock) {
            if (closed) return emptyList()
            val engine = ensureVad() ?: return emptyList()
            if (frame.isEmpty()) return emptyList()

            val frameRms = computeRms(frame)

            // L1 极轻音量门槛：不在说话态且整帧安静时直接跳过 Silero VAD 推理。
            // 说话态内照常送检，让 Silero 及时判定语音结束。
            if (!inSpeech && !speechActive && frameRms < minRmsGate) {
                pendingOffset = 0
                return emptyList()
            }
            if (frameRms < minRmsGate && !inSpeech) {
                pendingOffset = 0
                if (speechActive && nowMs - lastSpeechAtMs > speechHoldMs) {
                    speechActive = false
                }
                return emptyList()
            }

            val out = ArrayList<UtteranceSegment>(1)
            var cursor = 0
            var sawWindow = false
            while (cursor < frame.size) {
                val take = minOf(WINDOW_SIZE - pendingOffset, frame.size - cursor)
                System.arraycopy(frame, cursor, pendingSamples, pendingOffset, take)
                pendingOffset += take
                cursor += take
                if (pendingOffset == WINDOW_SIZE) {
                    val windowRms = computeRms(pendingSamples)
                    if (windowRms > 0.0002f) {
                        val desired = (0.05f / windowRms).coerceIn(1f, 12f)
                        vadGain += (desired - vadGain) * 0.3f
                    }
                    if (vadGain > 1.05f) {
                        for (i in 0 until WINDOW_SIZE) {
                            scaledWindow[i] = (pendingSamples[i] * vadGain).coerceIn(-1f, 1f)
                        }
                        engine.acceptWaveform(scaledWindow)
                    } else {
                        engine.acceptWaveform(pendingSamples)
                    }
                    inSpeech = engine.isSpeechDetected()
                    sawWindow = true
                    pendingOffset = 0
                    while (!engine.empty()) {
                        val seg = engine.front()
                        engine.pop()
                        val samples = seg.samples
                        val durMs = ((samples.size * 1_000L) / sampleRate).coerceAtLeast(1L)
                        out.add(UtteranceSegment(samples = samples, sampleRate = sampleRate, durationMs = durMs, endedAtMs = nowMs))
                    }
                }
            }

            if (sawWindow && inSpeech) {
                lastSpeechAtMs = nowMs
                speechActive = true
            } else if (speechActive && nowMs - lastSpeechAtMs > speechHoldMs) {
                speechActive = false
            }
            return out
        }
    }

    override fun flush(sampleRate: Int, nowMs: Long): List<UtteranceSegment> {
        synchronized(lock) {
            if (closed) return emptyList()
            val engine = vad ?: return emptyList()
            engine.flush()
            val out = ArrayList<UtteranceSegment>(1)
            while (!engine.empty()) {
                val seg = engine.front()
                engine.pop()
                val samples = seg.samples
                val durMs = ((samples.size * 1_000L) / sampleRate).coerceAtLeast(1L)
                out.add(UtteranceSegment(samples = samples, sampleRate = sampleRate, durationMs = durMs, endedAtMs = nowMs))
            }
            pendingOffset = 0
            inSpeech = false
            speechActive = false
            lastSpeechAtMs = Long.MIN_VALUE
            vadGain = 1f
            return out
        }
    }

    override fun reset() {
        synchronized(lock) {
            if (closed) return
            runCatching { vad?.reset() }
            pendingOffset = 0
            inSpeech = false
            speechActive = false
            lastSpeechAtMs = Long.MIN_VALUE
            vadGain = 1f
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { vad?.release() }
            vad = null
            pendingOffset = 0
            inSpeech = false
            speechActive = false
            lastSpeechAtMs = Long.MIN_VALUE
        }
    }

    private fun computeRms(samples: FloatArray): Float {
        var sumSq = 0.0
        for (s in samples) sumSq += (s * s).toDouble()
        return sqrt(sumSq / samples.size).toFloat()
    }
}
