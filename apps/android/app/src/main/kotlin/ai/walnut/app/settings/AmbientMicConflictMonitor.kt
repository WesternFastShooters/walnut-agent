package ai.walnut.app.settings

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Monitors external microphone usage (phone calls, VoIP, third-party recorders)
 * so ambient listening yields immediately and resumes once the channel clears.
 */
internal class AmbientMicConflictMonitor(
    context: Context,
    private val ownSessionIdProvider: () -> Int = { -1 },
    private val onConflictChanged: (blocked: Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "AmbientMicConflict"
        private const val POLL_INTERVAL_MS = 2_500L

        /**
         * 判断当前活跃录音会话中是否存在非 Walnut 自身的录音方：
         * - 若当前无活跃录音，返回 false；
         * - 若 Walnut 自身未录音（ownSessionId <= 0），只要存在任意活跃录音即说明外部 App 占用麦克风；
         * - 若 Walnut 正在录音，只要存在 clientAudioSessionId != ownSessionId 的会话即判定冲突。
         */
        internal fun hasOtherActiveRecorder(
            activeSessionIds: Collection<Int>,
            ownSessionId: Int,
        ): Boolean {
            if (activeSessionIds.isEmpty()) return false
            if (ownSessionId <= 0) return true
            return activeSessionIds.any { it != ownSessionId }
        }
    }

    private val appContext = context.applicationContext ?: context
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false

    @Volatile
    private var lastBlocked = false

    @Volatile
    private var otherRecorderActive = false

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val activeIds = configs.orEmpty().map { it.clientAudioSessionId }
            otherRecorderActive = hasOtherActiveRecorder(activeIds, ownSessionIdProvider())
            evaluateState()
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            evaluateState()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun isMicBusy(): Boolean {
        val am = audioManager ?: return false
        val inCallMode = am.mode == AudioManager.MODE_IN_CALL ||
            am.mode == AudioManager.MODE_IN_COMMUNICATION ||
            am.mode == AudioManager.MODE_RINGTONE
        if (inCallMode) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val activeIds = runCatching {
                am.activeRecordingConfigurations.map { it.clientAudioSessionId }
            }.getOrNull()
            if (activeIds != null) {
                otherRecorderActive = hasOtherActiveRecorder(activeIds, ownSessionIdProvider())
            }
        }
        return otherRecorderActive
    }

    fun start() {
        if (started) return
        started = true
        val am = audioManager
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { am.registerAudioRecordingCallback(recordingCallback, mainHandler) }
                .onFailure { Log.w(TAG, "registerAudioRecordingCallback failed: ${it.message}") }
        }
        evaluateState()
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    fun stop() {
        if (!started) return
        started = false
        mainHandler.removeCallbacks(pollRunnable)
        val am = audioManager
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { am.unregisterAudioRecordingCallback(recordingCallback) }
        }
        otherRecorderActive = false
        lastBlocked = false
    }

    private fun evaluateState() {
        val blocked = isMicBusy()
        if (blocked != lastBlocked) {
            lastBlocked = blocked
            mainHandler.post { onConflictChanged(blocked) }
        }
    }
}
