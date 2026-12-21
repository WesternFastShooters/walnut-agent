package ai.walnut.app.ambient

import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/** 单句语音转写输出。 */
data class TranscriptionResult(
    val text: String,
    val confidence: Float? = null,
    val language: String? = null,
)

/**
 * 可插拔语音转文字接口（Spec 5.1）：
 * - 默认实现：[SherpaSenseVoiceTranscriber]（端侧离线，闲时可卸载释放 200~300MB 内存）；
 * - 备选实现：云端 OpenAI/火山/阿里兼容接口，可无缝替换。
 */
interface SpeechTranscriber {
    val name: String
    fun isAvailable(): Boolean
    fun transcribe(samples: FloatArray, sampleRate: Int = 16_000): TranscriptionResult?
    /** 闲时（10 分钟无人声）或收到 `onTrimMemory` 时释放重模型内存（Spec 6.2）。 */
    fun unload()
    fun close() = unload()
}

/**
 * Sherpa-ONNX 流式中文 Zipformer 转写器（支持动态热词加权）：
 * - 专攻中文普通话，轻量、低延迟；
 * - 通过 `modified_beam_search` + `modelingUnit = "cjkchar"`，每次解码时动态注入用户自定义呼唤词（如「罗 汉 果 :3.0」），
 *   大幅提升孤立短呼唤词的命中率，无需重训模型。
 */
class SherpaZipformerTranscriber(
    private val modelManager: AmbientModelManager,
    private val hotwordsProvider: () -> String = { "" },
    private val numThreads: Int = 2,
) : SpeechTranscriber {
    companion object {
        private const val TAG = "SherpaZipformer"

        /** 将中文呼唤词转为 sherpa-onnx cjkchar 热词格式（如「罗汉果」→「罗 汉 果 :4.5」）。 */
        fun formatCjkHotwords(rawPhrase: String, boostScore: Float = 4.5f): String {
            val cleaned = rawPhrase.trim().filter { !it.isWhitespace() }
            if (cleaned.length < 2) return ""
            val spaced = cleaned.toCharArray().joinToString(" ")
            return "$spaced :$boostScore"
        }

        /**
         * 远场音频响度归一化：离手机 1~3 米时原始 RMS 往往只有 0.003~0.01，
         * 统一放大到目标 RMS 0.08（最大增益 15x，软限幅防削波），显著提升远场识别率。
         */
        fun normalizeFarField(samples: FloatArray, targetRms: Float = 0.08f, maxGain: Float = 15f): FloatArray {
            if (samples.isEmpty()) return samples
            var sumSq = 0.0
            for (s in samples) sumSq += (s * s).toDouble()
            val rms = kotlin.math.sqrt(sumSq / samples.size).toFloat()
            if (rms < 1e-4f || rms >= targetRms * 0.85f) return samples
            val gain = (targetRms / rms).coerceIn(1f, maxGain)
            return FloatArray(samples.size) { i ->
                (samples[i] * gain).coerceIn(-0.98f, 0.98f)
            }
        }
    }

    override val name: String = "sherpa-zipformer-zh"

    private val lock = Any()
    private var recognizer: OnlineRecognizer? = null

    override fun isAvailable(): Boolean = modelManager.isZipformerModelReady()

    /** 提前在推理循环启动时预热加载模型，避免首句撞上 5s 推理超时。 */
    fun warmup(): Boolean {
        if (!isAvailable()) return false
        synchronized(lock) {
            return ensureLoadedLocked() != null
        }
    }

    override fun transcribe(samples: FloatArray, sampleRate: Int): TranscriptionResult? {
        if (samples.isEmpty() || !isAvailable()) return null
        synchronized(lock) {
            val rec = ensureLoadedLocked() ?: return null
            val hotwords = formatCjkHotwords(hotwordsProvider())
            val stream = try {
                if (hotwords.isNotEmpty()) rec.createStream(hotwords) else rec.createStream("")
            } catch (t: Throwable) {
                Log.w(TAG, "createStream(hotwords=\"$hotwords\") failed: ${t.message}; retrying without hotwords")
                rec.createStream("")
            }
            return try {
                val boosted = normalizeFarField(samples)
                val inputSamples = if (boosted.size < (sampleRate * 3) / 2) {
                    val pad = sampleRate / 5
                    FloatArray(boosted.size + pad * 2).also { dst ->
                        System.arraycopy(boosted, 0, dst, pad, boosted.size)
                    }
                } else {
                    boosted
                }
                stream.acceptWaveform(inputSamples, sampleRate)
                stream.acceptWaveform(FloatArray((sampleRate * 3) / 10), sampleRate)
                stream.inputFinished()
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }
                val clean = rec.getResult(stream).text.trim()
                if (clean.isEmpty()) {
                    Log.d(TAG, "Zipformer decoded empty text for ${samples.size} samples")
                    null
                } else {
                    TranscriptionResult(text = clean, language = "zh")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Zipformer decode failed: ${t.message}")
                null
            } finally {
                runCatching { stream.release() }
            }
        }
    }

    override fun unload() {
        synchronized(lock) {
            val rec = recognizer
            recognizer = null
            if (rec != null) {
                runCatching { rec.release() }
                Log.i(TAG, "Unloaded Zipformer recognizer to free memory")
            }
        }
    }

    private fun ensureLoadedLocked(): OnlineRecognizer? {
        recognizer?.let { return it }
        if (!isAvailable()) return null
        return try {
            val t0 = System.currentTimeMillis()
            Log.i(TAG, "Loading Zipformer-zh from ${modelManager.zipformerEncoderFile.absolutePath}")
            val cfg = OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = modelManager.zipformerEncoderFile.absolutePath,
                        decoder = modelManager.zipformerDecoderFile.absolutePath,
                        joiner = modelManager.zipformerJoinerFile.absolutePath,
                    ),
                    tokens = modelManager.zipformerTokensFile.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                    modelingUnit = "cjkchar",
                ),
                decodingMethod = "modified_beam_search",
                maxActivePaths = 4,
                hotwordsScore = 3.5f,
            )
            val created = OnlineRecognizer(assetManager = null, config = cfg)
            recognizer = created
            Log.i(TAG, "Loaded Zipformer-zh recognizer in ${System.currentTimeMillis() - t0}ms (threads=$numThreads)")
            created
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load Zipformer-zh recognizer: ${t.message}", t)
            null
        }
    }
}

/**
 * Sherpa-ONNX 2.0.4 SenseVoice-small int8 离线转写器（保留兼容）：
 * - 推理线程固定为 `numThreads = 2`，防止抢占大核导致发热；
 * - 按需懒加载，闲时（10 分钟）或低内存触发 [unload] 释放原生内存，下次说话 1 秒内热重载。
 */
class SherpaSenseVoiceTranscriber(
    private val modelManager: AmbientModelManager,
    private val numThreads: Int = 2,
) : SpeechTranscriber {
    companion object {
        private const val TAG = "SherpaSenseVoice"
    }

    override val name: String = "sherpa-sensevoice"

    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null

    override fun isAvailable(): Boolean = modelManager.isAsrModelReady()

    override fun transcribe(samples: FloatArray, sampleRate: Int): TranscriptionResult? {
        if (samples.isEmpty() || !isAvailable()) return null
        synchronized(lock) {
            val rec = ensureLoadedLocked() ?: return null
            val stream = rec.createStream()
            return try {
                // 短句（< 1.5s，如单喊唤醒词「罗汉果」）前后补 200ms 静音，避免 SenseVoice CTC 截断首尾音节
                val inputSamples = if (samples.size < (sampleRate * 3) / 2) {
                    val pad = sampleRate / 5
                    FloatArray(samples.size + pad * 2).also { dst ->
                        System.arraycopy(samples, 0, dst, pad, samples.size)
                    }
                } else {
                    samples
                }
                stream.acceptWaveform(inputSamples, sampleRate)
                rec.decode(stream)
                val res = rec.getResult(stream)
                val clean = res.text.trim()
                if (clean.isEmpty()) {
                    null
                } else {
                    TranscriptionResult(
                        text = clean,
                        language = res.lang.trim().ifEmpty { null },
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "SenseVoice decode failed: ${t.message}")
                null
            } finally {
                runCatching { stream.release() }
            }
        }
    }

    override fun unload() {
        synchronized(lock) {
            val rec = recognizer
            recognizer = null
            if (rec != null) {
                runCatching { rec.release() }
                Log.i(TAG, "Unloaded SenseVoice recognizer to free memory")
            }
        }
    }

    private fun ensureLoadedLocked(): OfflineRecognizer? {
        recognizer?.let { return it }
        if (!isAvailable()) return null
        return try {
            val cfg = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = modelManager.senseVoiceModelFile.absolutePath,
                        language = "zh",
                        useInverseTextNormalization = true,
                    ),
                    tokens = modelManager.senseVoiceTokensFile.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                ),
            )
            val created = OfflineRecognizer(assetManager = null, config = cfg)
            recognizer = created
            Log.i(TAG, "Loaded SenseVoice recognizer (threads=$numThreads)")
            created
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load SenseVoice recognizer: ${t.message}")
            null
        }
    }
}
