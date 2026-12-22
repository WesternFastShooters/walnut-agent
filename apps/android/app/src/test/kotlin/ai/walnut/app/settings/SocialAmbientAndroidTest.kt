package ai.walnut.app.settings

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialAmbientAndroidTest {

    @Test
    fun pcmCodecEncodesSigned16LeAndChunksInto20msFrames() {
        val pcm = PcmFrameCodec.floatToPcm16Le(floatArrayOf(0f, 1f, -1f, 0.5f))
        assertEquals(8, pcm.size)
        assertArrayEquals(byteArrayOf(0, 0), pcm.copyOfRange(0, 2))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x7F), pcm.copyOfRange(2, 4))
        assertArrayEquals(byteArrayOf(0x01, 0x80.toByte()), pcm.copyOfRange(4, 6))
        assertEquals(640, PcmFrameCodec.frameSizeBytes(16_000))
        assertEquals(960, PcmFrameCodec.frameSizeBytes(24_000))

        val frames = PcmFrameCodec.chunkFrames(ByteArray(1300) { it.toByte() }, 640)
        assertEquals(3, frames.size)
        assertEquals(640, frames[0].size)
        assertEquals(640, frames[1].size)
        assertEquals(20, frames[2].size)
        assertTrue(PcmFrameCodec.chunkFrames(ByteArray(0), 640).isEmpty())
    }

    @Test
    fun ambientModeSupportsOffPassiveTactical() {
        assertEquals(AmbientMode.Off, AmbientMode.parse("off"))
        assertEquals(AmbientMode.Passive, AmbientMode.parse("passive"))
        assertEquals(AmbientMode.Tactical, AmbientMode.parse("tactical"))
        assertEquals("off", AmbientMode.Off.wireValue)
        assertEquals(AmbientMode.Passive, AmbientMode.Tactical.toggled())
        assertEquals(AmbientMode.Passive, AmbientMode.Off.toggled())
    }

    @Test
    fun consentPolicyKeepsOriginalWording() {
        val text = AmbientConsentPolicy.CONSENT_TEXT_ZH
        assertTrue(text.contains("开启「主动响应」后"))
        assertTrue(text.contains("实时发送到阿里云（通义千问）"))
        assertTrue(text.contains("「被动监听」只在手机本地转写，不上传声音"))
        assertTrue(text.contains("你可以随时切换到关闭或被动监听"))
        assertEquals("qwen_audio_upload", AmbientConsentPolicy.KEY_QWEN_AUDIO_UPLOAD)
        assertEquals(1, AmbientConsentPolicy.CURRENT_VERSION)
    }

    @Test
    fun selfSpeechPayloadIsSeparateFromAmbientSpeechAndSkipsNoise() {
        val payload = AmbientSpeechPolicy.buildSelfSpeechPayload(
            text = "  我们自己刚才说的话  ",
            startedMs = 1_000L,
            endedMs = 2_500L,
            durationMs = 1_500L,
            confidence = 0.9f,
            clientEventId = "self-1",
            sessionId = "sess-a",
        )
        assertNotNull(payload)
        assertEquals("self_speech", payload!!.optString("kind"))
        assertEquals("我们自己刚才说的话", payload.optString("text"))
        assertEquals("self-1", payload.optString("clientEventId"))
        assertEquals("sess-a", payload.optString("sessionId"))

        val other = AmbientSpeechPolicy.buildPayload(
            text = "旁人说的一句话",
            timestampMs = 2_000L,
            durationMs = 1_000L,
            confidence = 0.8f,
            speaker = "other",
            speakerLabel = "A",
            clientEventId = "amb-1",
        )
        assertNotNull(other)
        assertEquals("ambient_speech", other!!.optString("kind"))

        assertNull(AmbientSpeechPolicy.buildSelfSpeechPayload("嗯", 0, 100, 100, null, null))
        assertNull(AmbientSpeechPolicy.buildSelfSpeechPayload("   ", 0, 100, 100, null, null))
    }

    @Test
    fun audioStreamerParsesEndpointAndStatus() {
        assertEquals("127.0.0.1" to 8787, AmbientAudioStreamer.parseHostPort("http://127.0.0.1:8787/api/ambient/status"))
        assertEquals("10.0.2.2" to 9001, AmbientAudioStreamer.parseHostPort("http://10.0.2.2:9001/x"))
        val (mode, sid) = AmbientAudioStreamer.parseStatusForTest(
            """{"status":{"mode":"tactical","socialSessionId":"sess-42"}}""",
        )
        assertEquals("tactical", mode)
        assertEquals("sess-42", sid)
    }

    @Test
    fun proactiveVoiceCapabilityDecouplesCloudAndOnDeviceBackends() {
        val cloudMissing = resolveProactiveVoiceCapability(
            providerWire = "doubao",
            cloudApiKeyConfigured = false,
            onDeviceModelReady = false,
        )
        assertEquals(ProactiveVoiceBackendId.DoubaoCloud, cloudMissing.backend)
        assertEquals(false, cloudMissing.available)
        assertEquals(true, cloudMissing.requiresCloudAudioConsent)
        assertEquals(ProactiveVoiceUnavailableReason.MissingCloudApiKey, cloudMissing.unavailableReason)

        val cloudReady = resolveProactiveVoiceCapability(
            providerWire = "doubao",
            cloudApiKeyConfigured = true,
            onDeviceModelReady = false,
        )
        assertEquals(true, cloudReady.available)
        assertEquals(true, cloudReady.requiresCloudAudioConsent)
        assertNull(cloudReady.unavailableReason)

        val onDeviceNotReady = resolveProactiveVoiceCapability(
            providerWire = "on_device",
            cloudApiKeyConfigured = false,
            onDeviceModelReady = false,
        )
        assertEquals(ProactiveVoiceBackendId.OnDevice, onDeviceNotReady.backend)
        assertEquals(false, onDeviceNotReady.available)
        assertEquals(false, onDeviceNotReady.requiresCloudAudioConsent)
        assertEquals(ProactiveVoiceUnavailableReason.OnDeviceModelNotReady, onDeviceNotReady.unavailableReason)

        val onDeviceReady = resolveProactiveVoiceCapability(
            providerWire = "on_device",
            cloudApiKeyConfigured = false,
            onDeviceModelReady = true,
        )
        assertEquals(true, onDeviceReady.available)
        assertEquals(false, onDeviceReady.requiresCloudAudioConsent)
        assertNull(onDeviceReady.unavailableReason)
    }

    @Test
    fun chatToggleCyclesTwoStatesWhenProactiveUnavailableAndThreeWhenAvailable() {
        // Unavailable: Off -> Passive -> Off
        assertEquals(AmbientMode.Passive, nextAmbientModeForToggle(ambientEnabled = false, currentMode = AmbientMode.Passive, proactiveAvailable = false))
        assertEquals(AmbientMode.Off, nextAmbientModeForToggle(ambientEnabled = true, currentMode = AmbientMode.Passive, proactiveAvailable = false))
        assertEquals(AmbientMode.Off, nextAmbientModeForToggle(ambientEnabled = true, currentMode = AmbientMode.Tactical, proactiveAvailable = false))

        // Available: Off -> Passive -> Tactical -> Off
        assertEquals(AmbientMode.Passive, nextAmbientModeForToggle(ambientEnabled = false, currentMode = AmbientMode.Passive, proactiveAvailable = true))
        assertEquals(AmbientMode.Tactical, nextAmbientModeForToggle(ambientEnabled = true, currentMode = AmbientMode.Passive, proactiveAvailable = true))
        assertEquals(AmbientMode.Off, nextAmbientModeForToggle(ambientEnabled = true, currentMode = AmbientMode.Tactical, proactiveAvailable = true))
    }
}
