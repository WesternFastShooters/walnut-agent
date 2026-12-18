package ai.pieto.app.ambient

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
    }

    private val lock = Any()
    private var extractor: SpeakerEmbeddingExtractor? = null

    fun isAvailable(): Boolean = modelManager.isSpeakerModelReady()

    fun extract(samples: FloatArray, sampleRate: Int = 16_000): FloatArray? {
        if (samples.isEmpty() || !isAvailable()) return null
        synchronized(lock) {
            val ext = ensureLoadedLocked() ?: return null
            val stream = ext.createStream()
            return try {
                stream.acceptWaveform(samples, sampleRate)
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
