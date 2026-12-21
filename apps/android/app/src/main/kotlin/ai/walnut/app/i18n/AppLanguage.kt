package ai.walnut.app.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.icu.util.ULocale
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * App 界面语言（参考 Mika AppLanguage）：
 * - Android 13+ 同步写入系统 LocaleManager（与系统「应用语言」互通）；
 * - Android 12 及以下持久化到 SharedPreferences，并在 attachBaseContext / 运行时应用。
 */
enum class AppLanguage(val tag: String?) {
    System(null),
    SimplifiedChinese("zh-Hans"),
    TraditionalChinese("zh-Hant"),
    English("en");

    companion object {
        private const val PREFS = "walnut_app_language"
        private const val KEY_TAG = "tag"

        @Volatile
        private var legacyTag: String? = null

        @Volatile
        private var legacyLoaded = false

        private val systemManaged: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        fun current(context: Context): AppLanguage {
            val tag = if (systemManaged) {
                runCatching {
                    context.getSystemService(LocaleManager::class.java)
                        ?.applicationLocales
                        ?.takeUnless { it.isEmpty }
                        ?.get(0)
                        ?.toLanguageTag()
                }.getOrNull() ?: legacy(context)
            } else {
                legacy(context)
            }
            return fromTag(tag)
        }

        /** 解析出实际生效的具体语言（跟随系统时按系统默认 Locale 映射到简中/繁中/英文）。 */
        fun resolved(context: Context, selected: AppLanguage = current(context)): AppLanguage {
            if (selected != System) return selected
            val sysLocale = Resources.getSystem().configuration.locales.takeUnless { it.isEmpty }?.get(0)
                ?: Locale.getDefault()
            return fromTag(sysLocale.toLanguageTag()).takeIf { it != System } ?: SimplifiedChinese
        }

        fun fromTag(tag: String?): AppLanguage {
            if (tag.isNullOrBlank()) return System
            val locale = Locale.forLanguageTag(tag)
            val lang = locale.language.lowercase(Locale.ROOT)
            if (lang == "zh") {
                val script = locale.script.ifEmpty {
                    runCatching { ULocale.addLikelySubtags(ULocale.forLanguageTag(tag)).script }.getOrDefault("")
                }
                return if (script.equals("Hant", ignoreCase = true) ||
                    locale.country.equals("TW", ignoreCase = true) ||
                    locale.country.equals("HK", ignoreCase = true) ||
                    locale.country.equals("MO", ignoreCase = true)
                ) {
                    TraditionalChinese
                } else {
                    SimplifiedChinese
                }
            }
            if (lang == "en") return English
            return English
        }

        fun set(context: Context, language: AppLanguage) {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TAG, language.tag)
                .apply()
            legacyTag = language.tag
            legacyLoaded = true

            if (systemManaged) {
                runCatching {
                    val locales = language.tag?.let(LocaleList::forLanguageTags) ?: LocaleList.getEmptyLocaleList()
                    app.getSystemService(LocaleManager::class.java)?.applicationLocales = locales
                }
            } else {
                applyDefaultLocale(app)
            }
        }

        fun applyDefaultLocale(context: Context) {
            if (systemManaged) return
            val locales = legacyLocales(context) ?: Resources.getSystem().configuration.locales
            if (!locales.isEmpty) {
                Locale.setDefault(locales[0])
            }
        }

        fun wrap(base: Context): Context {
            val locales = legacyLocales(base) ?: return base
            val config = Configuration(base.resources.configuration).apply {
                setLocales(locales)
            }
            return base.createConfigurationContext(config)
        }

        private fun legacyLocales(context: Context): LocaleList? =
            if (systemManaged) null else legacy(context)?.let(LocaleList::forLanguageTags)

        private fun legacy(context: Context): String? {
            if (!legacyLoaded) {
                val app = context.applicationContext ?: context
                legacyTag = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TAG, null)
                legacyLoaded = true
            }
            return legacyTag
        }
    }
}
