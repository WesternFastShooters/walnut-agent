package ai.pieto.app.phone

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight live preview frame store feeding Pieto's embedded `PhoneLiveBubbleCard` via
 * `PhoneBridgeServer` (`GET /frame` + `frameSeq` in `/state`).
 *
 * Protected / password / FLAG_SECURE pages are always replaced by a dark redacted placeholder
 * so sensitive pixels never reach the preview card.
 */
class PietoPreviewTap {
    companion object {
        val shared = PietoPreviewTap()
        private const val MAX_PREVIEW_SIDE = 640
        private const val PREVIEW_JPEG_QUALITY = 72
    }

    private val seq = AtomicLong(0L)

    @Volatile
    private var latestBytes: ByteArray? = null

    fun currentSeq(): Long = seq.get()

    fun latestFrame(): Pair<Long, ByteArray>? {
        val bytes = latestBytes ?: return null
        val s = seq.get()
        return if (s > 0L) s to bytes else null
    }

    fun publishJpeg(jpegBytes: ByteArray): Long {
        if (jpegBytes.isEmpty()) return seq.get()
        latestBytes = jpegBytes
        return seq.incrementAndGet()
    }

    fun publishBitmap(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return seq.get()
        val factor = minOf(1f, MAX_PREVIEW_SIDE.toFloat() / max(bitmap.width, bitmap.height))
        val targetW = (bitmap.width * factor).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * factor).roundToInt().coerceAtLeast(1)
        val scaled = if (factor < 1f) Bitmap.createScaledBitmap(bitmap, targetW, targetH, true) else bitmap
        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)
            publishJpeg(out.toByteArray())
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun publishProtectedPlaceholder(message: String = "受保护页面（已隐私遮罩）"): Long {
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
            publishJpeg(out.toByteArray())
        } finally {
            bmp.recycle()
        }
    }
}
