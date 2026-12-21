package ai.walnut.app.settings

import ai.walnut.app.MainActivity
import ai.walnut.app.ambient.AmbientHealthMonitor
import ai.walnut.app.ambient.AmbientModelManager
import ai.walnut.app.ambient.AmbientPowerGovernor
import ai.walnut.app.ambient.AmbientReplayHook
import ai.walnut.app.ambient.AmbientRuntimeState
import ai.walnut.app.ambient.KnownSpeakerProfile
import ai.walnut.app.ambient.MicAudioCapture
import ai.walnut.app.ambient.SherpaZipformerTranscriber
import ai.walnut.app.ambient.SherpaSileroVadSegmenter
import ai.walnut.app.ambient.SherpaSpeakerExtractor
import ai.walnut.app.ambient.SpeakerDecision
import ai.walnut.app.ambient.SpeakerRouter
import ai.walnut.app.ambient.SpeechTranscriber
import ai.walnut.app.ambient.StreamingAudioGate
import ai.walnut.app.ambient.UtteranceSegment
import ai.walnut.app.ambient.VadSegmenter
import ai.walnut.app.ambient.VoiceprintStore
import ai.walnut.app.ambient.WalnutWakeOverlayController
import ai.walnut.app.ambient.WakeWordMatcher
import ai.walnut.app.runtime.WalnutRuntimeController
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 「听你所听」Android 前台监听服务（Spec Phase A）：
 * - 合规 `microphone` 类型前台服务，通知栏常驻真实运行状态 +「暂停/恢复」「切换模式」快捷按钮；
 * - 采集协程（AudioRecord + L1 门槛 + VAD）与推理协程（SenseVoice 转写 + 短持唤醒锁 + Outbox 投递）解耦；
 * - 集成冲突避让（通话/微信语音）、外放避让（isMusicActive）、引擎探活与断线补发、10 分钟闲时/低内存卸载、连续 10s 全零假活检测；
 * - 维护轻量后台 SSE 订阅，App 在后台时收到 `ambient.cue` 推送静默通知；
 * - Debug 构建支持 `ai.walnut.app.AMBIENT_REPLAY` 广播注入 WAV 或文本进行回归测试。
 */
class WalnutAmbientAudioService : Service() {
    companion object {
        private const val TAG = "WalnutAmbientAudio"
        private const val INPUT_LEVEL_MIN_RMS = 0.0005f
        private const val INPUT_LEVEL_MAX_RMS = 0.02f
        private const val NOTIFICATION_ID = 8789
        private const val CUE_NOTIFICATION_ID = 8790
        private const val RESUME_NOTIFICATION_ID = 8791

        private const val ACTION_START = "ai.walnut.app.ambient.START"
        private const val ACTION_STOP = "ai.walnut.app.ambient.STOP"
        private const val ACTION_TOGGLE_PAUSE = "ai.walnut.app.ambient.TOGGLE_PAUSE"
        private const val ACTION_TOGGLE_MODE = "ai.walnut.app.ambient.TOGGLE_MODE"
        private const val ACTION_MODE_UPDATED = "ai.walnut.app.ambient.MODE_UPDATED"
        private const val ACTION_RELOAD_VOICEPRINT = "ai.walnut.app.ambient.RELOAD_VOICEPRINT"
        private const val ACTION_CUE_FEEDBACK = "ai.walnut.app.ambient.CUE_FEEDBACK"
        private const val UI_PREFS_NAME = "walnut_ui_prefs"
        private const val KEY_AMBIENT_MODE = "ambient_mode"
        private const val EXTRA_CUE_ID = "cueId"
        private const val EXTRA_CUE_OUTCOME = "outcome"

        fun notifyVoiceprintUpdated(context: Context) {
            val app = context.applicationContext ?: context
            if (_runtimeState.value == AmbientRuntimeState.Stopped) return
            runCatching {
                app.startService(Intent(app, WalnutAmbientAudioService::class.java).setAction(ACTION_RELOAD_VOICEPRINT))
            }
        }

        private const val ENGINE_PROBE_INTERVAL_MS = 15_000L
        private const val SPEAKER_MARKER_STABLE_FRAMES = 10
        private const val SPEAKER_SMOOTH_WINDOW_MS = 3_000L
        private const val INFERENCE_TIMEOUT_MS = 5_000L
        private const val POWER_SIGNAL_POLL_MS = 5_000L

        private val _runtimeState = MutableStateFlow(AmbientRuntimeState.Stopped)
        val runtimeState: StateFlow<AmbientRuntimeState> = _runtimeState.asStateFlow()

        private val _currentMode = MutableStateFlow(AmbientMode.Passive)
        val currentMode: StateFlow<AmbientMode> = _currentMode.asStateFlow()

        /** 最近一帧环境麦的响度（0..1），供聊天页顶部声波指示条使用。 */
        private val _inputLevel = MutableStateFlow(0f)
        val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()

        fun updateCurrentMode(context: Context, mode: AmbientMode) {
            if (_currentMode.value == mode) return
            _currentMode.value = mode
            if (_runtimeState.value == AmbientRuntimeState.Stopped) return
            val app = context.applicationContext ?: context
            runCatching {
                app.startService(
                    Intent(app, WalnutAmbientAudioService::class.java).setAction(ACTION_MODE_UPDATED),
                )
            }
        }

        /** 必须由前台调用（Android 14+ 限制 microphone 前台服务仅可从前台启动）。 */
        fun start(context: Context) {
            val app = context.applicationContext ?: context
            if (!WalnutAppLinkStore.hasAudioPermission(app)) {
                _runtimeState.value = AmbientRuntimeState.Stopped
                return
            }
            val intent = Intent(app, WalnutAmbientAudioService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }.onFailure { t ->
                Log.w(TAG, "Failed to start WalnutAmbientAudioService: ${t.message}")
                _runtimeState.value = AmbientRuntimeState.NeedsUserResume
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext ?: context
            runCatching {
                app.stopService(Intent(app, WalnutAmbientAudioService::class.java))
            }
            _runtimeState.value = AmbientRuntimeState.Stopped
        }

        internal fun shouldRun(config: AppLinkConfig, hasAudioPermission: Boolean): Boolean =
            (config.ambientListeningEnabled || config.isWakeWordActive) && hasAudioPermission

        fun syncWithConfig(context: Context, config: AppLinkConfig) {
            if (shouldRun(config, WalnutAppLinkStore.hasAudioPermission(context))) {
                start(context)
            } else {
                stop(context)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var modelManager: AmbientModelManager
    private lateinit var voiceprintStore: VoiceprintStore
    private lateinit var transcriber: SpeechTranscriber
    private lateinit var speakerExtractor: SherpaSpeakerExtractor
    private lateinit var speakerRouter: SpeakerRouter
    private lateinit var powerGovernor: AmbientPowerGovernor
    private lateinit var vad: VadSegmenter
    private lateinit var healthMonitor: AmbientHealthMonitor
    private var conflictMonitor: AmbientMicConflictMonitor? = null
    private var audioManager: AudioManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val segmentChannel = Channel<UtteranceSegment>(capacity = 8)
    private val streamGateLock = Any()
    private val streamGate = StreamingAudioGate()
    private val uploadChannel = Channel<UploadChunk>(
        capacity = 1024,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private var streamSpeakerRouter: SpeakerRouter = SpeakerRouter(maxOtherClusters = 64)
    private var captureJob: Job? = null
    private var inferenceJob: Job? = null
    private var partialDecodeJob: Job? = null
    private var streamUploadJob: Job? = null
    private var streamClassifyJob: Job? = null
    private var streamStatsJob: Job? = null
    private val uploadFramesSent = AtomicLong(0L)
    private val uploadBytesSent = AtomicLong(0L)
    private val uploadDroppedFrames = AtomicLong(0L)
    private val uploadSendFailures = AtomicLong(0L)
    private val uploadQueueDepth = AtomicInteger(0)
    @Volatile
    private var lastUploadFailureLogMs = 0L
    @Volatile
    private var lastLoggedDecision = ""
    @Volatile
    private var lastDecisionLogMs = 0L
    private var probeJob: Job? = null
    private var sseJob: Job? = null
    @Volatile
    private var activeCapture: MicAudioCapture? = null
    @Volatile
    private var smoothedInputLevel = 0f

    @Volatile
    private var userPaused = false
    @Volatile
    private var micConflictBlocked = false
    @Volatile
    private var engineAvailable = true
    @Volatile
    private var lastPowerSignalPollMs: Long = 0L
    @Volatile
    private var cachedPowerSignals: AmbientPowerGovernor.Signals? = null

    private val audioStreamer: AmbientAudioStreamer by lazy {
        val statusUrl = { WalnutEventForwarder.resolveEngineEndpoint("/api/ambient/status") }
        AmbientAudioStreamer(
            tokenProvider = { WalnutRuntimeController.apiToken() },
            statusUrlProvider = statusUrl,
            hostProvider = {
                val (host, _) = AmbientAudioStreamer.parseHostPort(statusUrl())
                host
            },
            portProvider = {
                val (_, port) = AmbientAudioStreamer.parseHostPort(statusUrl())
                port
            },
        )
    }

    private var replayHook: AutoCloseable? = null

    override fun onCreate() {
        super.onCreate()
        _currentMode.value = AmbientMode.parse(
            getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_AMBIENT_MODE, null),
        )
        WalnutNotifications.ensureChannels(this)
        modelManager = AmbientModelManager(this)
        voiceprintStore = modelManager.voiceprintStore
        transcriber = SherpaZipformerTranscriber(
            modelManager = modelManager,
            hotwordsProvider = { WalnutAppLinkStore.loadConfig(applicationContext).wakeWordPhrase },
            numThreads = 2,
        )
        speakerExtractor = SherpaSpeakerExtractor(modelManager = modelManager, numThreads = 2)
        speakerRouter = SpeakerRouter()
        streamSpeakerRouter = SpeakerRouter(maxOtherClusters = 64)
        reloadVoiceprintsIntoRouter()
        powerGovernor = AmbientPowerGovernor(this)
        vad = SherpaSileroVadSegmenter(modelFile = modelManager.vadModelFile)
        healthMonitor = AmbientHealthMonitor()
        audioManager = getSystemService(AudioManager::class.java)
        wakeLock = getSystemService(PowerManager::class.java)?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "walnut:ambient-inference",
        )?.apply { setReferenceCounted(false) }

        serviceScope.launch {
            healthMonitor.state.collect { st ->
                _runtimeState.value = st
                updateForegroundNotification()
            }
        }

        conflictMonitor = AmbientMicConflictMonitor(
            context = this,
            ownSessionIdProvider = { activeCapture?.audioSessionId ?: -1 },
        ) { blocked ->
            micConflictBlocked = blocked
            if (blocked) {
                stopCaptureLoop()
                if (healthMonitor.state.value == AmbientRuntimeState.Running) {
                    healthMonitor.setState(AmbientRuntimeState.PausedConflict)
                }
            } else if (!userPaused && healthMonitor.state.value == AmbientRuntimeState.PausedConflict) {
                healthMonitor.setState(AmbientRuntimeState.Running)
                startCaptureLoop()
            }
        }

        replayHook = AmbientReplayHook.register(this, serviceScope) { seg ->
            segmentChannel.trySend(seg)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafely()
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                userPaused = !userPaused
                if (userPaused) {
                    stopCaptureLoop()
                    healthMonitor.setState(AmbientRuntimeState.Stopped)
                } else {
                    healthMonitor.setState(AmbientRuntimeState.Running)
                    startCaptureLoop()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MODE -> {
                // 模式切换必须经过界面授权与配置校验，通知栏不再直接切换。
                updateForegroundNotification()
                return START_NOT_STICKY
            }
            ACTION_MODE_UPDATED -> {
                if (_currentMode.value != AmbientMode.Tactical) {
                    runCatching { audioStreamer.close() }
                }
                WalnutEventForwarder.syncAmbientMode(_currentMode.value)
                updateForegroundNotification()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_VOICEPRINT -> {
                reloadVoiceprintsIntoRouter()
                return START_NOT_STICKY
            }
            ACTION_CUE_FEEDBACK -> {
                val cueId = intent.getStringExtra(EXTRA_CUE_ID).orEmpty()
                val outcome = intent.getStringExtra(EXTRA_CUE_OUTCOME).orEmpty()
                if (outcome != ProactiveCueFeedback.OUTCOME_IGNORED) {
                    getSystemService(NotificationManager::class.java)?.cancel(CUE_NOTIFICATION_ID)
                }
                sendCueFeedback(cueId, outcome)
                return START_NOT_STICKY
            }
        }

        val config = WalnutAppLinkStore.loadConfig(this)
        if (!shouldRun(config, WalnutAppLinkStore.hasAudioPermission(this))) {
            stopSelf()
            return START_NOT_STICKY
        }

        conflictMonitor?.start()
        WalnutEventForwarder.syncAmbientMode(_currentMode.value)

        startInferenceLoop()
        startStreamingUploadLoops()
        micConflictBlocked = conflictMonitor?.isMicBusy() == true
        if (!userPaused && !micConflictBlocked) {
            healthMonitor.setState(AmbientRuntimeState.Running)
            startCaptureLoop()
        } else if (!userPaused && micConflictBlocked) {
            healthMonitor.setState(AmbientRuntimeState.PausedConflict)
        }
        startEngineProbeLoop()
        startBackgroundCueSseLoop()

        return START_NOT_STICKY
    }

    private fun reloadVoiceprintsIntoRouter() {
        val userVoiceprint = voiceprintStore.loadUserVoiceprint()
        val known = voiceprintStore.listKnown().map {
            KnownSpeakerProfile(
                id = it.id,
                name = it.name,
                note = it.note,
                embedding = it.embedding,
            )
        }
        speakerRouter.setUserVoiceprint(userVoiceprint)
        speakerRouter.setKnownVoiceprints(known)
        streamSpeakerRouter.setUserVoiceprint(userVoiceprint)
        streamSpeakerRouter.setKnownVoiceprints(known)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            serviceScope.launch(Dispatchers.IO) {
                runCatching { transcriber.unload() }
                runCatching { speakerExtractor.unload() }
            }
        }
    }

    override fun onDestroy() {
        runCatching { audioStreamer.close() }
        runCatching { replayHook?.close() }
        replayHook = null
        conflictMonitor?.stop()
        val pendingCaptureJob = captureJob
        stopCaptureLoop()
        probeJob?.cancel()
        sseJob?.cancel()
        inferenceJob?.cancel()
        streamUploadJob?.cancel()
        streamClassifyJob?.cancel()
        synchronized(streamGateLock) { streamGate.reset(emitTail = false) }
        segmentChannel.close()
        runCatching {
            runBlocking {
                withTimeoutOrNull(400L) {
                    pendingCaptureJob?.join()
                }
            }
        }
        runCatching { vad.close() }
        runCatching { transcriber.close() }
        runCatching { speakerExtractor.unload() }
        speakerRouter.resetOtherClusters()
        powerGovernor.reset()
        releaseWakeLock()
        healthMonitor.reset()
        _runtimeState.value = AmbientRuntimeState.Stopped
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafely() {
        runCatching {
            val notif = buildForegroundNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }.onFailure { t ->
            Log.w(TAG, "startForegroundSafely failed: ${t.message}")
        }
    }

    private fun startCaptureLoop() {
        if (captureJob?.isActive == true) return
        val capture = MicAudioCapture(
            onDeadMic = {
                Log.w(TAG, "Dead mic detected (10s all-zero PCM); requesting foreground user resume")
                healthMonitor.reportDeadMic()
                stopCaptureLoop()
                postTapToResumeNotification()
            },
        )
        activeCapture = capture
        captureJob = serviceScope.launch(Dispatchers.IO) {
            if (modelManager.hasBundledModels() &&
                (!modelManager.isVadModelReady() || !modelManager.isSpeakerModelReady() || !modelManager.isAsrModelReady())
            ) {
                modelManager.ensureBundledModelsReady()
            }
            if (!vad.isAvailable()) {
                Log.e(TAG, "Silero VAD model unavailable; stopping ambient capture instead of falling back to energy VAD")
                healthMonitor.setState(AmbientRuntimeState.ModelMissing)
                return@launch
            }
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            if (!capture.start()) {
                healthMonitor.reportDeadMic()
                postTapToResumeNotification()
                return@launch
            }
            vad.reset()
            val liveBuf = FloatArray(16_000 * 12)
            var liveLen = 0
            var lastPartialAtMs = 0L
            try {
                while (isActive && !userPaused && !micConflictBlocked) {
                    val frame = capture.readFrame()
                    if (frame == null) {
                        resetInputLevel()
                        healthMonitor.reportDeadMic()
                        postTapToResumeNotification()
                        break
                    }
                    // 引擎不可用时保留麦会话但暂停 VAD 与推理，避免后台重开麦拿不到声音（Spec 7.3）
                    if (!engineAvailable) {
                        resetInputLevel()
                        resetStreamGate(emitTail = false)
                        continue
                    }
                    // 功耗与防空转护栏：低电量 / 夜间静默 / 媒体外放 / 持续噪声稀疏抽检（Spec 6.3）
                    val wakeActive = WalnutAppLinkStore.loadConfig(applicationContext).isWakeWordActive
                    val rawPauseReason = powerGovernor.evaluatePauseReason(readPowerSignals())
                    val pauseReason = if (wakeActive && rawPauseReason == AmbientRuntimeState.PausedQuietHours) {
                        null
                    } else {
                        rawPauseReason
                    }
                    if (pauseReason != null) {
                        resetInputLevel()
                        resetStreamGate(emitTail = false)
                        if (healthMonitor.state.value != pauseReason) {
                            Log.i(TAG, "[wake] capture paused reason=$pauseReason wakeActive=$wakeActive")
                            healthMonitor.setState(pauseReason)
                            vad.reset()
                        }
                        continue
                    } else if (healthMonitor.state.value in setOf(
                            AmbientRuntimeState.PausedPlayback,
                            AmbientRuntimeState.PausedLowBattery,
                            AmbientRuntimeState.PausedQuietHours,
                        )
                    ) {
                        Log.i(TAG, "[wake] capture resumed from ${healthMonitor.state.value}")
                        healthMonitor.setState(AmbientRuntimeState.Running)
                    }
                    updateInputLevel(frame)
                    if (!wakeActive && !powerGovernor.shouldProcessFrame(System.currentTimeMillis())) {
                        if (_currentMode.value == AmbientMode.Tactical) {
                            forwardStreamFrame(frame, capture.sampleRate, speakingNow = false)
                        } else {
                            resetStreamGate(emitTail = false)
                        }
                        continue
                    }

                    // 语音播报回复期间跳过收音与切句，防止把自己的播报声录进去自言自语
                    if (ai.walnut.app.ambient.WalnutVoiceSpeaker.isSpeaking()) {
                        liveLen = 0
                        resetInputLevel()
                        continue
                    }
                    val segments = vad.acceptFrame(frame, capture.sampleRate)
                    val nowMs = System.currentTimeMillis()
                    if (WalnutWakeOverlayController.isListeningForFollowup(nowMs)) {
                        if (vad.isSpeechActive()) {
                            val room = liveBuf.size - liveLen
                            val copyCount = minOf(frame.size, room)
                            if (copyCount > 0) {
                                System.arraycopy(frame, 0, liveBuf, liveLen, copyCount)
                                liveLen += copyCount
                            }
                            if (liveLen >= capture.sampleRate / 3 &&
                                nowMs - lastPartialAtMs >= 350L &&
                                partialDecodeJob?.isActive != true
                            ) {
                                lastPartialAtMs = nowMs
                                val snap = liveBuf.copyOf(liveLen)
                                val sr = capture.sampleRate
                                partialDecodeJob = serviceScope.launch(Dispatchers.Default) {
                                    if (!transcriber.isAvailable()) return@launch
                                    val partial = runCatching { transcriber.transcribe(snap, sr)?.text.orEmpty() }.getOrDefault("")
                                    if (partial.isNotBlank() && !AmbientSpeechPolicy.isNoise(partial)) {
                                        WalnutWakeOverlayController.updatePartialTranscript(partial)
                                    }
                                }
                            }
                        } else if (segments.isNotEmpty() || liveLen > 0) {
                            liveLen = 0
                        }
                    } else if (liveLen > 0) {
                        liveLen = 0
                    }
                    for (seg in segments) {
                        liveLen = 0
                        modelManager.markSpeechActivity()
                        segmentChannel.trySend(seg)
                    }
                    // 显式语音唤醒浮层打开期间，主动监听的云端实时推流临时让位，浮层收起后原地无感恢复
                    if (_currentMode.value == AmbientMode.Tactical && !WalnutWakeOverlayController.isShowing()) {
                        forwardStreamFrame(frame, capture.sampleRate, vad.isSpeechActive())
                    } else {
                        resetStreamGate(emitTail = false)
                    }
                }
            } finally {
                resetInputLevel()
                resetStreamGate(emitTail = false)
                capture.stop()
                if (activeCapture === capture) activeCapture = null
            }
        }
    }

    private fun updateInputLevel(frame: FloatArray) {
        val rms = MicAudioCapture.computeRms(frame)
        // 环境录音的 RMS 很小（安静约 0.0003，正常说话约 0.001~0.03）。
        // 用对数映射把这段范围拉伸到 0..1，方块才会随人声明显起伏。
        val target = if (rms <= INPUT_LEVEL_MIN_RMS) {
            0f
        } else {
            (kotlin.math.ln(rms / INPUT_LEVEL_MIN_RMS) / kotlin.math.ln(INPUT_LEVEL_MAX_RMS / INPUT_LEVEL_MIN_RMS))
                .coerceIn(0f, 1f)
        }
        val decayed = maxOf(target, smoothedInputLevel * 0.80f)
        val next = if (decayed < 0.01f) 0f else decayed
        smoothedInputLevel = next
        if (kotlin.math.abs(next - _inputLevel.value) >= 0.01f || (next == 0f && _inputLevel.value != 0f)) {
            _inputLevel.value = next
        }
    }

    private fun resetInputLevel() {
        smoothedInputLevel = 0f
        if (_inputLevel.value != 0f) _inputLevel.value = 0f
    }

    private fun stopCaptureLoop() {
        captureJob?.cancel()
        captureJob = null
        activeCapture?.stop()
        activeCapture = null
        resetInputLevel()
    }

    private data class UploadChunk(
        val samples: FloatArray,
        val sampleRate: Int,
        val speaker: String? = null,
    )

    private fun enqueueUpload(frames: List<StreamingAudioGate.LabeledFrame>, sampleRate: Int) {
        for (frame in frames) {
            if (frame.samples.isEmpty()) continue
            if (uploadQueueDepth.get() >= 1024) {
                uploadDroppedFrames.incrementAndGet()
                continue
            }
            val result = uploadChannel.trySend(UploadChunk(frame.samples, sampleRate, frame.speaker))
            if (result.isSuccess) {
                uploadQueueDepth.incrementAndGet()
            } else {
                uploadDroppedFrames.incrementAndGet()
            }
        }
    }

    private fun resetStreamGate(emitTail: Boolean) {
        synchronized(streamGateLock) { streamGate.reset(emitTail = emitTail) }
    }

    private fun forwardStreamFrame(frame: FloatArray, sampleRate: Int, speakingNow: Boolean) {
        val outputs = synchronized(streamGateLock) {
            streamGate.onFrameLabeled(
                frame = frame,
                sr = sampleRate,
                speakingNow = speakingNow,
            )
        }
        enqueueUpload(outputs, sampleRate)
    }

    private fun startStreamingUploadLoops() {
        if (streamUploadJob?.isActive != true) {
            streamUploadJob = serviceScope.launch(Dispatchers.IO) {
                var lastSentSpeaker: String? = null
                var pendingSpeaker: String? = null
                var pendingCount = 0
                for (chunk in uploadChannel) {
                    uploadQueueDepth.decrementAndGet()
                    if (!isActive) break
                    if (_currentMode.value != AmbientMode.Tactical || !engineAvailable) {
                        lastSentSpeaker = null
                        pendingSpeaker = null
                        pendingCount = 0
                        if (_currentMode.value != AmbientMode.Tactical && audioStreamer.isConnected()) {
                            runCatching { audioStreamer.close() }
                        }
                        continue
                    }
                    if (!audioStreamer.isConnected()) {
                        // 重连后模型需要重新知道当前说话人
                        lastSentSpeaker = null
                        pendingSpeaker = null
                        pendingCount = 0
                    }
                    val speaker = chunk.speaker
                    if (!speaker.isNullOrBlank() && speaker != "unknown") {
                        if (speaker == lastSentSpeaker) {
                            pendingSpeaker = null
                            pendingCount = 0
                        } else {
                            if (speaker == pendingSpeaker) {
                                pendingCount += 1
                            } else {
                                pendingSpeaker = speaker
                                pendingCount = 1
                            }
                            if (pendingCount >= SPEAKER_MARKER_STABLE_FRAMES) {
                                val markerSent = runCatching { audioStreamer.sendSpeakerMarker(speaker) }.getOrDefault(false)
                                if (markerSent) {
                                    Log.i(TAG, "[stream] speaker marker sent speaker=$speaker")
                                    lastSentSpeaker = speaker
                                }
                                pendingSpeaker = null
                                pendingCount = 0
                            }
                        }
                    }
                    val sent = runCatching {
                        audioStreamer.sendPcmNow(chunk.samples, chunk.sampleRate)
                    }.getOrDefault(false)
                    if (sent) {
                        uploadFramesSent.incrementAndGet()
                        uploadBytesSent.addAndGet(chunk.samples.size * 2L)
                    } else {
                        uploadSendFailures.incrementAndGet()
                        val now = System.currentTimeMillis()
                        if (now - lastUploadFailureLogMs >= 5_000L) {
                            lastUploadFailureLogMs = now
                            Log.w(TAG, "ambient stream chunk not sent: ${audioStreamer.lastError()}")
                        }
                    }
                }
            }
        }
        if (streamClassifyJob?.isActive != true) {
            streamClassifyJob = serviceScope.launch(Dispatchers.Default) {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                // 音量忽大忽小时声纹分数会在阈值附近抖动；当前判定落在模糊区（unknown 且带有分数）时，
                // 短时间沿用上一次明确判定（如 user），避免同一句话被切成时而有人标时而无标签。
                var lastConfidentSpeaker: String? = null
                var lastConfidentAtMs = 0L
                while (isActive) {
                    delay(120)
                    if (_currentMode.value != AmbientMode.Tactical ||
                        !engineAvailable ||
                        userPaused ||
                        micConflictBlocked
                    ) {
                        continue
                    }
                    val request = synchronized(streamGateLock) {
                        streamGate.takeClassifyRequest()
                    } ?: continue
                    val embedding = runCatching {
                        if ((streamSpeakerRouter.hasUserVoiceprint() || streamSpeakerRouter.hasKnownVoiceprints()) &&
                            speakerExtractor.isAvailable()
                        ) {
                            speakerExtractor.extract(request.samples, request.sampleRate)
                        } else {
                            null
                        }
                    }.getOrNull()
                    val durationMs = ((request.samples.size * 1_000L) / request.sampleRate.coerceAtLeast(8_000))
                    val nowMs = System.currentTimeMillis()
                    val resolved = runCatching {
                        streamSpeakerRouter.resolve(embedding, durationMs, nowMs)
                    }.getOrDefault(SpeakerDecision("unknown"))
                    val decision = if (
                        resolved.speaker == "unknown" &&
                        resolved.speakerScore != null &&
                        lastConfidentSpeaker != null &&
                        nowMs - lastConfidentAtMs <= SPEAKER_SMOOTH_WINDOW_MS
                    ) {
                        resolved.copy(speaker = lastConfidentSpeaker)
                    } else {
                        if (resolved.speaker != "unknown") {
                            lastConfidentSpeaker = resolved.speaker
                            lastConfidentAtMs = nowMs
                        }
                        resolved
                    }
                    synchronized(streamGateLock) {
                        streamGate.onDecision(decision.speaker, request)
                    }
                    val speaker = decision.speaker
                    val scoreText = decision.speakerScore?.let { String.format(java.util.Locale.US, "%.3f", it) } ?: "-"
                    if (speaker != lastLoggedDecision || nowMs - lastDecisionLogMs >= 1_000L) {
                        lastLoggedDecision = speaker
                        lastDecisionLogMs = nowMs
                        val smoothed = if (decision.speaker != resolved.speaker) " smoothedFrom=${resolved.speaker}" else ""
                        Log.i(TAG, "[stream] speaker decision=$speaker score=$scoreText durationMs=$durationMs$smoothed hasUserVoiceprint=${streamSpeakerRouter.hasUserVoiceprint()} hasKnown=${streamSpeakerRouter.hasKnownVoiceprints()} embedded=${embedding != null}")
                    }
                }
            }
        }
        if (streamStatsJob?.isActive != true) {
            streamStatsJob = serviceScope.launch(Dispatchers.IO) {
                var prevInput = 0L
                var prevOut = 0L
                var prevAudio = 0L
                var prevSilence = 0L
                var prevUndecided = 0L
                var prevClassify = 0L
                var prevUser = 0L
                var prevOther = 0L
                var prevKnown = 0L
                var prevUnknown = 0L
                var prevSent = 0L
                var prevBytes = 0L
                var prevDropped = 0L
                var prevFailures = 0L
                var prevMode = -1
                while (isActive) {
                    delay(10_000)
                    val mode = _currentMode.value
                    if (mode != AmbientMode.Tactical) {
                        if (prevMode == AmbientMode.Tactical.ordinal) {
                            Log.i(TAG, "[stream] stats paused mode=$mode")
                        }
                        prevMode = mode.ordinal
                        continue
                    }
                    val stats = synchronized(streamGateLock) { streamGate.snapshotStats() }
                    val sent = uploadFramesSent.get()
                    val bytes = uploadBytesSent.get()
                    val dropped = uploadDroppedFrames.get()
                    val failures = uploadSendFailures.get()
                    val dInput = stats.inputFrames - prevInput
                    val dOut = stats.outputFrames - prevOut
                    val dAudio = stats.outputAudioFrames - prevAudio
                    val dSilence = stats.outputSilenceFrames - prevSilence
                    val dUndecided = stats.outputUndecidedFrames - prevUndecided
                    val dClassify = stats.classifyRequests - prevClassify
                    val dUser = stats.decisionUser - prevUser
                    val dOther = stats.decisionOther - prevOther
                    val dKnown = stats.decisionKnown - prevKnown
                    val dUnknown = stats.decisionUnknown - prevUnknown
                    val dSent = sent - prevSent
                    val dBytes = bytes - prevBytes
                    val dDropped = dropped - prevDropped
                    val dFailures = failures - prevFailures
                    if (dInput > 0 || dOut > 0 || dSent > 0 || dDropped > 0 || dFailures > 0 || mode.ordinal != prevMode) {
                        Log.i(
                            TAG,
                            "[stream] 10s mode=tactical connected=${audioStreamer.isConnected()} " +
                                "inFrames=$dInput outFrames=$dOut outAudio=$dAudio outSilence=$dSilence outUndecided=$dUndecided " +
                                "classifyReq=$dClassify dec(user=$dUser other=$dOther known=$dKnown unknown=$dUnknown) " +
                                "lastDecision=${stats.lastDecision} latencyMs=${stats.lastDecisionLatencyMs} maxLatencyMs=${stats.maxDecisionLatencyMs} " +
                                "sentFrames=$dSent sentBytes=$dBytes dropFrames=$dDropped sendFailures=$dFailures " +
                                "queueEmpty=${uploadChannel.isEmpty}",
                        )
                    }
                    prevInput = stats.inputFrames
                    prevOut = stats.outputFrames
                    prevAudio = stats.outputAudioFrames
                    prevSilence = stats.outputSilenceFrames
                    prevUndecided = stats.outputUndecidedFrames
                    prevClassify = stats.classifyRequests
                    prevUser = stats.decisionUser
                    prevOther = stats.decisionOther
                    prevKnown = stats.decisionKnown
                    prevUnknown = stats.decisionUnknown
                    prevSent = sent
                    prevBytes = bytes
                    prevDropped = dropped
                    prevFailures = failures
                    prevMode = mode.ordinal
                }
            }
        }
    }

    private fun startInferenceLoop() {
        if (inferenceJob?.isActive == true) return
        inferenceJob = serviceScope.launch(Dispatchers.Default) {
            if (modelManager.hasBundledModels() &&
                (!modelManager.isSpeakerModelReady() || !modelManager.isAsrModelReady())
            ) {
                modelManager.ensureBundledModelsReady()
            }
            // 在降级为后台线程前预热 Zipformer，避免首句加载 161MB 模型超过 5s 超时门槛
            (transcriber as? SherpaZipformerTranscriber)?.warmup()
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            for (seg in segmentChannel) {
                if (!isActive) break
                if (!transcriber.isAvailable()) {
                    if (healthMonitor.state.value == AmbientRuntimeState.Running) {
                        healthMonitor.setState(AmbientRuntimeState.ModelMissing)
                    }
                    continue
                }
                if (healthMonitor.state.value == AmbientRuntimeState.Degraded) {
                    continue
                }
                acquireShortWakeLock()
                try {
                    val result = withTimeoutOrNull(INFERENCE_TIMEOUT_MS) {
                        val emb = if ((speakerRouter.hasUserVoiceprint() || speakerRouter.hasKnownVoiceprints()) &&
                            speakerExtractor.isAvailable()
                        ) {
                            speakerExtractor.extract(seg.samples, seg.sampleRate)
                        } else null
                        val who = speakerRouter.resolve(emb, seg.durationMs, seg.endedAtMs)
                        val asr = transcriber.transcribe(seg.samples, seg.sampleRate)
                        Triple(asr, who, emb)
                    }
                    if (result == null) {
                        Log.w(TAG, "[wake] inference timed out for seg dur=${seg.durationMs}ms")
                        healthMonitor.recordInferenceTimeout()
                        continue
                    }
                    val (asr, who, emb) = result
                    if (asr == null || asr.text.isBlank()) {
                        Log.d(TAG, "[wake] empty ASR for seg dur=${seg.durationMs}ms speaker=${who.speaker}")
                    }
                    val useful = asr != null && asr.text.isNotBlank() && !AmbientSpeechPolicy.isNoise(asr.text)
                    powerGovernor.recordSegmentOutcome(seg.durationMs, useful, seg.endedAtMs)
                    if (who.speaker == "other" && emb != null && useful && seg.durationMs >= 1_500L) {
                        runCatching {
                            voiceprintStore.upsertPending(
                                clusterLabel = who.speakerLabel ?: "A",
                                embedding = emb,
                                samplePcm = seg.samples,
                                sampleRate = seg.sampleRate,
                                sampleText = asr?.text.orEmpty(),
                                nowMs = seg.endedAtMs,
                            )
                        }
                    }
                    val currentMode = _currentMode.value
                    if (currentMode != AmbientMode.Tactical && audioStreamer.isConnected()) {
                        runCatching { audioStreamer.close() }
                    }
                    if (asr != null && asr.text.isNotBlank()) {
                        val liveConfig = WalnutAppLinkStore.loadConfig(applicationContext)
                        var consumedByWakeOverlay = false
                        if (liveConfig.isWakeWordActive) {
                            val userSim = speakerRouter.scoreAgainstUser(emb)
                            val wakeMatch = WakeWordMatcher.match(asr.text, liveConfig.wakeWordPhrase)
                            // 唤醒与追问均只认主用户声纹：明确旁人（other/known）或相似度 < 0.32 一律拦截；
                            // 本人短句（< 1.2s）因提取器可能拿不到有效向量，仅在 userSim == null 时放行。
                            val speakerAllowed = when {
                                !liveConfig.wakeWordRequireVoiceprint -> true
                                !speakerRouter.hasUserVoiceprint() -> true
                                who.speaker == "known" || who.speaker == "other" -> false
                                who.speaker == "user" -> true
                                userSim != null -> userSim >= 0.32f
                                else -> seg.durationMs < 1_200L
                            }
                            val walnutInForeground = ai.walnut.app.phone.AppVisibility.visible
                            Log.i(
                                TAG,
                                "[wake] seg dur=${seg.durationMs}ms text=\"${asr.text}\" phrase=\"${liveConfig.wakeWordPhrase}\" " +
                                    "matched=${wakeMatch.matched} trailing=\"${wakeMatch.trailingCommand}\" " +
                                    "speaker=${who.speaker} score=${who.speakerScore} userSim=$userSim allowed=$speakerAllowed " +
                                    "walnutFg=$walnutInForeground overlayListening=${WalnutWakeOverlayController.isListeningForFollowup()}",
                            )
                            if (wakeMatch.matched && speakerAllowed && !walnutInForeground) {
                                WalnutWakeOverlayController.showFromWakeWord(
                                    context = applicationContext,
                                    wakePhrase = liveConfig.wakeWordPhrase,
                                    trailingCommand = wakeMatch.trailingCommand,
                                )
                                consumedByWakeOverlay = true
                            } else if (WalnutWakeOverlayController.isListeningForFollowup() && speakerAllowed) {
                                // 浮层处于「我在听…」追问窗口内：仅本人声纹通过且非噪声时自动发给 AI，过滤旁人说话
                                if (useful) {
                                    Log.i(TAG, "[wake] followup auto-send text=\"${asr.text}\" userSim=$userSim")
                                    WalnutWakeOverlayController.onSpokenCommand(applicationContext, asr.text)
                                    consumedByWakeOverlay = true
                                }
                            }
                        }
                        // 仅在「听你所听」实际开启时才把环境语音转发给引擎；纯语音唤醒模式下不外发非唤醒语段。
                        if (!consumedByWakeOverlay && liveConfig.ambientListeningEnabled) {
                            if (currentMode == AmbientMode.Tactical && who.speaker == "user") {
                                if (useful) {
                                    // 本人声音已随音频流上传；同时把本地转写文字交给社交前台当上下文
                                    WalnutEventForwarder.pushSelfSpeech(
                                        text = asr.text,
                                        startedMs = seg.endedAtMs - seg.durationMs,
                                        endedMs = seg.endedAtMs,
                                        durationMs = seg.durationMs,
                                        confidence = asr.confidence,
                                    )
                                }
                            } else {
                                WalnutEventForwarder.pushAmbientSpeech(
                                    text = asr.text,
                                    timestampMs = seg.endedAtMs,
                                    durationMs = seg.durationMs,
                                    confidence = asr.confidence,
                                    speaker = who.speaker,
                                    speakerLabel = who.speakerLabel,
                                    speakerNote = who.speakerNote,
                                    speakerScore = who.speakerScore,
                                    source = "phone_mic",
                                )
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Inference step failed: ${t.message}")
                    healthMonitor.recordInferenceTimeout()
                } finally {
                    releaseWakeLock()
                }
            }
        }
    }

    private fun startEngineProbeLoop() {
        if (probeJob?.isActive == true) return
        probeJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val ok = probeEngineHealth()
                val recovered = healthMonitor.recordEngineProbe(ok)
                engineAvailable = healthMonitor.state.value != AmbientRuntimeState.WaitingEngine
                if (recovered) {
                    WalnutEventForwarder.syncAmbientMode(_currentMode.value)
                    WalnutEventForwarder.flushAmbientOutbox()
                }
                if (modelManager.shouldUnloadHeavyModels()) {
                    transcriber.unload()
                    speakerExtractor.unload()
                }
                delay(ENGINE_PROBE_INTERVAL_MS)
            }
        }
    }

    private fun readPowerSignals(): AmbientPowerGovernor.Signals {
        val now = System.currentTimeMillis()
        val cached = cachedPowerSignals
        if (cached != null && (now - lastPowerSignalPollMs) in 0 until POWER_SIGNAL_POLL_MS) {
            return cached
        }
        val batteryIntent = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = ((level * 100) / scale).coerceIn(0, 100)
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute
        val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        return AmbientPowerGovernor.Signals(
            batteryPercent = pct,
            isCharging = charging,
            minuteOfDay = minuteOfDay,
            isMusicActive = musicActive,
        ).also {
            cachedPowerSignals = it
            lastPowerSignalPollMs = now
        }
    }

    private fun probeEngineHealth(): Boolean {
        val url = WalnutEventForwarder.resolveEngineEndpoint("/api/ambient/status")
        val token = WalnutRuntimeController.apiToken()
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 2000
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun startBackgroundCueSseLoop() {
        if (sseJob?.isActive == true) return
        sseJob = serviceScope.launch(Dispatchers.IO) {
            val sseUrl = WalnutEventForwarder.resolveEngineEndpoint("/api/events")
            while (isActive) {
                var conn: HttpURLConnection? = null
                try {
                    val token = WalnutRuntimeController.apiToken()
                    conn = (URL(sseUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 3_000
                        readTimeout = 0
                        setRequestProperty("Accept", "text/event-stream")
                        if (token.isNotEmpty()) {
                            setRequestProperty("Authorization", "Bearer $token")
                        }
                    }
                    if (conn.responseCode !in 200..299) {
                        delay(4_000)
                        continue
                    }
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        var eventName = ""
                        val dataBuf = StringBuilder()
                        while (isActive) {
                            val line = reader.readLine() ?: break
                            when {
                                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                                line.startsWith("data:") -> {
                                    if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                    dataBuf.append(line.removePrefix("data:").trim())
                                }
                                line.isEmpty() -> {
                                    if (eventName == "ambient.cue" && dataBuf.isNotEmpty()) {
                                        handleBackgroundCueJson(dataBuf.toString())
                                    }
                                    eventName = ""
                                    dataBuf.setLength(0)
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // 断线静默重连
                } finally {
                    runCatching { conn?.disconnect() }
                }
                delay(4_000)
            }
        }
    }

    private fun handleBackgroundCueJson(raw: String) {
        val cue = ProactiveCueFeedback.parseCue(raw) ?: return
        // 引擎按用户对主动提醒的采纳/忽略/嫌烦算出「该闭嘴」时，只留聊天气泡，不弹系统通知
        if (!cue.notify) return
        postCueNotification(cue)
    }

    private fun cueFeedbackIntent(cueId: String, outcome: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, WalnutAmbientAudioService::class.java)
                .setAction(ACTION_CUE_FEEDBACK)
                .putExtra(EXTRA_CUE_ID, cueId)
                .putExtra(EXTRA_CUE_OUTCOME, outcome),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun sendCueFeedback(cueId: String, outcome: String) {
        val body = ProactiveCueFeedback.buildFeedbackJson(cueId, outcome) ?: return
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                WalnutEventForwarder.postJson(
                    WalnutEventForwarder.resolveEngineEndpoint(ProactiveCueFeedback.FEEDBACK_PATH),
                    body,
                )
            }
        }
    }

    private fun postCueNotification(cue: ProactiveCueFeedback.Cue) {
        if (WalnutNotifications.checkDelivery(this) != DeliveryDecision.Allowed) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val openPi = PendingIntent.getActivity(
            this,
            CUE_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, WalnutNotifications.CHANNEL_ATTENTION)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(cue.headline)
            .setContentText(cue.detail)
            .setStyle(Notification.BigTextStyle().bigText(cue.detail))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
        if (ProactiveCueFeedback.supportsFeedback(cue)) {
            builder
                .setDeleteIntent(cueFeedbackIntent(cue.id, ProactiveCueFeedback.OUTCOME_IGNORED, CUE_NOTIFICATION_ID + 1))
                .addAction(
                    Notification.Action.Builder(
                        null,
                        "有用",
                        cueFeedbackIntent(cue.id, ProactiveCueFeedback.OUTCOME_ADOPTED, CUE_NOTIFICATION_ID + 2),
                    ).build(),
                )
                .addAction(
                    Notification.Action.Builder(
                        null,
                        "别烦我",
                        cueFeedbackIntent(cue.id, ProactiveCueFeedback.OUTCOME_ANNOYED, CUE_NOTIFICATION_ID + 3),
                    ).build(),
                )
        }
        runCatching { nm.notify(CUE_NOTIFICATION_ID, builder.build()) }
    }

    private fun postTapToResumeNotification() {
        if (WalnutNotifications.checkDelivery(this) != DeliveryDecision.Allowed) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val openPi = PendingIntent.getActivity(
            this,
            RESUME_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(this, WalnutNotifications.CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("旁听已暂停，点一下恢复")
            .setContentText("系统回收了后台麦克风权限，打开 Walnut 即可恢复收音。")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(RESUME_NOTIFICATION_ID, notif) }
    }

    private fun buildForegroundNotification(): Notification {
        val st = _runtimeState.value
        val modeLabel = if (_currentMode.value == AmbientMode.Tactical) "主动响应" else "被动监听"
        val title = "${st.labelZh} · $modeLabel"
        val text = if (userPaused) {
            "已手动暂停，点击恢复"
        } else if (_currentMode.value == AmbientMode.Tactical) {
            "主动响应中：手机周围的声音会实时上传云端"
        } else {
            "仅本地处理人声，不上传原始音频"
        }

        val openPi = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pausePi = PendingIntent.getService(
            this,
            101,
            Intent(this, WalnutAmbientAudioService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, WalnutNotifications.CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (userPaused) "恢复" else "暂停",
                    pausePi,
                ).build(),
            )
            .build()
    }

    private fun updateForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildForegroundNotification()) }
    }

    private fun acquireShortWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (!wl.isHeld) wl.acquire(INFERENCE_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (wl.isHeld) wl.release()
        }
    }
}
