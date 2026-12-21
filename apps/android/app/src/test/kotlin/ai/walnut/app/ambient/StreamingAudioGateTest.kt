package ai.walnut.app.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingAudioGateTest {
    private val sr = 16_000
    private val frame = FloatArray(480) { 0.01f }

    @Test
    fun forwardsSpeechImmediatelyWithoutWaitingForVoiceprint() {
        val gate = StreamingAudioGate()
        var now = 0L
        val silent = gate.onFrameLabeled(frame, sr, speakingNow = false, nowMs = now)
        assertEquals(1, silent.size)
        assertTrue(silent.single().samples.all { it == 0f })
        assertNull(silent.single().speaker)

        now += 30
        // 第一帧说话就必须放行，不等声纹分类结果
        val speech = gate.onFrameLabeled(frame, sr, speakingNow = true, nowMs = now)
        assertEquals(1, speech.size)
        assertEquals(480, speech.single().samples.size)
        assertTrue(speech.single().samples.any { kotlin.math.abs(it) > 0f })
        assertNull(speech.single().speaker)
    }

    @Test
    fun inaudibleNoiseFramesAreReplacedWithSilenceEvenWhileVadHolds() {
        val gate = StreamingAudioGate()
        val noise = FloatArray(480) { 0.0003f }
        val out = gate.onFrameLabeled(noise, sr, speakingNow = true, nowMs = 0L)
        assertEquals(1, out.size)
        assertTrue(out.single().samples.all { it == 0f })
    }

    @Test
    fun allSpeakersPassOriginalAudioIncludingUserAndUnknown() {
        val gate = StreamingAudioGate(
            classifyWindowMs = 600L,
            minSpeechMsForClassify = 600L,
            classifyIntervalMs = 0L,
        )
        var now = 0L
        for (speaker in listOf("other", "user", "known", "unknown")) {
            // 先清空状态，再开始一段新的语音
            gate.reset()
            repeat(20) {
                val out = gate.onFrameLabeled(frame, sr, speakingNow = true, nowMs = now)
                assertTrue(out.single().samples.any { kotlin.math.abs(it) > 0f })
                now += 30
                if (it == 19) {
                    val request = gate.takeClassifyRequest(now)
                    if (request != null) gate.onDecision(speaker, request, now)
                }
            }
            val labelled = gate.onFrameLabeled(frame, sr, speakingNow = true, nowMs = now)
            assertEquals(speaker, labelled.single().speaker)
            now += 30
        }
        assertNotNull(gate.takeClassifyRequest(now))
    }

    @Test
    fun multipleOtherSpeakersStayContinuousWithoutGaps() {
        val gate = StreamingAudioGate(
            classifyWindowMs = 600L,
            minSpeechMsForClassify = 600L,
            classifyIntervalMs = 0L,
        )
        var now = 0L
        var nonSilentFrames = 0
        repeat(80) { i ->
            val out = gate.onFrameLabeled(frame, sr, speakingNow = true, nowMs = now)
            now += 30
            assertEquals(1, out.size)
            if (i % 10 == 0) {
                val req = gate.takeClassifyRequest(now)
                if (req != null) gate.onDecision("other", req, now)
            }
            if (out.single().samples.any { kotlin.math.abs(it) > 0f }) nonSilentFrames += 1
        }
        // 输出连续且有声音，不出现整段空白停顿
        assertEquals(80, nonSilentFrames)
    }

    @Test
    fun shortUtterancePassesWithoutAnyVoiceprintDecision() {
        val gate = StreamingAudioGate()
        var now = 0L
        var nonSilent = 0
        // 20 帧 = 600ms，低于 1.3s 分类门槛，不会产生声纹请求
        repeat(20) {
            val out = gate.onFrameLabeled(frame, sr, speakingNow = true, nowMs = now)
            assertEquals(1, out.size)
            assertNull(out.single().speaker)
            if (out.single().samples.any { kotlin.math.abs(it) > 0f }) nonSilent += 1
            now += 30
        }
        assertNull(gate.takeClassifyRequest(now))
        assertEquals(20, nonSilent)
    }

    @Test
    fun resetRestartsCleanlyAndNextFrameIsImmediate() {
        val gate = StreamingAudioGate()
        var now = 0L
        repeat(40) {
            gate.onFrame(frame, sr, speakingNow = true, nowMs = now)
            now += 30
        }
        assertTrue(gate.reset().isEmpty())
        val out = gate.onFrame(frame, sr, speakingNow = true, nowMs = now)
        assertEquals(1, out.size)
        assertTrue(out.single().any { kotlin.math.abs(it) > 0f })
        assertEquals("unknown", gate.lastSpeakerDecision)
    }
}
