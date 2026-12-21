package ai.walnut.app.ambient

import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** 声纹试听播放状态（支持进度条、时长展示、暂停恢复与拖拽定位）。 */
data class VoiceprintPlaybackState(
    val activeId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
) {
    val progress: Float
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** 轻量本地声纹试听播放器（用于播放 3~5 秒 WAV 片段，支持播放进度、暂停与拖动）。 */
class VoiceprintAudioPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _playingId = MutableStateFlow<String?>(null)
    val playingId: StateFlow<String?> = _playingId.asStateFlow()

    private val _playbackState = MutableStateFlow(VoiceprintPlaybackState())
    val playbackState: StateFlow<VoiceprintPlaybackState> = _playbackState.asStateFlow()

    private var player: MediaPlayer? = null
    private var progressJob: Job? = null

    fun toggle(id: String, wavFile: File): Boolean {
        if (_playbackState.value.activeId == id) {
            stop()
            return false
        }
        stop()
        if (!wavFile.isFile || wavFile.length() <= 44) return false
        return runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(wavFile.absolutePath)
                setOnCompletionListener {
                    stop()
                }
                setOnErrorListener { _, _, _ ->
                    stop()
                    true
                }
                prepare()
                start()
            }
            val totalMs = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
            player = mp
            _playingId.value = id
            _playbackState.value = VoiceprintPlaybackState(
                activeId = id,
                isPlaying = true,
                positionMs = 0,
                durationMs = totalMs,
            )
            startProgressLoop()
            true
        }.onFailure {
            stop()
        }.getOrDefault(false)
    }

    fun togglePlayPause() {
        val mp = player ?: return
        val current = _playbackState.value
        if (current.activeId == null) return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                progressJob?.cancel()
                progressJob = null
                val pos = runCatching { mp.currentPosition }.getOrDefault(current.positionMs)
                _playbackState.value = current.copy(
                    isPlaying = false,
                    positionMs = pos.coerceIn(0, current.durationMs.coerceAtLeast(pos)),
                )
            } else {
                mp.start()
                _playbackState.value = current.copy(isPlaying = true)
                startProgressLoop()
            }
        }.onFailure {
            stop()
        }
    }

    fun seekTo(positionMs: Int) {
        val mp = player ?: return
        val current = _playbackState.value
        if (current.activeId == null) return
        val clamped = positionMs.coerceIn(0, current.durationMs.coerceAtLeast(0))
        runCatching {
            mp.seekTo(clamped)
            _playbackState.value = current.copy(positionMs = clamped)
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                val mp = player ?: break
                val current = _playbackState.value
                if (!current.isPlaying) break
                val pos = runCatching { mp.currentPosition }.getOrNull() ?: break
                val dur = runCatching { mp.duration }.getOrNull()?.coerceAtLeast(current.durationMs)
                    ?: current.durationMs
                _playbackState.value = current.copy(
                    positionMs = pos.coerceIn(0, dur.coerceAtLeast(pos)),
                    durationMs = dur,
                )
                delay(50L)
            }
        }
    }

    fun stop() {
        progressJob?.cancel()
        progressJob = null
        runCatching {
            player?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        player = null
        _playingId.value = null
        _playbackState.value = VoiceprintPlaybackState()
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
