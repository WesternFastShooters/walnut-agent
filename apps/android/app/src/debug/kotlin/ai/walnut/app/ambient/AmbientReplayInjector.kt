package ai.walnut.app.ambient

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 录音回放回归测试工具（仅 debug 构建编入）：
 * - debug 构建下通过 `adb shell am broadcast -a ai.walnut.app.AMBIENT_REPLAY --es wav_path /sdcard/test.wav`
 *   或 `--es text "模拟面试官原话"` 触发，复用完整的 VAD -> 转写 -> Outbox -> 引擎链路；
 * - 纯 JVM 可测的 16-bit PCM WAV 读取器，便于自动化回归。
 */
object AmbientReplayInjector {
    const val ACTION_REPLAY = "ai.walnut.app.AMBIENT_REPLAY"
    const val EXTRA_WAV_PATH = "wav_path"
    const val EXTRA_TEXT = "text"
    const val EXTRA_SPEAKER = "speaker"
    const val EXTRA_SPEAKER_LABEL = "speaker_label"

    data class WavAudio(
        val sampleRate: Int,
        val samples: FloatArray,
    )

    /** 解析标准 16-bit PCM WAV 文件为归一化单声道 FloatArray（多声道自动取左声道/均值）。 */
    fun readWavPcm16(file: File): WavAudio {
        val bytes = file.readBytes()
        require(bytes.size >= 44) { "WAV file too small: ${bytes.size} bytes" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val wave = String(bytes, 8, 4, Charsets.US_ASCII)
        require(riff == "RIFF" && wave == "WAVE") { "Not a RIFF/WAVE file" }

        var channels = 1
        var sampleRate = 16_000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            val bodyStart = pos + 8
            if (chunkId == "fmt " && bodyStart + 16 <= bytes.size) {
                channels = bb.getShort(bodyStart + 2).toInt().coerceAtLeast(1)
                sampleRate = bb.getInt(bodyStart + 4).coerceAtLeast(8_000)
                bitsPerSample = bb.getShort(bodyStart + 14).toInt()
            } else if (chunkId == "data") {
                dataOffset = bodyStart
                dataSize = chunkSize.coerceAtMost(bytes.size - bodyStart).coerceAtLeast(0)
                break
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }
        require(bitsPerSample == 16 && dataOffset >= 0) { "Only 16-bit PCM WAV is supported" }

        val frameBytes = 2 * channels
        val totalFrames = dataSize / frameBytes
        val out = FloatArray(totalFrames)
        var p = dataOffset
        for (i in 0 until totalFrames) {
            var acc = 0f
            for (ch in 0 until channels) {
                acc += bb.getShort(p).toFloat() / 32768f
                p += 2
            }
            out[i] = acc / channels
        }
        return WavAudio(sampleRate = sampleRate, samples = out)
    }

    /** 将整段 WAV 切成固定帧（默认 30ms）的 [AudioFrameSource]，直接替换麦克风喂给同一条管线。 */
    fun asFrameSource(wav: WavAudio, frameDurationMs: Int = 30): AudioFrameSource = object : AudioFrameSource {
        override val sampleRate: Int = wav.sampleRate
        private val frameSize = ((wav.sampleRate * frameDurationMs) / 1_000).coerceAtLeast(1)
        private var cursor = 0

        override fun start(): Boolean {
            cursor = 0
            return true
        }

        override fun readFrame(): FloatArray? {
            if (cursor >= wav.samples.size) return null
            val end = (cursor + frameSize).coerceAtMost(wav.samples.size)
            val slice = wav.samples.copyOfRange(cursor, end)
            cursor = end
            return slice
        }

        override fun stop() {
            cursor = wav.samples.size
        }
    }
}
