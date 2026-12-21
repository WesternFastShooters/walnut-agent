package ai.walnut.app.ambient

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.math.sqrt

/**
 * 音频帧源抽象：默认由 [MicAudioCapture] 从麦克风读取，debug 回放测试由 [AmbientReplayInjector] 注入 WAV。
 */
interface AudioFrameSource {
    val sampleRate: Int
    fun start(): Boolean
    /** 读取一帧归一化到 [-1f, 1f] 的单声道 PCM；返回 null 表示流结束或发生致命错误。 */
    fun readFrame(): FloatArray?
    fun stop()
}

/**
 * Android 端麦克风采集器（Spec 3 + 7.4）：
 * - 16kHz / 16bit / Mono PCM，`VOICE_RECOGNITION` 音源；
 * - 自动挂载系统 `NoiseSuppressor` 与 `AutomaticGainControl`；
 * - 内置连续全零检测（连续 10s 全零判定为系统后台静默收音“假活”，立即回调 [onDeadMic]）。
 */
class MicAudioCapture(
    override val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    private val frameDurationMs: Int = DEFAULT_FRAME_MS,
    private val deadMicThresholdMs: Long = DEAD_MIC_THRESHOLD_MS,
    private val onDeadMic: (() -> Unit)? = null,
) : AudioFrameSource {
    companion object {
        private const val TAG = "MicAudioCapture"
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_FRAME_MS = 30
        const val DEAD_MIC_THRESHOLD_MS = 10_000L

        fun computeRms(samples: FloatArray): Float {
            if (samples.isEmpty()) return 0f
            var sumSq = 0.0
            for (s in samples) {
                sumSq += (s * s).toDouble()
            }
            return sqrt(sumSq / samples.size).toFloat()
        }

        fun isAllZero(samples: ShortArray, count: Int): Boolean {
            for (i in 0 until count) {
                if (samples[i] != 0.toShort()) return false
            }
            return true
        }
    }

    private val frameSamples = (sampleRate * frameDurationMs) / 1_000
    private val shortBuf = ShortArray(frameSamples)

    private var record: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile
    private var currentSessionId: Int = -1

    /** 当前活跃录音的 AudioRecord sessionId；未录音时返回 -1。 */
    val audioSessionId: Int
        get() = currentSessionId

    private var consecutiveZeroMs = 0L
    private var deadMicReported = false

    @SuppressLint("MissingPermission")
    override fun start(): Boolean {
        stop()
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            return false
        }
        val bufBytes = maxOf(minBuf * 2, frameSamples * 2 * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to construct AudioRecord: ${t.message}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            Log.w(TAG, "AudioRecord not initialized")
            return false
        }

        val sessionId = rec.audioSessionId
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (AutomaticGainControl.isAvailable()) {
            agc = runCatching {
                AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }

        currentSessionId = sessionId
        return try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                currentSessionId = -1
                runCatching { rec.release() }
                false
            } else {
                record = rec
                consecutiveZeroMs = 0L
                deadMicReported = false
                true
            }
        } catch (t: Throwable) {
            currentSessionId = -1
            Log.w(TAG, "AudioRecord.startRecording failed: ${t.message}")
            runCatching { rec.release() }
            false
        }
    }

    override fun readFrame(): FloatArray? {
        val rec = record ?: return null
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            return null
        }
        val n = try {
            rec.read(shortBuf, 0, frameSamples)
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord.read threw: ${t.message}")
            return null
        }
        if (n <= 0) {
            return null
        }

        val frameMs = (n * 1_000L) / sampleRate
        if (isAllZero(shortBuf, n)) {
            consecutiveZeroMs += frameMs
            if (consecutiveZeroMs >= deadMicThresholdMs && !deadMicReported) {
                deadMicReported = true
                onDeadMic?.invoke()
            }
        } else {
            consecutiveZeroMs = 0L
            deadMicReported = false
        }

        val out = FloatArray(n)
        for (i in 0 until n) {
            out[i] = shortBuf[i] / 32768f
        }
        return out
    }

    override fun stop() {
        currentSessionId = -1
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { agc?.release() }
        agc = null
        val rec = record
        record = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
        }
        consecutiveZeroMs = 0L
        deadMicReported = false
    }
}
