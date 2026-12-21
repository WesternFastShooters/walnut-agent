package ai.walnut.app.ambient

import ai.walnut.app.settings.AppLinkConfig
import ai.walnut.app.settings.WalnutAmbientAudioService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {
    @Test
    fun matchesExactWakePhraseAndExtractsTrailingCommand() {
        val bare = WakeWordMatcher.match("罗汉果", "罗汉果")
        assertTrue(bare.matched)
        assertEquals("", bare.trailingCommand)

        val withCmd = WakeWordMatcher.match("罗汉果，帮我定个5分钟的计时器", "罗汉果")
        assertTrue(withCmd.matched)
        assertEquals("帮我定个5分钟的计时器", withCmd.trailingCommand)

        val withPrefix = WakeWordMatcher.match("喂，罗汉果！明天早上七点叫我", "罗汉果")
        assertTrue(withPrefix.matched)
        assertEquals("明天早上七点叫我", withPrefix.trailingCommand)
    }

    @Test
    fun toleratesSingleCharAsrSlipForThreeCharWakePhrase() {
        val fuzzy = WakeWordMatcher.match("罗汉国帮我查一下天气", "罗汉果")
        assertTrue(fuzzy.matched)
        assertEquals("帮我查一下天气", fuzzy.trailingCommand)

        val unrelated = WakeWordMatcher.match("今天天气真不错", "罗汉果")
        assertFalse(unrelated.matched)
    }

    @Test
    fun rejectsEmptyOrSingleCharWakePhrase() {
        assertFalse(WakeWordMatcher.match("罗汉果", "").matched)
        assertFalse(WakeWordMatcher.match("罗汉果", "罗").matched)
        assertEquals("罗 汉 果 :4.5", SherpaZipformerTranscriber.formatCjkHotwords("罗汉果"))
        assertEquals("", SherpaZipformerTranscriber.formatCjkHotwords("罗"))
        val quiet = FloatArray(1600) { 0.005f }
        val norm = SherpaZipformerTranscriber.normalizeFarField(quiet)
        assertTrue(norm[0] > 0.05f)
    }

    @Test
    fun wakeWordKeepsBackgroundRuntimeAndAudioServiceAlive() {
        val wakeOnly = AppLinkConfig(
            enabled = false,
            smsEnabled = false,
            ambientListeningEnabled = false,
            allowedPackages = emptySet(),
            wakeWordEnabled = true,
            wakeWordPhrase = "罗汉果",
        )
        assertTrue(wakeOnly.isWakeWordActive)
        assertTrue(wakeOnly.shouldKeepAliveInBackground)
        assertTrue(WalnutAmbientAudioService.shouldRun(wakeOnly, hasAudioPermission = true))
        assertFalse(WalnutAmbientAudioService.shouldRun(wakeOnly, hasAudioPermission = false))

        val allOff = AppLinkConfig()
        assertFalse(allOff.isWakeWordActive)
        assertFalse(allOff.shouldKeepAliveInBackground)
        assertFalse(WalnutAmbientAudioService.shouldRun(allOff, hasAudioPermission = true))
    }
}
