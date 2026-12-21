package ai.walnut.app.settings

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 「听你所听」工作模式：与机内引擎 `POST /api/ambient/config` 契约一致。
 * - Passive：日常旁听（低打扰，攒批静默汇总）
 * - Tactical：高敏军师（面试/谈判/吵架，对方发难自动提词）
 */
enum class AmbientMode(val wireValue: String) {
    Passive("passive"),
    Tactical("tactical"),
    Off("off");

    fun toggled(): AmbientMode = when (this) {
        Passive -> Tactical
        else -> Passive
    }

    companion object {
        fun parse(raw: String?): AmbientMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "tactical" -> Tactical
            "off" -> Off
            else -> Passive
        }
    }
}

/** 云端音频上传授权（与引擎 consents 表、/api/consents 契约一致）。 */
object AmbientConsentPolicy {
    const val KEY_QWEN_AUDIO_UPLOAD = "qwen_audio_upload"
    const val CURRENT_VERSION = 1

    const val CONSENT_TEXT_ZH =
        "开启「主动响应」后，手机周围的声音会实时发送到阿里云（通义千问），用来生成提醒。\n" +
            "「被动监听」只在手机本地转写，不上传声音。\n" +
            "你可以随时切换到关闭或被动监听。"
}

/**
 * 纯 JVM 可测的环境语音过滤、短窗去重与事件契约构造器。
 * 规则与引擎侧 `walnut-agent-engine/src/plugins/event-hub.mjs` 保持对齐。
 */
object AmbientSpeechPolicy {
    private val FILLER_REGEX = Regex("^[\\s，。！？,.!?嗯啊哦额呃哈呵嘶哼]+$")
    private val PUNCT_REGEX = Regex("[\\s，。！？,.!?、；;：:\"\"''()（）]")

    fun isNoise(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return true
        if (FILLER_REGEX.matches(clean)) return true
        val effective = PUNCT_REGEX.replace(clean, "")
        return effective.length < 2
    }

    fun currentSessionId(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HH", Locale.US)
        return "ambient-${fmt.format(Date(nowMs))}"
    }

    /**
     * 构造符合 `POST /api/events/ingest` 的 `ambient_speech` 事件 JSON；
     * 若属于空文本或纯噪声，返回 null 表示直接丢弃。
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
    ): JSONObject? {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return null
        if (isNoise(cleanText)) return null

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
    }

    /** 构造本人本地转写事件 self_speech（只作为文本上下文插入社交会话，不上传音频）。 */
    fun buildSelfSpeechPayload(
        text: String,
        startedMs: Long,
        endedMs: Long,
        durationMs: Long = (endedMs - startedMs).coerceAtLeast(0L),
        confidence: Float? = null,
        clientEventId: String? = null,
        sessionId: String = currentSessionId(endedMs),
    ): JSONObject? {
        val cleanText = text.trim()
        if (cleanText.isEmpty() || isNoise(cleanText)) return null
        return JSONObject()
            .put("kind", "self_speech")
            .put("text", cleanText)
            .put("timestampMs", endedMs)
            .put("startedMs", startedMs)
            .put("endedMs", endedMs)
            .put("durationMs", durationMs.coerceAtLeast(0L))
            .put("clientEventId", clientEventId?.trim()?.ifEmpty { null } ?: "self-${endedMs}-${UUID.randomUUID().toString().take(8)}")
            .apply {
                if (confidence != null && confidence.isFinite() && confidence >= 0f) {
                    put("confidence", confidence.toDouble())
                }
                if (sessionId.isNotBlank()) put("sessionId", sessionId.trim())
            }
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
