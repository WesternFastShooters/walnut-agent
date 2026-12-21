package ai.walnut.app.ui.chat

import ai.walnut.app.ambient.AudioFrameSource
import ai.walnut.app.ambient.SpeechTranscriber
import ai.walnut.app.ambient.TranscriptionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ChatVoiceInputControllerTest {

    private class FakeAudioSource(
        private val framesToEmit: Int,
        private val frameSize: Int = 480, // 30ms at 16kHz
        private val startResult: Boolean = true,
        private val frameDelayMs: Long = 0L,
        private val amplitude: Float = 0.25f,
    ) : AudioFrameSource {
        override val sampleRate: Int = 16_000
        private var emitted = 0
        val stopped = AtomicBoolean(false)

        override fun start(): Boolean = startResult

        override fun readFrame(): FloatArray? {
            if (stopped.get() || emitted >= framesToEmit) return null
            if (frameDelayMs > 0L) Thread.sleep(frameDelayMs)
            emitted++
            return FloatArray(frameSize) { amplitude }
        }

        override fun stop() {
            stopped.set(true)
        }
    }

    private class FakeTranscriber(
        private val available: () -> Boolean = { true },
        private val resultText: String? = "帮我看看这个药盒怎么吃",
    ) : SpeechTranscriber {
        override val name: String = "fake-sensevoice"
        val transcribeCalls = AtomicInteger(0)
        val unloadCalls = AtomicInteger(0)
        var lastSampleCount: Int = 0

        override fun isAvailable(): Boolean = available()

        override fun transcribe(samples: FloatArray, sampleRate: Int): TranscriptionResult? {
            transcribeCalls.incrementAndGet()
            lastSampleCount = samples.size
            return resultText?.let { TranscriptionResult(text = it, language = "zh") }
        }

        override fun unload() {
            unloadCalls.incrementAndGet()
        }
    }

    @Test
    fun recordsAndTranscribesSuccessfully() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 15) // 450ms
        val transcriber = FakeTranscriber(resultText = "今天下午三点开会")
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var transcribed: String? = null
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = {
                transcribed = it
                done.complete(Unit)
            },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertEquals("今天下午三点开会", transcribed)
        assertNull(error)
        assertEquals(1, transcriber.transcribeCalls.get())
        assertEquals(15 * 480, transcriber.lastSampleCount)
        assertTrue(source.stopped.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun reportsTooShortWithoutCallingTranscriber() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 3) // 90ms < 300ms
        val transcriber = FakeTranscriber()
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = { done.complete(Unit) },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertEquals(ChatVoiceInputError.TOO_SHORT, error)
        assertEquals(0, transcriber.transcribeCalls.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun reportsModelNotReadyWhenPrepareFails() = runBlocking {
        val transcriber = FakeTranscriber(available = { false })
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { false },
            transcriber = transcriber,
            audioSourceFactory = { FakeAudioSource(framesToEmit = 15) },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = { done.complete(Unit) },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertEquals(ChatVoiceInputError.MODEL_NOT_READY, error)
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun cancelStopsAudioAndSkipsTranscription() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 200, frameDelayMs = 20L)
        val transcriber = FakeTranscriber()
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        var callbackCalled = false
        controller.startRecording(
            onTranscribed = { callbackCalled = true },
            onError = { callbackCalled = true },
        )

        delay(100)
        controller.cancel()
        delay(50)

        assertTrue(source.stopped.get())
        assertEquals(0, transcriber.transcribeCalls.get())
        assertEquals(false, callbackCalled)
        assertEquals(ChatVoiceInputState.Idle, controller.state)

        controller.release()
        assertEquals(1, transcriber.unloadCalls.get())
    }

    @Test
    fun earlyStopDuringPrepareReportsTooShortWithoutOpeningMic() = runBlocking {
        val modelGate = CompletableDeferred<Boolean>()
        var ready = false
        val source = FakeAudioSource(framesToEmit = 20)
        val transcriber = FakeTranscriber(available = { ready })
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = {
                val ok = modelGate.await()
                ready = ok
                ok
            },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = { done.complete(Unit) },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        delay(40)
        controller.stopAndTranscribe()
        modelGate.complete(true)

        withTimeout(5_000L) { done.await() }
        assertEquals(ChatVoiceInputError.TOO_SHORT, error)
        assertEquals(0, transcriber.transcribeCalls.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun silentRecordingDoesNotCallTranscriberOrSend() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 15, amplitude = 0f) // 450ms silence
        val transcriber = FakeTranscriber(resultText = ".")
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var transcribed: String? = null
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = {
                transcribed = it
                done.complete(Unit)
            },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertNull(transcribed)
        assertEquals(ChatVoiceInputError.NO_SPEECH_DETECTED, error)
        assertEquals(0, transcriber.transcribeCalls.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun punctuationOnlyTranscriptIsRejectedWithoutSending() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 15)
        val transcriber = FakeTranscriber(resultText = "。")
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
        )

        val done = CompletableDeferred<Unit>()
        var transcribed: String? = null
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = {
                transcribed = it
                done.complete(Unit)
            },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertNull(transcribed)
        assertEquals(ChatVoiceInputError.NO_SPEECH_DETECTED, error)
        assertEquals(1, transcriber.transcribeCalls.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }

    @Test
    fun speechGateRejectingNoiseSkipsTranscriber() = runBlocking {
        val source = FakeAudioSource(framesToEmit = 15, amplitude = 0.25f)
        val transcriber = FakeTranscriber(resultText = "Good, good, good, good.")
        val controller = ChatVoiceInputController(
            scope = this,
            ensureModelReady = { true },
            transcriber = transcriber,
            audioSourceFactory = { source },
            ioDispatcher = Dispatchers.IO,
            decodeDispatcher = Dispatchers.Default,
            speechGate = { _, _ -> false },
        )

        val done = CompletableDeferred<Unit>()
        var transcribed: String? = null
        var error: ChatVoiceInputError? = null

        controller.startRecording(
            onTranscribed = {
                transcribed = it
                done.complete(Unit)
            },
            onError = {
                error = it
                done.complete(Unit)
            },
        )

        withTimeout(5_000L) { done.await() }
        assertNull(transcribed)
        assertEquals(ChatVoiceInputError.NO_SPEECH_DETECTED, error)
        assertEquals(0, transcriber.transcribeCalls.get())
        assertEquals(ChatVoiceInputState.Idle, controller.state)
    }
}
