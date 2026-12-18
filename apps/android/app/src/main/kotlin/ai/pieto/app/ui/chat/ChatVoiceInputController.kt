package ai.pieto.app.ui.chat

import ai.pieto.app.ambient.AmbientModelManager
import ai.pieto.app.ambient.AudioFrameSource
import ai.pieto.app.ambient.MicAudioCapture
import ai.pieto.app.ambient.SherpaSenseVoiceTranscriber
import ai.pieto.app.ambient.SpeechTranscriber
import android.content.Context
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
) {
    companion object {
        const val SAMPLE_RATE = MicAudioCapture.DEFAULT_SAMPLE_RATE
        const val MAX_RECORD_DURATION_MS = 60_000L
        const val MIN_RECORD_DURATION_MS = 300L

        fun create(
            context: Context,
            scope: CoroutineScope,
        ): ChatVoiceInputController {
            val modelManager = AmbientModelManager(context.applicationContext ?: context)
            val transcriber = SherpaSenseVoiceTranscriber(modelManager = modelManager, numThreads = 2)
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
            )
        }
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
        if (state !is ChatVoiceInputState.Idle) return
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
                state = ChatVoiceInputState.Recording(elapsedMs = 0L, level = 0f)

                try {
                    withContext(ioDispatcher) {
                        while (isActive && !stopRequested.get() && !cancelRequested.get() && totalSamples < maxSamples) {
                            val frame = source.readFrame() ?: break
                            chunks.add(frame)
                            totalSamples += frame.size
                            val elapsedMs = (totalSamples.toLong() * 1_000L) / sampleRate
                            val rms = MicAudioCapture.computeRms(frame)
                            val normalizedLevel = (rms * 8f).coerceIn(0f, 1f)
                            state = ChatVoiceInputState.Recording(
                                elapsedMs = elapsedMs,
                                level = normalizedLevel,
                            )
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
                if (totalSamples == 0 || recordedMs < minDurationMs) {
                    state = ChatVoiceInputState.Idle
                    onError(ChatVoiceInputError.TOO_SHORT)
                    return@launch
                }

                state = ChatVoiceInputState.Transcribing
                val merged = mergeChunks(chunks, totalSamples)
                val result = withContext(decodeDispatcher) {
                    transcriber.transcribe(merged, sampleRate)
                }

                state = ChatVoiceInputState.Idle
                val text = result?.text?.trim().orEmpty()
                if (text.isEmpty()) {
                    onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
                } else {
                    onTranscribed(text)
                }
            } catch (ce: CancellationException) {
                state = ChatVoiceInputState.Idle
                throw ce
            } catch (_: Throwable) {
                state = ChatVoiceInputState.Idle
                onError(ChatVoiceInputError.NO_SPEECH_DETECTED)
            } finally {
                activeJob = null
            }
        }
    }

    /** 结束当前录音并进入离线转写（若尚未进入录音态则安全结束）。 */
    fun stopAndTranscribe() {
        if (activeJob != null || state is ChatVoiceInputState.Recording || state is ChatVoiceInputState.PreparingModel) {
            stopRequested.set(true)
        }
    }

    /** 取消当前录音或准备过程，不触发转写。 */
    fun cancel() {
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
