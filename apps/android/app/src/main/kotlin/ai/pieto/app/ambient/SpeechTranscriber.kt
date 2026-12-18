package ai.pieto.app.ambient

import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig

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
 * Sherpa-ONNX 2.0.4 SenseVoice-small int8 离线转写器（编译期强类型调用）：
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
                stream.acceptWaveform(samples, sampleRate)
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
                        language = "",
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
