package ai.pieto.app.settings

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 「听你所听」工作模式：与机内引擎 `POST /api/ambient/config` 契约一致。
 * - Passive：日常旁听（低打扰，攒批静默汇总；用户回车/唤醒词时直通受理 Agent）
 * - Tactical：高敏军师（面试/谈判/吵架，对方发难自动提词）
 */
enum class AmbientMode(val wireValue: String) {
    Passive("passive"),
    Tactical("tactical");

    fun toggled(): AmbientMode = if (this == Passive) Tactical else Passive

    companion object {
        fun parse(raw: String?): AmbientMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "tactical" -> Tactical
            else -> Passive
        }
    }
}

/**
 * 纯 JVM 可测的环境语音过滤、唤醒词识别、短窗去重与事件契约构造器。
 * 规则与引擎侧 `pieto-engine/src/plugins/event-hub.mjs` 保持对齐。
 */
object AmbientSpeechPolicy {
    val DEFAULT_WAKE_WORDS: List<String> = listOf("pieto")

    private val FILLER_REGEX = Regex("^[\\s，。！？,.!?嗯啊哦额呃哈呵嘶哼]+$")
    private val PUNCT_REGEX = Regex("[\\s，。！？,.!?、；;：:\"\"''()（）]")

    fun isNoise(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return true
        if (FILLER_REGEX.matches(clean)) return true
        val effective = PUNCT_REGEX.replace(clean, "")
        return effective.length < 2
    }

    fun detectWakeWord(text: String?, wakeWords: List<String> = DEFAULT_WAKE_WORDS): Boolean {
        val lower = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return false
        return wakeWords.any { kw ->
            val clean = kw.trim().lowercase(Locale.ROOT)
            clean.isNotEmpty() && lower.contains(clean)
        }
    }

    fun currentSessionId(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HH", Locale.US)
        return "ambient-${fmt.format(Date(nowMs))}"
    }

    /**
     * 构造符合 `POST /api/events/ingest` 的 `ambient_speech` 事件 JSON；
     * 若属于空文本或纯噪声（且未命中唤醒词），返回 null 表示直接丢弃。
     */
    fun buildPayload(
        text: String,
        timestampMs: Long = System.currentTimeMillis(),
        durationMs: Long = 0L,
        confidence: Float? = null,
        speaker: String = "unknown",
        speakerLabel: String? = null,
        speakerNote: String? = null,
        speakerScore: Float? = null,
        clientEventId: String? = null,
        source: String = "phone_mic",
        sessionId: String = currentSessionId(timestampMs),
        isWakeWord: Boolean = false,
        wakeWords: List<String> = DEFAULT_WAKE_WORDS,
    ): JSONObject? {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return null
        val wake = isWakeWord || detectWakeWord(cleanText, wakeWords)
        if (!wake && isNoise(cleanText)) return null

        val safeSpeaker = when (speaker.trim().lowercase(Locale.ROOT)) {
            "user", "known", "other", "unknown" -> speaker.trim().lowercase(Locale.ROOT)
            else -> "unknown"
        }
        val cleanLabel = when (safeSpeaker) {
            "known" -> speakerLabel?.replace(Regex("[\\r\\n\\[\\]<>]"), " ")?.trim()?.take(32)?.ifEmpty { null }
            "other" -> speakerLabel?.trim()?.uppercase(Locale.ROOT)?.takeIf {
                it.length == 1 && it[0] in 'A'..'Z'
            }
            else -> null
        }
        val cleanNote = if (safeSpeaker == "known") {
            speakerNote?.replace(Regex("[\\r\\n\\[\\]<>]"), " ")?.trim()?.take(64)?.ifEmpty { null }
        } else {
            null
        }
        val safeSource = source.trim().ifEmpty { "phone_mic" }
        val safeClientEventId = clientEventId?.trim()?.ifEmpty { null }
            ?: "amb-${timestampMs}-${UUID.randomUUID().toString().take(8)}"

        return JSONObject()
            .put("kind", "ambient_speech")
            .put("source", safeSource)
            .put("speaker", safeSpeaker)
            .put("clientEventId", safeClientEventId)
            .put("text", cleanText)
            .put("timestampMs", timestampMs)
            .put("durationMs", durationMs.coerceAtLeast(0L))
            .apply {
                if (cleanLabel != null) {
                    put("speakerLabel", cleanLabel)
                }
                if (cleanNote != null) {
                    put("speakerNote", cleanNote)
                }
                if (speakerScore != null && speakerScore.isFinite()) {
                    put("speakerScore", speakerScore.toDouble())
                }
                if (confidence != null && confidence.isFinite() && confidence >= 0f) {
                    put("confidence", confidence.toDouble())
                }
                if (sessionId.isNotBlank()) {
                    put("sessionId", sessionId.trim())
                }
            }
            .put("isWakeWord", wake)
    }
}

/** 端侧短窗去重器：避免同一句转写被识别器连续回调重复上报。 */
class AmbientSpeechDedup(private val windowMs: Long = 2_000L) {
    private val lock = Any()
    private val recent = LinkedHashMap<String, Long>()

    fun shouldAccept(text: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = text.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        synchronized(lock) {
            val cutoff = nowMs - windowMs
            val it = recent.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value < cutoff) it.remove()
            }
            val prev = recent[key]
            if (prev != null && nowMs - prev <= windowMs) {
                return false
            }
            recent[key] = nowMs
            return true
        }
    }

    fun clear() {
        synchronized(lock) { recent.clear() }
    }
}
