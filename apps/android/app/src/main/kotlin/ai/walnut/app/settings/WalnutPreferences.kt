package ai.walnut.app.settings

import ai.walnut.app.ui.theme.AccentOption
import android.content.Context
import java.time.LocalTime

/** 界面配色模式：跟随系统、深色、浅色（参考 Mika ThemeMode）。 */
enum class ThemeMode {
    System,
    Dark,
    Light;

    companion object {
        fun parse(raw: String?): ThemeMode = when (raw) {
            "System", "跟随系统" -> System
            "Light", "浅色" -> Light
            "Dark", "深色" -> Dark
            else -> Dark
        }
    }
}

/** 定时任务免打扰时段（参考 Mika ScheduledQuietHours）。 */
data class ScheduledQuietHours(
    val enabled: Boolean,
    val start: LocalTime,
    val end: LocalTime,
) {
    fun isQuietAt(time: LocalTime = LocalTime.now()): Boolean = enabled && when {
        start < end -> time >= start && time < end
        start > end -> time >= start || time < end
        else -> false
    }

    companion object {
        val DEFAULT = ScheduledQuietHours(
            enabled = false,
            start = LocalTime.of(23, 0),
            end = LocalTime.of(7, 0),
        )
    }
}

/** 本地持久化外观与通知偏好（SharedPreferences）。 */
object WalnutPreferences {
    private const val PREFS = "walnut_ui_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_ACCENT = "theme_accent"
    private const val KEY_QUIET_HOURS = "scheduled_quiet_hours"
    private const val KEY_CROSS_APP_ENABLED = "cross_app_enabled"
    private const val KEY_REMINDERS_ENABLED = "reminders_enabled"
    private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
    private const val KEY_LOW_BALANCE_THRESHOLD = "low_balance_threshold"
    private const val KEY_SKIP_SUMMARY_DELETE_CONFIRM = "skip_summary_delete_confirm"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getThemeMode(context: Context): ThemeMode =
        ThemeMode.parse(prefs(context).getString(KEY_THEME_MODE, ThemeMode.Dark.name))

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun getAccent(context: Context): AccentOption {
        val saved = prefs(context).getString(KEY_ACCENT, AccentOption.SlateBlue.name)
        return AccentOption.entries.firstOrNull { it.name == saved } ?: AccentOption.SlateBlue
    }

    fun setAccent(context: Context, accent: AccentOption) {
        prefs(context).edit().putString(KEY_ACCENT, accent.name).apply()
    }

    fun getScheduledQuietHours(context: Context): ScheduledQuietHours {
        val parts = prefs(context).getString(KEY_QUIET_HOURS, null)?.split(',')
        if (parts?.size != 3) return ScheduledQuietHours.DEFAULT
        return runCatching {
            ScheduledQuietHours(
                enabled = parts[0].toBooleanStrict(),
                start = LocalTime.parse(parts[1]),
                end = LocalTime.parse(parts[2]),
            )
        }.getOrDefault(ScheduledQuietHours.DEFAULT)
    }

    fun setScheduledQuietHours(context: Context, hours: ScheduledQuietHours) {
        prefs(context).edit()
            .putString(KEY_QUIET_HOURS, "${hours.enabled},${hours.start},${hours.end}")
            .apply()
    }

    fun isScheduledQuietNow(context: Context, now: LocalTime = LocalTime.now()): Boolean =
        getScheduledQuietHours(context).isQuietAt(now)

    fun getCrossAppEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CROSS_APP_ENABLED, true)

    fun setCrossAppEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CROSS_APP_ENABLED, enabled).apply()
    }

    fun getRemindersEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REMINDERS_ENABLED, true)

    fun setRemindersEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REMINDERS_ENABLED, enabled).apply()
    }

    fun isOnboardingCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONBOARDING_COMPLETED, false)

    fun setOnboardingCompleted(context: Context, completed: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONBOARDING_COMPLETED, completed).apply()
    }

    fun getLowBalanceThreshold(context: Context): Double =
        prefs(context).getString(KEY_LOW_BALANCE_THRESHOLD, null)
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?: ai.walnut.app.data.DEFAULT_LOW_BALANCE_THRESHOLD

    fun setLowBalanceThreshold(context: Context, threshold: Double) {
        val safe = threshold.takeIf { it.isFinite() && it >= 0.0 } ?: ai.walnut.app.data.DEFAULT_LOW_BALANCE_THRESHOLD
        prefs(context).edit().putString(KEY_LOW_BALANCE_THRESHOLD, safe.toString()).apply()
    }

    fun getSkipSummaryDeleteConfirm(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_SUMMARY_DELETE_CONFIRM, false)

    fun setSkipSummaryDeleteConfirm(context: Context, skip: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_SUMMARY_DELETE_CONFIRM, skip).apply()
    }
}
