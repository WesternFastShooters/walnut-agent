package ai.walnut.app.ambient

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 语音唤醒回复语风（免费系统 TTS 驱动，支持默认清纯女大学生与多语风切换）：
 */
enum class WakeVoiceStyle(
    val id: String,
    val label: String,
    val pitch: Float,
    val speechRate: Float,
    val preferMale: Boolean = false,
) {
    CampusGirl("campus_girl", "清纯女大学生", pitch = 1.12f, speechRate = 1.04f),
    Gentle("gentle", "温柔知性", pitch = 0.98f, speechRate = 0.94f),
    Energetic("energetic", "元气活力", pitch = 1.22f, speechRate = 1.12f),
    CalmMale("calm_male", "沉稳低音", pitch = 0.80f, speechRate = 0.96f, preferMale = true),
    Muted("muted", "仅显示文字（静音）", pitch = 1.0f, speechRate = 1.0f);

    companion object {
        fun fromId(raw: String?): WakeVoiceStyle =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: CampusGirl
    }
}

/**
 * 免费语音播报器（基于 Android 系统原生 TTS，小米手机默认直连系统高质量中文神经音色）：
 * - 自动清理 Markdown 符号与链接，口语化自然朗读；
 * - 播报期间暴露 [isSpeaking]，供唤醒麦服务防回声自听。
 */
object WalnutVoiceSpeaker {
    private const val TAG = "WalnutVoiceSpeaker"

    private val lock = Any()
    private val speaking = AtomicBoolean(false)
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var pendingSpeak: Pair<String, WakeVoiceStyle>? = null

    fun isSpeaking(): Boolean = speaking.get()

    fun speak(context: Context, rawText: String, style: WakeVoiceStyle) {
        if (style == WakeVoiceStyle.Muted) return
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) return
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val engine = tts
            if (engine != null && ready) {
                speakInternal(engine, clean, style)
                return
            }
            pendingSpeak = clean to style
            if (engine == null) {
                tts = TextToSpeech(app) { status ->
                    synchronized(lock) {
                        if (status == TextToSpeech.SUCCESS) {
                            ready = true
                            val active = tts
                            active?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    speaking.set(true)
                                }

                                override fun onDone(utteranceId: String?) {
                                    speaking.set(false)
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    speaking.set(false)
                                }

                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    speaking.set(false)
                                }
                            })
                            val pending = pendingSpeak
                            pendingSpeak = null
                            if (active != null && pending != null) {
                                speakInternal(active, pending.first, pending.second)
                            }
                        } else {
                            Log.w(TAG, "System TTS init failed status=$status")
                            ready = false
                            pendingSpeak = null
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            pendingSpeak = null
            speaking.set(false)
            runCatching { tts?.stop() }
        }
    }

    private fun speakInternal(engine: TextToSpeech, text: String, style: WakeVoiceStyle) {
        runCatching {
            val zhResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            if (zhResult == TextToSpeech.LANG_MISSING_DATA || zhResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.CHINESE)
            }
            // 尽量挑选符合性别/音色偏好的中文声音
            val voices = runCatching { engine.voices }.getOrNull().orEmpty()
                .filter { v ->
                    val lang = v.locale?.language.orEmpty()
                    lang.equals("zh", ignoreCase = true) && !v.isNetworkConnectionRequired
                }
            if (voices.isNotEmpty()) {
                val maleHints = listOf("male", "man", "yun", "kangkang", "nan", "boy")
                val femaleHints = listOf("female", "woman", "xiao", "hui", "nv", "girl", "yaoyao")
                val preferred = if (style.preferMale) {
                    voices.firstOrNull { v -> maleHints.any { h -> v.name.lowercase().contains(h) } }
                } else {
                    voices.firstOrNull { v -> femaleHints.any { h -> v.name.lowercase().contains(h) } }
                }
                if (preferred != null) {
                    engine.voice = preferred
                }
            }
            engine.setPitch(style.pitch)
            engine.setSpeechRate(style.speechRate)
            speaking.set(true)
            val id = "walnut-tts-${UUID.randomUUID()}"
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        }.onFailure { err ->
            speaking.set(false)
            Log.w(TAG, "TTS speak failed: ${err.message}")
        }
    }

    internal fun sanitizeForSpeech(raw: String): String =
        raw.replace(Regex("```[\\s\\S]*?```"), "，代码已展示在屏幕上，")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[*_`#~>\\[\\]]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(360)
}
