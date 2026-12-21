package ai.walnut.app.ambient

import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig

/**
 * Sherpa-ONNX 3D-Speaker 声纹特征提取器（Spec 4.1 / 5.1 / 6.2）：
 * - 固定 2 线程 CPU 推理；
 * - 支持闲时 / `onTrimMemory` 卸载释放原生内存，下次说话自动热重载。
 */
class SherpaSpeakerExtractor(
    private val modelManager: AmbientModelManager,
    private val numThreads: Int = 2,
) {
    companion object {
        private const val TAG = "SherpaSpeakerExtractor"
        // 小声说话时原始响度低，声纹特征会变模糊；提取前把低音量片段放大到统一响度。
        private const val EMBEDDING_TARGET_RMS = 0.08f
        private const val EMBEDDING_MAX_GAIN = 8f

        /** 仅在音量偏低时放大波形，避免削波；音量正常时原样返回。 */
        internal fun normalizeForEmbedding(
            samples: FloatArray,
            targetRms: Float = EMBEDDING_TARGET_RMS,
            maxGain: Float = EMBEDDING_MAX_GAIN,
        ): FloatArray {
            if (samples.isEmpty()) return samples
            var sumSq = 0.0
            var peak = 0f
            for (s in samples) {
                sumSq += s.toDouble() * s.toDouble()
                val a = kotlin.math.abs(s)
                if (a > peak) peak = a
            }
            if (peak <= 1e-5f) return samples
            val rms = kotlin.math.sqrt(sumSq / samples.size).toFloat()
            if (rms <= 1e-5f || rms >= targetRms) return samples
            var gain = targetRms / rms
            if (gain > maxGain) gain = maxGain
            if (peak * gain > 0.98f) gain = 0.98f / peak
            if (gain <= 1.01f) return samples
            return FloatArray(samples.size) { (samples[it] * gain).coerceIn(-1f, 1f) }
        }
    }

    private val lock = Any()
    private var extractor: SpeakerEmbeddingExtractor? = null

    fun isAvailable(): Boolean = modelManager.isSpeakerModelReady()

    fun extract(samples: FloatArray, sampleRate: Int = 16_000): FloatArray? {
        if (samples.isEmpty() || !isAvailable()) return null
        val input = normalizeForEmbedding(samples)
        synchronized(lock) {
            val ext = ensureLoadedLocked() ?: return null
            val stream = ext.createStream()
            return try {
                stream.acceptWaveform(input, sampleRate)
                stream.inputFinished()
                if (!ext.isReady(stream)) null else ext.compute(stream)
            } catch (t: Throwable) {
                Log.w(TAG, "Speaker embedding compute failed: ${t.message}")
                null
            } finally {
                runCatching { stream.release() }
            }
        }
    }

    fun unload() {
        synchronized(lock) {
            val ext = extractor
            extractor = null
            if (ext != null) {
                runCatching { ext.release() }
                Log.i(TAG, "Unloaded speaker extractor to free memory")
            }
        }
    }

    private fun ensureLoadedLocked(): SpeakerEmbeddingExtractor? {
        extractor?.let { return it }
        if (!isAvailable()) return null
        return try {
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = modelManager.speakerModelFile.absolutePath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
            )
            SpeakerEmbeddingExtractor(assetManager = null, config = cfg).also {
                extractor = it
                Log.i(TAG, "Loaded 3D-Speaker extractor (threads=$numThreads)")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load speaker extractor: ${t.message}")
            null
        }
    }
}
