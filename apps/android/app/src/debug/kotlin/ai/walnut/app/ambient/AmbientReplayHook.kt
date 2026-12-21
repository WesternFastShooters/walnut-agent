package ai.walnut.app.ambient

import ai.walnut.app.settings.WalnutEventForwarder
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Debug-only 回放广播接收器挂钩：仅编入 debug 构建，release 构建使用同名空实现。
 */
object AmbientReplayHook {
    private const val TAG = "AmbientReplayHook"

    fun register(
        context: Context,
        scope: CoroutineScope,
        onSegment: (UtteranceSegment) -> Unit,
    ): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != AmbientReplayInjector.ACTION_REPLAY) return
                val directText = intent.getStringExtra(AmbientReplayInjector.EXTRA_TEXT)?.trim()
                val speaker = intent.getStringExtra(AmbientReplayInjector.EXTRA_SPEAKER) ?: "other"
                val speakerLabel = intent.getStringExtra(AmbientReplayInjector.EXTRA_SPEAKER_LABEL)
                if (!directText.isNullOrEmpty()) {
                    WalnutEventForwarder.pushAmbientSpeech(
                        text = directText,
                        speaker = speaker,
                        speakerLabel = speakerLabel,
                        source = "debug_replay",
                    )
                    return
                }
                val wavPath = intent.getStringExtra(AmbientReplayInjector.EXTRA_WAV_PATH)?.trim() ?: return
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        val wav = AmbientReplayInjector.readWavPcm16(File(wavPath))
                        val src = AmbientReplayInjector.asFrameSource(wav)
                        val replayVad = EnergyVadSegmenter()
                        src.start()
                        while (true) {
                            val frame = src.readFrame() ?: break
                            for (seg in replayVad.acceptFrame(frame, src.sampleRate)) {
                                onSegment(seg)
                            }
                        }
                        for (seg in replayVad.flush(src.sampleRate)) {
                            onSegment(seg)
                        }
                        src.stop()
                    }.onFailure { t ->
                        Log.w(TAG, "Replay failed for $wavPath: ${t.message}")
                    }
                }
            }
        }
        val filter = IntentFilter(AmbientReplayInjector.ACTION_REPLAY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        return AutoCloseable {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
