package ai.walnut.app.settings

import org.json.JSONObject

/**
 * 主动提醒（ambient.cue）的「要不要弹通知」与「采纳 / 忽略 / 嫌烦」反馈协议（纯逻辑，便于 JVM 单测）。
 *
 * - 引擎按用户历史反馈算出主动开口策略，在 cue 上带 `notify=false` 时手机只落聊天气泡、不弹系统通知；
 * - 通知上的「有用」「别烦我」按钮与划掉通知（deleteIntent）分别回传 adopted / annoyed / ignored，
 *   经 POST /api/proactive/feedback 接入 RSI 信号，让夜间整理与主动触发策略收敛。
 */
object ProactiveCueFeedback {
    const val FEEDBACK_PATH = "/api/proactive/feedback"
    const val OUTCOME_ADOPTED = "adopted"
    const val OUTCOME_IGNORED = "ignored"
    const val OUTCOME_ANNOYED = "annoyed"
    private val OUTCOMES = setOf(OUTCOME_ADOPTED, OUTCOME_IGNORED, OUTCOME_ANNOYED)

    data class Cue(
        val id: String,
        val headline: String,
        val detail: String,
        val notify: Boolean,
        val notifyReason: String,
    )

    /** 解析 SSE `ambient.cue` 数据；兼容 `{cue:{...}}` 包裹与直出两种格式。缺 notify 字段时按旧引擎默认弹出。 */
    fun parseCue(raw: String): Cue? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val cue = obj.optJSONObject("cue") ?: obj
        val headline = cue.optString("headline", "").trim()
        val detail = cue.optString("detail", "").trim()
        if (headline.isEmpty() && detail.isEmpty()) return null
        return Cue(
            id = cue.optString("id", "").trim(),
            headline = headline.ifEmpty { detail.take(36) },
            detail = detail.ifEmpty { headline },
            notify = if (cue.has("notify")) cue.optBoolean("notify", true) else true,
            notifyReason = cue.optString("notifyReason", "").trim(),
        )
    }

    /** 只有带 id 的 cue 才挂反馈按钮（旧引擎没有 id，无法结算）。 */
    fun supportsFeedback(cue: Cue): Boolean = cue.id.isNotEmpty()

    fun normalizeOutcome(raw: String?): String? {
        val v = raw?.trim()?.lowercase() ?: return null
        return if (v in OUTCOMES) v else null
    }

    fun buildFeedbackJson(cueId: String, outcome: String): String? {
        val id = cueId.trim()
        val normalized = normalizeOutcome(outcome) ?: return null
        if (id.isEmpty()) return null
        return JSONObject().put("cueId", id).put("outcome", normalized).put("source", "notification").toString()
    }
}
