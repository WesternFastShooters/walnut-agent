package ai.walnut.app.ambient

import android.util.Log

import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.ui.theme.LocalWalnutColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class VoiceEnrollTip {
    Idle,
    Recording,
    Retry,
    Next,
    MergeFailed,
}

/**
 * 声纹注册弹窗（支持录入「本人」或「指定熟人」）：
 * 引导依次朗读 3 句短话（每句约 3.6 秒），本地提取声纹取平均并保存最清晰的 1 段 WAV 试听样本，仅存本机。
 */
@Composable
fun VoiceEnrollmentDialog(
    modelManager: AmbientModelManager,
    targetPersonName: String? = null,
    customPrompts: List<String>? = null,
    onResult: ((embedding: FloatArray, samplePcm: FloatArray?) -> Unit)? = null,
    onCompleted: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val scope = rememberCoroutineScope()
    val extractor = remember(modelManager) { SherpaSpeakerExtractor(modelManager) }
    val prompts = customPrompts?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: s.voiceEnrollPrompts

    var stepIndex by remember { mutableIntStateOf(0) }
    var isRecording by remember { mutableStateOf(false) }
    var level by remember { mutableFloatStateOf(0f) }
    var tipState by remember { mutableStateOf(VoiceEnrollTip.Idle) }
    val collected = remember { mutableStateListOf<FloatArray>() }
    var bestSamplePcm by remember { mutableStateOf<FloatArray?>(null) }
    var bestSampleRms by remember { mutableFloatStateOf(0f) }

    val statusTip = when (tipState) {
        VoiceEnrollTip.Idle -> s.voiceEnrollTipIdle
        VoiceEnrollTip.Recording -> s.voiceEnrollTipRecording
        VoiceEnrollTip.Retry -> s.voiceEnrollTipRetry
        VoiceEnrollTip.Next -> s.voiceEnrollTipNext
        VoiceEnrollTip.MergeFailed -> s.voiceEnrollTipMergeFailed
    }

    DisposableEffect(extractor) {
        onDispose { extractor.unload() }
    }

    Dialog(onDismissRequest = { if (!isRecording) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(c.surfaceElevated)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = s.voiceEnrollTitle(stepIndex + 1, prompts.size),
                color = c.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (!targetPersonName.isNullOrBlank()) {
                    s.voiceprintEnrollPersonSubtitle(targetPersonName)
                } else {
                    s.voiceEnrollSubtitle
                },
                color = c.textSecondary,
                fontSize = 13.sp,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.background)
                    .padding(14.dp),
            ) {
                Text(
                    text = s.voiceEnrollQuote(prompts[stepIndex]),
                    color = c.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 22.sp,
                )
            }

            LinearProgressIndicator(
                progress = { if (isRecording) level.coerceIn(0.05f, 1f) else (collected.size.toFloat() / prompts.size) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = c.accent.primary,
                trackColor = c.background,
            )

            Text(
                text = statusTip,
                color = c.textSecondary,
                fontSize = 12.sp,
            )

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = !isRecording,
                    onClick = onDismiss,
                ) {
                    Text(s.voiceEnrollSkip, color = c.textSecondary)
                }

                Button(
                    enabled = !isRecording,
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent.primary),
                    onClick = {
                        isRecording = true
                        tipState = VoiceEnrollTip.Recording
                        scope.launch {
                            val sample = withContext(Dispatchers.IO) {
                                recordAndExtractOneSample(
                                    extractor = extractor,
                                    durationMs = 3_600L,
                                    onLevel = { rms -> level = (rms * 8f).coerceIn(0f, 1f) },
                                )
                            }
                            isRecording = false
                            level = 0f
                            if (sample == null) {
                                tipState = VoiceEnrollTip.Retry
                            } else {
                                val prevAvg = SpeakerRouter.averageEmbeddings(collected)
                                val sampleSim = if (prevAvg != null && prevAvg.size == sample.embedding.size) {
                                    SpeakerRouter.cosineSimilarity(prevAvg, sample.embedding)
                                } else null
                                Log.i("WalnutVoiceprint", "[enroll] sample=${collected.size + 1}/${prompts.size} peakRms=${"%.4f".format(sample.peakRms)} simToAvg=${sampleSim?.let { "%.3f".format(it) } ?: "-"}")
                                collected.add(sample.embedding)
                                if (sample.peakRms >= bestSampleRms || bestSamplePcm == null) {
                                    bestSampleRms = sample.peakRms
                                    bestSamplePcm = sample.pcm
                                }
                                if (stepIndex + 1 < prompts.size) {
                                    stepIndex += 1
                                    tipState = VoiceEnrollTip.Next
                                } else {
                                    val avg = SpeakerRouter.averageEmbeddings(collected)
                                    if (avg != null) {
                                        if (onResult != null) {
                                            withContext(Dispatchers.IO) {
                                                onResult(avg, bestSamplePcm)
                                            }
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                modelManager.voiceprintStore.saveUserVoiceprint(
                                                    embedding = avg,
                                                    samplePcm = bestSamplePcm,
                                                    sampleRate = 16_000,
                                                )
                                            }
                                        }
                                        onCompleted()
                                    } else {
                                        collected.clear()
                                        bestSamplePcm = null
                                        bestSampleRms = 0f
                                        stepIndex = 0
                                        tipState = VoiceEnrollTip.MergeFailed
                                    }
                                }
                            }
                        }
                    },
                ) {
                    Text(if (isRecording) s.voiceEnrollRecordingBtn else s.voiceEnrollStartBtn)
                }
            }
        }
    }
}

private data class RecordedVoiceSample(
    val embedding: FloatArray,
    val pcm: FloatArray,
    val peakRms: Float,
)

private fun recordAndExtractOneSample(
    extractor: SherpaSpeakerExtractor,
    durationMs: Long,
    onLevel: (Float) -> Unit,
): RecordedVoiceSample? {
    val capture = MicAudioCapture(sampleRate = 16_000, frameDurationMs = 30)
    if (!capture.start()) return null
    val targetSamples = ((16_000L * durationMs) / 1_000L).toInt()
    val buf = FloatArray(targetSamples)
    var offset = 0
    var peakRms = 0f
    try {
        while (offset < targetSamples) {
            val frame = capture.readFrame() ?: break
            val rms = MicAudioCapture.computeRms(frame)
            if (rms > peakRms) peakRms = rms
            onLevel(rms)
            val copy = minOf(frame.size, targetSamples - offset)
            System.arraycopy(frame, 0, buf, offset, copy)
            offset += copy
        }
    } finally {
        capture.stop()
    }
    if (offset < 16_000 || peakRms < 0.008f) return null
    val trimmed = if (offset == buf.size) buf else buf.copyOf(offset)
    val emb = extractor.extract(trimmed, 16_000) ?: return null
    return RecordedVoiceSample(embedding = emb, pcm = trimmed, peakRms = peakRms)
}
