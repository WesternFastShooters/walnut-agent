package ai.walnut.app.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class SpeakerNormalizationTest {
    @Test
    fun quietSpeechIsBoostedToTargetRms() {
        val quiet = FloatArray(1600) { if (it % 2 == 0) 0.03f else -0.03f } // rms 0.03, peak 0.03
        val out = SherpaSpeakerExtractor.normalizeForEmbedding(quiet, targetRms = 0.08f, maxGain = 8f)
        var sumSq = 0.0
        for (v in out) sumSq += v.toDouble() * v.toDouble()
        val rms = sqrt(sumSq / out.size).toFloat()
        assertTrue("expected ~0.08 but was $rms", kotlin.math.abs(rms - 0.08f) < 0.005f)
    }

    @Test
    fun loudSpeechIsLeftUntouched() {
        val loud = FloatArray(1600) { if (it % 2 == 0) 0.3f else -0.3f } // rms 0.3
        assertSame(loud, SherpaSpeakerExtractor.normalizeForEmbedding(loud, targetRms = 0.08f, maxGain = 8f))
    }

    @Test
    fun gainIsCappedAndNeverClips() {
        val spike = FloatArray(1600) { if (it == 0) 0.2f else if (it % 2 == 1) 0.001f else -0.001f }
        val out = SherpaSpeakerExtractor.normalizeForEmbedding(spike, targetRms = 0.08f, maxGain = 8f)
        assertEquals(0.98f, out[0], 0.001f) // 放大后峰值被限制在 0.98，不削波
        for (v in out) assertTrue(kotlin.math.abs(v) <= 1f)
    }

    @Test
    fun silentInputIsLeftUntouched() {
        val silent = FloatArray(1600)
        assertSame(silent, SherpaSpeakerExtractor.normalizeForEmbedding(silent))
    }
}

