package ai.walnut.app.settings

import java.util.Locale

/**
 * 主动响应（Tactical）背后的实时语音能力提供方。
 *
 * UI 与模式切换逻辑只依赖 [ProactiveVoiceCapability]，不直接感知豆包 API Key
 * 或端侧模型细节；未来接入端侧主动响应模型时只需在解析层切换/新增实现。
 */
enum class ProactiveVoiceBackendId(val wireValue: String) {
    DoubaoCloud("doubao"),
    OnDevice("on_device");

    companion object {
        fun parse(raw: String?): ProactiveVoiceBackendId = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "on_device", "on-device", "local" -> OnDevice
            else -> DoubaoCloud
        }
    }
}

enum class ProactiveVoiceUnavailableReason(val errorCode: String) {
    MissingCloudApiKey("DOUBAO_KEY_MISSING"),
    OnDeviceModelNotReady("ON_DEVICE_MODEL_NOT_READY"),
}

data class ProactiveVoiceCapability(
    val backend: ProactiveVoiceBackendId,
    val available: Boolean,
    val requiresCloudAudioConsent: Boolean,
    val unavailableReason: ProactiveVoiceUnavailableReason? = null,
)

/**
 * 纯 JVM 可测的主动响应能力解析器：按当前提供方计算可用性、是否需要云端音频授权与不可用原因。
 */
fun resolveProactiveVoiceCapability(
    providerWire: String?,
    cloudApiKeyConfigured: Boolean,
    onDeviceModelReady: Boolean = false,
): ProactiveVoiceCapability {
    return when (ProactiveVoiceBackendId.parse(providerWire)) {
        ProactiveVoiceBackendId.OnDevice -> ProactiveVoiceCapability(
            backend = ProactiveVoiceBackendId.OnDevice,
            available = onDeviceModelReady,
            requiresCloudAudioConsent = false,
            unavailableReason = if (onDeviceModelReady) null else ProactiveVoiceUnavailableReason.OnDeviceModelNotReady,
        )
        ProactiveVoiceBackendId.DoubaoCloud -> ProactiveVoiceCapability(
            backend = ProactiveVoiceBackendId.DoubaoCloud,
            available = cloudApiKeyConfigured,
            requiresCloudAudioConsent = true,
            unavailableReason = if (cloudApiKeyConfigured) null else ProactiveVoiceUnavailableReason.MissingCloudApiKey,
        )
    }
}

/**
 * 聊天页右上角环境监听快捷按钮的状态机：
 * - 主动响应可用：关闭 → 被动监听 → 主动响应 → 关闭（三态）
 * - 主动响应不可用：关闭 ↔ 被动监听（两态，避免卡在被动监听切不回关闭）
 */
fun nextAmbientModeForToggle(
    ambientEnabled: Boolean,
    currentMode: AmbientMode,
    proactiveAvailable: Boolean,
): AmbientMode = when {
    !ambientEnabled -> AmbientMode.Passive
    currentMode == AmbientMode.Passive -> if (proactiveAvailable) AmbientMode.Tactical else AmbientMode.Off
    else -> AmbientMode.Off
}
