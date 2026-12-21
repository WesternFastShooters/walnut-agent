package ai.walnut.app.phone

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight live preview frame store feeding Walnut's full-screen `PhoneLiveScreen` via
 * in-process [liveFrames] StateFlow (Mika-style zero-latency) and `PhoneBridgeServer` (`GET /frame`).
 *
 * Protected / password / FLAG_SECURE pages are always replaced by a dark redacted placeholder
 * so sensitive pixels never reach the preview card.
 */
data class PreviewFrame(
    val taskId: String,
    val seq: Long,
    val jpegBytes: ByteArray,
    val updatedAtMs: Long,
)

class WalnutPreviewTap {
    companion object {
        val shared = WalnutPreviewTap()
        private const val MAX_PREVIEW_SIDE = 640
        private const val PREVIEW_JPEG_QUALITY = 72
        private const val MAX_CACHED_TASKS = 16
    }

    private val seq = AtomicLong(0L)

    @Volatile
    var activeTaskId: String? = null
        private set

    @Volatile
    private var latestBytes: ByteArray? = null

    private val taskFrames = ConcurrentHashMap<String, PreviewFrame>()
    private val _liveFrames = MutableStateFlow<PreviewFrame?>(null)
    val liveFrames: StateFlow<PreviewFrame?> = _liveFrames.asStateFlow()

    fun currentSeq(): Long = seq.get()

    fun beginTask(taskId: String) {
        if (taskId.isBlank()) return
        activeTaskId = taskId
        taskFrames.remove(taskId)
        latestBytes = null
        _liveFrames.value = null
    }

    fun endTask(taskId: String? = null) {
        val current = activeTaskId
        if (taskId == null || current == taskId) {
            activeTaskId = null
        }
    }

    fun clear(taskId: String? = null) {
        if (taskId != null) {
            taskFrames.remove(taskId)
            if (_liveFrames.value?.taskId == taskId) {
                _liveFrames.value = null
            }
            if (activeTaskId == taskId) {
                latestBytes = null
            }
        } else {
            taskFrames.clear()
            latestBytes = null
            activeTaskId = null
            _liveFrames.value = null
        }
    }

    fun latestFrame(): Pair<Long, ByteArray>? {
        val bytes = latestBytes ?: return null
        val s = seq.get()
        return if (s > 0L) s to bytes else null
    }

    fun latestFrameForTask(taskId: String): Pair<Long, ByteArray>? {
        if (taskId.isBlank()) return null
        val entry = taskFrames[taskId] ?: return null
        return entry.seq to entry.jpegBytes
    }

    fun publishJpeg(jpegBytes: ByteArray, taskId: String? = activeTaskId): Long {
        if (jpegBytes.isEmpty()) return seq.get()
        latestBytes = jpegBytes
        val nextSeq = seq.incrementAndGet()
        val targetTaskId = taskId?.takeIf { it.isNotBlank() }
        if (targetTaskId != null) {
            val frame = PreviewFrame(
                taskId = targetTaskId,
                seq = nextSeq,
                jpegBytes = jpegBytes,
                updatedAtMs = System.currentTimeMillis(),
            )
            taskFrames[targetTaskId] = frame
            pruneCacheIfNeeded(targetTaskId)
            _liveFrames.value = frame
        }
        return nextSeq
    }

    fun publishBitmap(bitmap: Bitmap, taskId: String? = activeTaskId): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return seq.get()
        val factor = minOf(1f, MAX_PREVIEW_SIDE.toFloat() / max(bitmap.width, bitmap.height))
        val targetW = (bitmap.width * factor).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * factor).roundToInt().coerceAtLeast(1)
        val scaled = if (factor < 1f) Bitmap.createScaledBitmap(bitmap, targetW, targetH, true) else bitmap
        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)
            publishJpeg(out.toByteArray(), taskId)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun publishProtectedPlaceholder(
        message: String = "受保护页面（已隐私遮罩）",
        taskId: String? = activeTaskId,
    ): Long {
        val w = 360
        val h = 640
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.rgb(20, 22, 28))
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(228, 232, 240)
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(154, 164, 182)
                textSize = 18f
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("🔒 隐私保护已开启", w / 2f, h * 0.46f, titlePaint)
            canvas.drawText(message.take(24), w / 2f, h * 0.53f, subPaint)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            publishJpeg(out.toByteArray(), taskId)
        } finally {
            bmp.recycle()
        }
    }

    private fun pruneCacheIfNeeded(keepTaskId: String) {
        if (taskFrames.size <= MAX_CACHED_TASKS) return
        val victims = taskFrames.entries
            .filter { it.key != keepTaskId && it.key != activeTaskId }
            .sortedBy { it.value.updatedAtMs }
            .take(taskFrames.size - MAX_CACHED_TASKS)
        for (victim in victims) {
            taskFrames.remove(victim.key, victim.value)
        }
    }
}
