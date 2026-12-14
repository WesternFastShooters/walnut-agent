package ai.pieto.app.phone

import org.json.JSONObject

/** Wire screen mode between Android PhoneBridgeServer and pieto-engine PhoneLiveHub. */
enum class ScreenMode(val wireName: String) {
    MAIN("main"),
    VIRTUAL("virtual"),
}

data class PendingConfirmation(
    val promptId: String,
    val taskId: String,
    val action: String,
    val target: String,
    val appName: String,
    val packageName: String,
    val reason: String,
    val allowRound: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("promptId", promptId)
        put("taskId", taskId)
        put("action", action)
        put("target", target)
        put("appName", appName)
        put("packageName", packageName)
        put("reason", reason)
        put("allowRound", allowRound)
        put("createdAt", createdAt)
    }
}

data class PhoneLiveState(
    val taskId: String,
    val status: String,
    val screenMode: ScreenMode = ScreenMode.MAIN,
    val appName: String = "",
    val packageName: String = "",
    val currentAction: String = "",
    val frameSeq: Long = 0,
    val pendingPrompt: PendingConfirmation? = null,
    val handoffReason: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("taskId", taskId)
        put("status", status)
        put("screenMode", screenMode.wireName)
        put("appName", appName)
        put("packageName", packageName)
        put("currentAction", currentAction)
        put("frameSeq", frameSeq)
        put("pendingPrompt", pendingPrompt?.toJson() ?: JSONObject.NULL)
        put("handoffReason", handoffReason ?: JSONObject.NULL)
        put("updatedAt", updatedAt)
    }
}

data class PhoneActionResult(
    val ok: Boolean,
    val text: String,
    val screenId: String = "",
    val appName: String = "",
    val packageName: String = "",
    val frameSeq: Long = 0,
    val screenMode: ScreenMode = ScreenMode.MAIN,
    val pendingPrompt: PendingConfirmation? = null,
    val handoffReason: String? = null,
    val status: String? = null,
    val imageBase64: String? = null,
    val imageMime: String? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("text", text)
        put("screenId", screenId)
        put("appName", appName)
        put("packageName", packageName)
        put("frameSeq", frameSeq)
        put("screenMode", screenMode.wireName)
        if (pendingPrompt != null) put("pendingPrompt", pendingPrompt.toJson())
        if (handoffReason != null) put("handoffReason", handoffReason)
        if (status != null) put("status", status)
        if (!imageBase64.isNullOrEmpty()) {
            put("imageBase64", imageBase64)
            put("imageMime", imageMime ?: "image/jpeg")
        }
        if (error != null) put("error", error)
    }
}
