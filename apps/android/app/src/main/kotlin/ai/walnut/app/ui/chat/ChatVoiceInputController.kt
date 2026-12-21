package ai.walnut.app.ui.chat

import ai.walnut.app.ambient.AmbientModelManager
import ai.walnut.app.ambient.AudioFrameSource
import ai.walnut.app.ambient.MicAudioCapture
import ai.walnut.app.ambient.SherpaSenseVoiceTranscriber
import ai.walnut.app.ambient.SherpaSileroVadSegmenter
import ai.walnut.app.ambient.SpeechTranscriber
import ai.walnut.app.settings.AmbientSpeechPolicy
import kotlin.math.ln
import kotlin.math.min
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

sealed interface ChatVoiceInputState {
    data object Idle : ChatVoiceInputState
    data object PreparingModel : ChatVoiceInputState
    data class Recording(
        val elapsedMs: Long = 0L,
        val level: Float = 0f,
    ) : ChatVoiceInputState
    data object Transcribing : ChatVoiceInputState
}

enum class ChatVoiceInputError {
    MODEL_NOT_READY,
    MIC_UNAVAILABLE,
    TOO_SHORT,
    NO_SPEECH_DETECTED,
}

/**
 * 聊天输入框离线语音转文字控制器：
 * - 复用端侧 [MicAudioCapture]（16kHz Mono PCM）与 [SpeechTranscriber]（SenseVoice-small int8）；
 * - 支持开始录音、实时音量/时长反馈、取消录音、停止并离线转写；
 * - 最长录音 60 秒自动截断并转写，页面退出时调用 [release] 卸载原生模型释放内存。
 */
@Stable
class ChatVoiceInputController(
    private val scope: CoroutineScope,
    private val ensureModelReady: suspend () -> Boolean,
    private val transcriber: SpeechTranscriber,
    private val audioSourceFactory: () -> AudioFrameSource = { MicAudioCapture() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val maxDurationMs: Long = MAX_RECORD_DURATION_MS,
    private val minDurationMs: Long = MIN_RECORD_DURATION_MS,
    private val speechGate: ((FloatArray, Int) -> Boolean)? = null,
) {
    companion object {
        private const val TAG = "ChatVoiceInput"
        const val SAMPLE_RATE = MicAudioCapture.DEFAULT_SAMPLE_RATE
        const val MAX_RECORD_DURATION_MS = 60_000L
        const val MIN_RECORD_DURATION_MS = 300L
        private const val SPEECH_RMS_THRESHOLD = 0.006f
        private const val MIN_VOICED_MS = 150L
        private const val LEVEL_FLOOR_RMS = 0.0015f
        private const val LEVEL_CEIL_RATIO = 40f

        fun isMeaningfulTranscript(text: String): Boolean =
            text.isNotBlank() && !AmbientSpeechPolicy.isNoise(text)

        fun create(
            context: Context,
            scope: CoroutineScope,
        ): ChatVoiceInputController {
            val modelManager = AmbientModelManager(context.applicationContext ?: context)
            val transcriber = SherpaSenseVoiceTranscriber(modelManager = modelManager, numThreads = 2)
            var vad: SherpaSileroVadSegmenter? = null
            fun speechGate(samples: FloatArray, sampleRate: Int): Boolean {
                val segmenter = vad ?: SherpaSileroVadSegmenter(modelFile = modelManager.vadModelFile).also {
                    vad = it
                }
                if (!segmenter.isAvailable()) return true
                segmenter.reset()
                var speechMs = 0L
                val frameSize = 480
                var cursor = 0
                while (cursor < samples.size) {
                    val end = min(cursor + frameSize, samples.size)
                    val frame = samples.copyOfRange(cursor, end)
                    speechMs += segmenter.acceptFrame(frame, sampleRate).sumOf { it.durationMs }
                    cursor = end
                }
                speechMs += segmenter.flush(sampleRate).sumOf { it.durationMs }
                segmenter.reset()
                return speechMs >= 200L
            }
            return ChatVoiceInputController(
                scope = scope,
                ensureModelReady = {
                    if (modelManager.isAsrModelReady()) {
                        true
                    } else if (modelManager.hasBundledModels()) {
                        modelManager.ensureBundledModelsReady()
                    } else {
                        false
                    }
                },
                transcriber = transcriber,
                speechGate = ::speechGate,
            )
        }
    }

    private fun logInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logWarn(msg: String, t: Throwable) {
        runCatching { Log.w(TAG, msg, t) }
    }

    var state by mutableStateOf<ChatVoiceInputState>(ChatVoiceInputState.Idle)
        private set

    private var activeJob: Job? = null
    private var activeSource: AudioFrameSource? = null
    private val stopRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    val isRecording: Boolean
        get() = state is ChatVoiceInputState.Recording

    val isBusy: Boolean
        get() = state !is ChatVoiceInputState.Idle

    fun startRecording(
        onTranscribed: (String) -> Unit,
        onError: (ChatVoiceInputError) -> Unit,
    ) {
        if (state !is ChatVoiceInputState.Idle) {
            logInfo("startRecording ignored: busy state=$state")
            return
        }
        logInfo("startRecording requested")
        stopRequested.set(false)
        cancelRequested.set(false)

        activeJob = scope.launch {
            try {
                if (!transcriber.isAvailable()) {
                    state = ChatVoiceInputState.PreparingModel
                    val ready = withContext(ioDispatcher) { ensureModelReady() }
                    if (cancelRequested.get()) {
                        state = ChatVoiceInputState.Idle
                        return@launch
                    }
                    if (!ready || !transcriber.isAvailable()) {
                        state = ChatVoiceInputState.Idle
                        onError(ChatVoiceInputError.MODEL_NOT_READY)
                        return@launch
                    }
                    if (stopRequested.get()) {
                        state = ChatVoiceInputState.Idle
                        onError(ChatVoiceInputError.TOO_SHORT)
                        return@launch
                    }
                }

                if (cancelRequested.get()) {
                    state = ChatVoiceInputState.Idle
                    return@launch
                }
                if (stopRequested.get()) {
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.TOO_SHORT)
                    return@launch
                }

                val source = audioSourceFactory()
                activeSource = source
                val started = withContext(ioDispatcher) { source.start() }
                logInfo("mic start result=$started")
                if (!started) {
                    activeSource = null
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.MIC_UNAVAILABLE)
                    return@launch
                }
                if (cancelRequested.get()) {
                    withContext(ioDispatcher) { runCatching { source.stop() } }
                    if (activeSource === source) activeSource = null
                    state = ChatVoiceInputState.Idle
                    return@launch
                }
                if (stopRequested.get()) {
                    withContext(ioDispatcher) { runCatching { source.stop() } }
                    if (activeSource === source) activeSource = null
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.TOO_SHORT)
                    return@launch
                }

                val sampleRate = source.sampleRate.coerceAtLeast(8_000)
                val maxSamples = ((sampleRate.toLong() * maxDurationMs) / 1_000L).toInt()
                val chunks = ArrayList<FloatArray>(256)
                var totalSamples = 0
                var voicedMs = 0L
                var peakRms = 0f
                state = ChatVoiceInputState.Recording(elapsedMs = 0L, level = 0f)

                try {
                    withContext(ioDispatcher) {
                        while (isActive && !stopRequested.get() && !cancelRequested.get() && totalSamples < maxSamples) {
                            val frame = source.readFrame()
                            if (frame == null) {
                                logInfo("readFrame returned null: samples=$totalSamples elapsedMs=${(totalSamples.toLong() * 1000L) / sampleRate} stop=${stopRequested.get()} cancel=${cancelRequested.get()}")
                                break
                            }
                            chunks.add(frame)
                            totalSamples += frame.size
                            if (cancelRequested.get()) break
                            val elapsedMs = (totalSamples.toLong() * 1_000L) / sampleRate
                            val rms = MicAudioCapture.computeRms(frame)
                            if (rms > peakRms) peakRms = rms
                            if (rms >= SPEECH_RMS_THRESHOLD) {
                                voicedMs += (frame.size.toLong() * 1_000L) / sampleRate
                            }
                            val normalizedLevel = (ln(
                                (rms / LEVEL_FLOOR_RMS).coerceAtLeast(1f).toDouble(),
                            ) / ln(LEVEL_CEIL_RATIO.toDouble())).toFloat().coerceIn(0f, 1f)
                            if (!cancelRequested.get()) {
                                state = ChatVoiceInputState.Recording(
                                    elapsedMs = elapsedMs,
                                    level = normalizedLevel,
                                )
                            }
                        }
                    }
                } finally {
                    withContext(ioDispatcher) {
                        runCatching { source.stop() }
                    }
                    if (activeSource === source) {
                        activeSource = null
                    }
                }

                if (cancelRequested.get()) {
                    state = ChatVoiceInputState.Idle
                    return@launch
                }

                val recordedMs = (totalSamples.toLong() * 1_000L) / sampleRate
                logInfo("recording loop ended: samples=$totalSamples recordedMs=$recordedMs stop=${stopRequested.get()} cancel=${cancelRequested.get()}")
                if (totalSamples == 0 || recordedMs < minDurationMs) {
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.TOO_SHORT)
                    return@launch
                }
                if (voicedMs < MIN_VOICED_MS) {
                    logInfo("skip transcribe: no meaningful voice voicedMs=$voicedMs peakRms=$peakRms recordedMs=$recordedMs")
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
                    return@launch
                }

                val merged = mergeChunks(chunks, totalSamples)
                val gate = speechGate
                if (gate != null) {
                    val hasSpeech = withContext(decodeDispatcher) { gate(merged, sampleRate) }
                    logInfo("speech gate result=$hasSpeech voicedMs=$voicedMs peakRms=$peakRms")
                    if (!hasSpeech) {
                        state = ChatVoiceInputState.Idle
                        onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
                        return@launch
                    }
                }

                state = ChatVoiceInputState.Transcribing
                val transcribeStartMs = System.currentTimeMillis()
                val result = withContext(decodeDispatcher) {
                    transcriber.transcribe(merged, sampleRate)
                }
                logInfo("transcribe done in ${System.currentTimeMillis() - transcribeStartMs}ms: textLen=${result?.text?.trim()?.length ?: 0}")

                state = ChatVoiceInputState.Idle
                val text = result?.text?.trim().orEmpty()
                logInfo("transcript check: textLen=${text.length} meaningful=${isMeaningfulTranscript(text)} voicedMs=$voicedMs peakRms=$peakRms")
                if (!isMeaningfulTranscript(text)) {
                    onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
                } else {
                    onTranscribed(text)
                }
            } catch (ce: CancellationException) {
                state = ChatVoiceInputState.Idle
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "voice input failed: ${t.javaClass.simpleName}: ${t.message}", t)
                state = ChatVoiceInputState.Idle
                onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
            } finally {
                activeJob = null
            }
        }
    }

    /** 结束当前录音并进入离线转写（若尚未进入录音态则安全结束）。 */
    fun stopAndTranscribe() {
        logInfo("stopAndTranscribe called: state=$state active=${activeJob != null}")
        if (activeJob != null || state is ChatVoiceInputState.Recording || state is ChatVoiceInputState.PreparingModel) {
            stopRequested.set(true)
        }
    }

    /** 取消当前录音或准备过程，不触发转写。 */
    fun cancel() {
        logInfo("cancel called: state=$state active=${activeJob != null}")
        cancelRequested.set(true)
        stopRequested.set(true)
        val source = activeSource
        activeSource = null
        if (source != null) {
            runCatching { source.stop() }
        }
        activeJob?.cancel()
        activeJob = null
        state = ChatVoiceInputState.Idle
    }

    /** 退出页面时释放录音句柄与离线识别模型内存。 */
    fun release() {
        cancel()
        runCatching { transcriber.unload() }
    }

    private fun mergeChunks(chunks: List<FloatArray>, totalSamples: Int): FloatArray {
        val merged = FloatArray(totalSamples)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, merged, offset, chunk.size)
            offset += chunk.size
        }
        return merged
    }
}
