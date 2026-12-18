package ai.pieto.app.ambient

import ai.pieto.app.settings.AmbientMicConflictMonitor
import ai.pieto.app.settings.AmbientSpeechPolicy
import ai.pieto.app.settings.ScheduledQuietHours
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime
import kotlin.math.sin

class AmbientPipelineTest {

    @Test
    fun outboxRetriesWithExponentialBackoffAndDropsExpiredItems() {
        var now = 1_000L
        val outbox = AmbientEventOutbox(
            maxItems = 3,
            ttlMs = 10_000L,
            baseBackoffMs = 1_000L,
            maxBackoffMs = 4_000L,
            clock = { now },
        )

        outbox.enqueue("e1", """{"text":"one"}""", createdAtMs = now)
        outbox.enqueue("e2", """{"text":"two"}""", createdAtMs = now + 500)

        // First attempt fails -> backoff 1000ms
        assertEquals(0, outbox.flush { false })
        assertEquals(2, outbox.size())
        assertEquals(1_000L, outbox.nextRetryDelayMs(now))

        // Before backoff elapses, flush does nothing
        now += 500L
        assertEquals(0, outbox.flush { true })

        // After backoff, fails again -> backoff 2000ms
        now += 500L
        assertEquals(0, outbox.flush { false })
        assertEquals(2_000L, outbox.nextRetryDelayMs(now))

        // Force retry on engine recovery -> sends both
        val sent = mutableListOf<String>()
        outbox.forceRetryNow()
        assertEquals(2, outbox.flush { sent.add(it.id); true })
        assertEquals(listOf("e1", "e2"), sent)
        assertEquals(0, outbox.size())

        // Expired item is pruned automatically
        outbox.enqueue("old", """{"text":"stale"}""", createdAtMs = now)
        now += 15_000L
        assertEquals(0, outbox.size())
    }

    @Test
    fun energyVadSegmentsSpeechAndIgnoresPureSilence() {
        val vad = EnergyVadSegmenter(minSpeechMs = 180L, silenceEndMs = 450L, maxUtteranceMs = 5_000L)
        val sampleRate = 16_000
        val frameSize = 480 // 30ms
        val silence = FloatArray(frameSize) { 0.0005f }
        val voice = FloatArray(frameSize) { i -> (0.25 * sin(2.0 * Math.PI * 440.0 * i / sampleRate)).toFloat() }

        // 1s of silence -> 0 utterances
        var emitted = mutableListOf<UtteranceSegment>()
        repeat(35) { emitted.addAll(vad.acceptFrame(silence, sampleRate, it * 30L)) }
        assertTrue(emitted.isEmpty())

        // 600ms of voice followed by 600ms of silence -> exactly 1 utterance
        repeat(20) { emitted.addAll(vad.acceptFrame(voice, sampleRate, 2_000L + it * 30L)) }
        repeat(20) { emitted.addAll(vad.acceptFrame(silence, sampleRate, 3_000L + it * 30L)) }
        assertEquals(1, emitted.size)
        assertTrue(emitted[0].durationMs >= 600L)
    }

    @Test
    fun neuralVadDoesNotSilentlyFallBackToEnergyVadWhenModelMissing() {
        val missingModel = java.io.File("/nonexistent/pieto-silero-vad-missing.onnx")
        val vad = SherpaSileroVadSegmenter(modelFile = missingModel)
        val sampleRate = 16_000
        val frameSize = 480
        val silence = FloatArray(frameSize) { 0.0005f }
        val voice = FloatArray(frameSize) { i -> (0.25 * sin(2.0 * Math.PI * 440.0 * i / sampleRate)).toFloat() }

        assertFalse(vad.isAvailable())
        val emitted = mutableListOf<UtteranceSegment>()
        repeat(20) { emitted.addAll(vad.acceptFrame(voice, sampleRate, 1_000L + it * 30L)) }
        repeat(20) { emitted.addAll(vad.acceptFrame(silence, sampleRate, 2_000L + it * 30L)) }
        emitted.addAll(vad.flush(sampleRate, 3_000L))
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun healthMonitorTracksEngineWaitRecoveryDeadMicAndTimeouts() {
        var now = 10_000L
        val mon = AmbientHealthMonitor(engineFailureThreshold = 3, inferenceTimeoutLimit = 3, clock = { now })
        mon.setState(AmbientRuntimeState.Running)

        assertFalse(mon.recordEngineProbe(false))
        assertFalse(mon.recordEngineProbe(false))
        assertEquals(AmbientRuntimeState.Running, mon.state.value)
        assertFalse(mon.recordEngineProbe(false))
        assertEquals(AmbientRuntimeState.WaitingEngine, mon.state.value)

        // Engine recovers -> returns true & restores Running
        assertTrue(mon.recordEngineProbe(true))
        assertEquals(AmbientRuntimeState.Running, mon.state.value)

        // Dead mic -> NeedsUserResume
        mon.reportDeadMic()
        assertEquals(AmbientRuntimeState.NeedsUserResume, mon.state.value)

        // 3 inference timeouts within 1h -> Degraded
        mon.setState(AmbientRuntimeState.Running)
        assertFalse(mon.recordInferenceTimeout())
        now += 1_000L
        assertFalse(mon.recordInferenceTimeout())
        now += 1_000L
        assertTrue(mon.recordInferenceTimeout())
        assertEquals(AmbientRuntimeState.Degraded, mon.state.value)
    }

    @Test
    fun ambientSpeechPolicyIncludesSpeakerLabelAndClientEventId() {
        val payload = AmbientSpeechPolicy.buildPayload(
            text = "你这个并发方案扛不住峰值",
            speaker = "other",
            speakerLabel = "b",
            speakerScore = 0.28f,
            clientEventId = "cid-123",
        )
        assertNotNull(payload)
        assertEquals("other", payload!!.getString("speaker"))
        assertEquals("B", payload.getString("speakerLabel"))
        assertEquals("cid-123", payload.getString("clientEventId"))
        assertEquals(0.28, payload.getDouble("speakerScore"), 0.001)
        assertEquals(listOf("pieto"), AmbientSpeechPolicy.DEFAULT_WAKE_WORDS)
        assertFalse(AmbientSpeechPolicy.detectWakeWord("撇脱，记住我现在的声音"))
        assertTrue(AmbientSpeechPolicy.detectWakeWord("Hey Pieto 帮我查一下"))
    }

    @Test
    fun speakerRouterDistinguishesUserClustersOthersAndResetsAfterSilence() {
        var now = 1_000L
        val router = SpeakerRouter(clock = { now })

        val userVec = floatArrayOf(1f, 0f, 0f, 0f)
        val otherA = floatArrayOf(0f, 1f, 0f, 0f)
        val otherA2 = floatArrayOf(0.05f, 0.98f, 0.1f, 0f)
        val otherB = floatArrayOf(0f, 0f, 1f, 0f)
        val ambiguous = floatArrayOf(0.55f, 0.83f, 0f, 0f) // cosine ~0.55 -> between 0.45 and 0.60

        // Unenrolled -> always unknown
        assertEquals("unknown", router.resolve(userVec, 2_000L, now).speaker)

        router.setUserVoiceprint(userVec)

        // Short segment (< 1.2s) -> unknown
        assertEquals("unknown", router.resolve(userVec, 800L, now).speaker)

        // User match
        val u = router.resolve(userVec, 2_000L, now)
        assertEquals("user", u.speaker)

        // Ambiguous -> unknown (never falsely labeled as user)
        val amb = router.resolve(ambiguous, 2_000L, now)
        assertEquals("unknown", amb.speaker)

        // Distinct bystanders get A and B, repeat voice stays A
        val a1 = router.resolve(otherA, 2_000L, now)
        assertEquals("other", a1.speaker)
        assertEquals("A", a1.speakerLabel)

        val a2 = router.resolve(otherA2, 2_000L, now + 5_000L)
        assertEquals("other", a2.speaker)
        assertEquals("A", a2.speakerLabel)

        val b1 = router.resolve(otherB, 2_000L, now + 10_000L)
        assertEquals("other", b1.speaker)
        assertEquals("B", b1.speakerLabel)

        // After 25 min silence -> clusters reset back to A
        now += 25 * 60_000L
        val afterReset = router.resolve(otherB, 2_000L, now)
        assertEquals("other", afterReset.speaker)
        assertEquals("A", afterReset.speakerLabel)
    }

    @Test
    fun powerGovernorEnforcesBatteryQuietHoursPlaybackAndNoiseDegradation() {
        val gov = AmbientPowerGovernor()

        // Normal daytime -> null (allowed)
        assertEquals(null, gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 80, isCharging = false, minuteOfDay = 14 * 60, isMusicActive = false)))

        // Low battery not charging -> PausedLowBattery; charging overrides it
        assertEquals(AmbientRuntimeState.PausedLowBattery, gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 15, isCharging = false, minuteOfDay = 14 * 60)))
        assertEquals(null, gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 15, isCharging = true, minuteOfDay = 14 * 60)))

        // Quiet hours 00:30-07:00 -> PausedQuietHours
        assertEquals(AmbientRuntimeState.PausedQuietHours, gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 2 * 60)))

        // Media playback -> PausedPlayback
        assertEquals(AmbientRuntimeState.PausedPlayback, gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 14 * 60, isMusicActive = true)))

        // Sustained noise (>80% speech ratio with mostly noise) -> sparse degraded
        var t = 0L
        gov.recordSegmentOutcome(durationMs = 25_000L, usefulText = false, nowMs = t)
        t += 30_000L
        gov.recordSegmentOutcome(durationMs = 30_000L, usefulText = false, nowMs = t)
        t += 31_000L
        gov.recordSegmentOutcome(durationMs = 5_000L, usefulText = false, nowMs = t)
        assertTrue(gov.isSparseDegraded())
        assertTrue(gov.shouldProcessFrame(30_000L + 1_000L))
        assertFalse(gov.shouldProcessFrame(30_000L + 10_000L))
    }

    @Test
    fun powerGovernorRespectsConfiguredScheduledQuietHours() {
        var quietHours = ScheduledQuietHours(
            enabled = true,
            start = LocalTime.of(22, 0),
            end = LocalTime.of(6, 0),
        )
        val gov = AmbientPowerGovernor(quietHoursProvider = { quietHours })

        // 22:30 and 05:30 are inside configured quiet window
        assertEquals(
            AmbientRuntimeState.PausedQuietHours,
            gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 22 * 60 + 30)),
        )
        assertEquals(
            AmbientRuntimeState.PausedQuietHours,
            gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 5 * 60 + 30)),
        )
        // 06:30 is outside configured quiet window (even though default hardcoded end was 07:00)
        assertEquals(
            null,
            gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 6 * 60 + 30)),
        )

        // Disabling quiet hours allows listening at 02:00
        quietHours = quietHours.copy(enabled = false)
        assertEquals(
            null,
            gov.evaluatePauseReason(AmbientPowerGovernor.Signals(batteryPercent = 90, minuteOfDay = 2 * 60)),
        )
    }

    @Test
    fun micConflictMonitorAvoidsPingPongLoopWhenYieldingToExternalApp() {
        // Pieto recording alone (session 42) -> no conflict
        assertFalse(AmbientMicConflictMonitor.hasOtherActiveRecorder(listOf(42), ownSessionId = 42))

        // External app (session 99) starts while Pieto is recording -> conflict
        assertTrue(AmbientMicConflictMonitor.hasOtherActiveRecorder(listOf(42, 99), ownSessionId = 42))

        // Pieto stops recording (ownSessionId = -1 or 0) while external app still holds mic -> remains conflicted
        assertTrue(AmbientMicConflictMonitor.hasOtherActiveRecorder(listOf(99), ownSessionId = -1))
        assertTrue(AmbientMicConflictMonitor.hasOtherActiveRecorder(listOf(99), ownSessionId = 0))

        // External app releases mic -> conflict clears so Pieto can resume
        assertFalse(AmbientMicConflictMonitor.hasOtherActiveRecorder(emptyList(), ownSessionId = -1))
    }

    @Test
    fun speakerRouterMatchesKnownSpeakerWithNameAndNote() {
        val router = SpeakerRouter()
        val userVec = floatArrayOf(1f, 0f, 0f, 0f)
        val bossVec = floatArrayOf(0f, 1f, 0f, 0f)
        val strangerVec = floatArrayOf(0f, 0f, 1f, 0f)

        router.setUserVoiceprint(userVec)
        router.setKnownVoiceprints(
            listOf(
                KnownSpeakerProfile(
                    id = "vp_boss",
                    name = "张三",
                    note = "直属老板",
                    embedding = bossVec,
                ),
            ),
        )

        val bossHit = router.resolve(floatArrayOf(0.02f, 0.99f, 0f, 0f), 2_000L, 10_000L)
        assertEquals("known", bossHit.speaker)
        assertEquals("张三", bossHit.speakerLabel)
        assertEquals("直属老板", bossHit.speakerNote)
        assertEquals("vp_boss", bossHit.speakerId)

        val strangerHit = router.resolve(strangerVec, 2_000L, 12_000L)
        assertEquals("other", strangerHit.speaker)
        assertEquals("A", strangerHit.speakerLabel)
        assertEquals(null, strangerHit.speakerNote)
    }

    @Test
    fun ambientSpeechPolicyAllowsKnownSpeakerNameAndNote() {
        val payload = AmbientSpeechPolicy.buildPayload(
            text = "下周二必须上线",
            speaker = "known",
            speakerLabel = "张三",
            speakerNote = "产品经理",
            speakerScore = 0.87f,
        )
        assertNotNull(payload)
        assertEquals("known", payload!!.getString("speaker"))
        assertEquals("张三", payload.getString("speakerLabel"))
        assertEquals("产品经理", payload.getString("speakerNote"))
    }

    @Test
    fun voiceprintStoreIsolatesDataSavesWavAndClaimsPendingWithin24h() {
        val tmpRoot = java.nio.file.Files.createTempDirectory("pieto-vp-test").toFile()
        try {
            val legacyModelsDir = java.io.File(tmpRoot, "ambient-models").apply { mkdirs() }
            val legacyUserVp = java.io.File(legacyModelsDir, "user_voiceprint.bin")
            val userVec = FloatArray(32) { if (it == 0) 1f else 0f }
            SpeakerRouter.saveVoiceprint(legacyUserVp, userVec)

            val storeDir = java.io.File(tmpRoot, "ambient-voiceprints")
            val store = VoiceprintStore(
                rootDir = storeDir,
                legacyUserVoiceprintFile = legacyUserVp,
                pendingTtlMs = 24L * 60L * 60L * 1000L,
            )

            // Auto-migrates legacy user voiceprint into isolated store
            assertTrue(store.hasUserVoiceprint())
            assertTrue(store.userVoiceprintFile.isFile)

            // Deleting models dir does not affect isolated voiceprint store
            legacyModelsDir.deleteRecursively()
            assertTrue(store.hasUserVoiceprint())

            // Upsert pending speaker with 2s PCM sample
            val revBeforeUpsert = VoiceprintStore.revision.value
            val pcm = FloatArray(16_000 * 2) { idx -> kotlin.math.sin(idx * 0.05).toFloat() * 0.3f }
            val otherVec = floatArrayOf(0f, 1f, 0f, 0f)
            val t0 = 1_000_000L
            val pending = store.upsertPending(
                clusterLabel = "A",
                embedding = otherVec,
                samplePcm = pcm,
                sampleRate = 16_000,
                sampleText = "这个需求下周二前要交付",
                nowMs = t0,
            )
            assertTrue(VoiceprintStore.revision.value > revBeforeUpsert)
            assertTrue(pending.hasSampleAudio)
            assertTrue(store.pendingSampleFile(pending.id).length() > 44)
            assertEquals(1, store.listPending(nowMs = t0 + 60_000L).size)

            // Claim pending -> known preserves WAV sample & removes pending
            val revBeforeClaim = VoiceprintStore.revision.value
            val claimed = store.claimPending(pending.id, name = "李四", note = "研发负责人", nowMs = t0 + 120_000L)
            assertTrue(VoiceprintStore.revision.value > revBeforeClaim)
            assertNotNull(claimed)
            assertEquals("李四", claimed!!.name)
            assertEquals("研发负责人", claimed.note)
            assertTrue(claimed.hasSampleAudio)
            assertTrue(store.knownSampleFile(claimed.id).length() > 44)
            assertEquals(0, store.listPending(nowMs = t0 + 120_000L).size)
            assertEquals(1, store.listKnown().size)

            // Upsert another pending and verify 24h expiry prunes it
            store.upsertPending(
                clusterLabel = "B",
                embedding = floatArrayOf(0f, 0f, 1f, 0f),
                samplePcm = pcm,
                sampleRate = 16_000,
                sampleText = "临时路人甲",
                nowMs = t0,
            )
            assertEquals(1, store.listPending(nowMs = t0 + 23L * 3600_000L).size)
            assertEquals(0, store.listPending(nowMs = t0 + 25L * 3600_000L).size)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
