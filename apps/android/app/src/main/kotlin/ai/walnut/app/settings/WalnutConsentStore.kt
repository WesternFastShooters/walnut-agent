package ai.walnut.app.settings

import android.content.Context

/**
 * 端侧保存的「听你所听」授权记录（与引擎 consents 表保持一致）。
 * 云端音频上传必须先由用户单独同意；撤回后立即关闭主动响应的音频上行。
 */
object WalnutConsentStore {
    private const val PREFS = "walnut_consent_prefs"
    private const val KEY_GRANTED = "qwen_audio_upload_granted"
    private const val KEY_VERSION = "qwen_audio_upload_version"
    private const val KEY_UPDATED_AT = "qwen_audio_upload_updated_at"

    fun hasQwenAudioConsent(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val granted = prefs.getBoolean(KEY_GRANTED, false)
        val version = prefs.getInt(KEY_VERSION, 0)
        return granted && version >= AmbientConsentPolicy.CURRENT_VERSION
    }

    fun setQwenAudioConsent(context: Context, granted: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GRANTED, granted)
            .putInt(KEY_VERSION, AmbientConsentPolicy.CURRENT_VERSION)
            .putLong(KEY_UPDATED_AT, nowMs)
            .apply()
        return granted
    }

    fun updatedAt(context: Context): Long {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_UPDATED_AT, 0L)
    }
}
