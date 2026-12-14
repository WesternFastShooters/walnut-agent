package ai.pieto.app.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

enum class AppLinkLevel(val labelZh: String, val labelTw: String, val labelEn: String) {
    Conservative("保守", "保守", "Conservative"),
    Balanced("适中", "適中", "Balanced"),
    Proactive("积极", "積極", "Proactive");

    fun next(): AppLinkLevel = entries[(ordinal + 1) % entries.size]

    companion object {
        fun parse(raw: String?): AppLinkLevel = when (raw) {
            "Balanced", "适中", "適中" -> Balanced
            "Proactive", "积极", "積極" -> Proactive
            else -> Conservative
        }
    }
}

data class InstalledAppEntry(
    val name: String,
    val pkg: String,
    val enabled: Boolean,
)

data class AppLinkConfig(
    val enabled: Boolean = false,
    val smsEnabled: Boolean = false,
    val level: AppLinkLevel = AppLinkLevel.Conservative,
    val sensitiveInference: Boolean = false,
    val dailyDigest: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val dailyTokenLimit: Long = DEFAULT_DAILY_TOKEN_LIMIT,
    val dailyCallLimit: Int = DEFAULT_DAILY_CALL_LIMIT,
) {
    /** 已启用的监听目标总数（系统短信 + 白名单应用）。 */
    val activeListenCount: Int
        get() = (if (smsEnabled) 1 else 0) + allowedPackages.size

    /** 是否应绑定系统通知监听服务：只要有任一应用在白名单内即绑定，全关即自动解绑省电。 */
    val shouldBindNoticeListener: Boolean
        get() = enabled && allowedPackages.isNotEmpty()

    /** 统一更新短信/应用监听目标，并自动联动总开关与通知监听绑定状态。 */
    fun withListenTargets(
        smsEnabled: Boolean = this.smsEnabled,
        allowedPackages: Set<String> = this.allowedPackages,
    ): AppLinkConfig = copy(
        enabled = allowedPackages.isNotEmpty(),
        smsEnabled = smsEnabled,
        allowedPackages = allowedPackages,
    )

    companion object {
        const val DEFAULT_DAILY_TOKEN_LIMIT = 200_000L
        const val DEFAULT_DAILY_CALL_LIMIT = 800
    }
}

data class AppLinkUsage(
    val date: String,
    val tokensUsed: Long,
    val callsUsed: Int,
    val tokenLimit: Long,
    val callLimit: Int,
)

data class CapturedNotice(
    val timestampMs: Long,
    val pkg: String,
    val title: String,
    val text: String,
    val key: String = "",
)

/**
 * 纯 JVM 可测的通知日志与用量核心逻辑（参考 Mika ProactivePrefs + NoticeJournalFile）。
 * - 通知原文最多保留 48 小时、上限 500 条；
 * - 关闭「当日消息归纳」或总开关时立即清空磁盘通知原文。
 */
class AppLinkJournal(
    private val journalFile: File,
    private val maxEntries: Int = 500,
    private val retentionMs: Long = 48L * 60 * 60 * 1000,
) {
    private val lock = Any()

    fun appendIfEligible(
        config: AppLinkConfig,
        ownPackage: String,
        notice: CapturedNotice,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!config.enabled || !config.dailyDigest) return false
        if (notice.pkg.isBlank() || notice.pkg == ownPackage) return false
        if (notice.pkg !in config.allowedPackages) return false
        val cleanTitle = notice.title.trim()
        val cleanText = notice.text.trim()
        if (cleanTitle.isEmpty() && cleanText.isEmpty()) return false

        synchronized(lock) {
            val cutoff = nowMs - retentionMs
            val existing = readLocked().filter { it.timestampMs >= cutoff }
            val duplicate = existing.any {
                it.pkg == notice.pkg &&
                    it.title == cleanTitle &&
                    it.text == cleanText &&
                    kotlin.math.abs(it.timestampMs - notice.timestampMs) <= 2_000L
            }
            if (duplicate) return false

            val next = (existing + notice.copy(title = cleanTitle, text = cleanText)).takeLast(maxEntries)
            writeLocked(next)
            return true
        }
    }

    fun listRecent(nowMs: Long = System.currentTimeMillis(), limit: Int = 100): List<CapturedNotice> {
        synchronized(lock) {
            val cutoff = nowMs - retentionMs
            return readLocked()
                .filter { it.timestampMs >= cutoff }
                .takeLast(limit)
        }
    }

    fun countRecent(nowMs: Long = System.currentTimeMillis()): Int = listRecent(nowMs, maxEntries).size

    fun clear() {
        synchronized(lock) {
            if (journalFile.exists()) {
                journalFile.delete()
            }
        }
    }

    private fun readLocked(): List<CapturedNotice> {
        if (!journalFile.isFile) return emptyList()
        val out = mutableListOf<CapturedNotice>()
        runCatching {
            journalFile.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@forEachLine
                runCatching {
                    val obj = JSONObject(trimmed)
                    out += CapturedNotice(
                        timestampMs = obj.optLong("ts", 0L),
                        pkg = obj.optString("pkg", ""),
                        title = obj.optString("title", ""),
                        text = obj.optString("text", ""),
                        key = obj.optString("key", ""),
                    )
                }
            }
        }
        return out
    }

    private fun writeLocked(items: List<CapturedNotice>) {
        journalFile.parentFile?.mkdirs()
        val tmp = File(journalFile.parentFile, ".${journalFile.name}.tmp")
        tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (item in items) {
                val obj = JSONObject()
                obj.put("ts", item.timestampMs)
                obj.put("pkg", item.pkg)
                obj.put("title", item.title)
                obj.put("text", item.text)
                if (item.key.isNotEmpty()) obj.put("key", item.key)
                writer.write(obj.toString())
                writer.newLine()
            }
        }
        if (!tmp.renameTo(journalFile)) {
            journalFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }
}

/** 纯 JVM 可测的每日 Token / 请求次数账本（按自然日自动清零）。 */
class AppLinkUsageStore(
    private val usageFile: File,
) {
    private val lock = Any()

    fun read(
        today: String = LocalDate.now().toString(),
        tokenLimit: Long = AppLinkConfig.DEFAULT_DAILY_TOKEN_LIMIT,
        callLimit: Int = AppLinkConfig.DEFAULT_DAILY_CALL_LIMIT,
    ): AppLinkUsage {
        synchronized(lock) {
            val obj = readJsonLocked()
            val storedDate = obj?.optString("date", "")
            return if (storedDate == today) {
                AppLinkUsage(
                    date = today,
                    tokensUsed = obj.optLong("tokens", 0L).coerceAtLeast(0L),
                    callsUsed = obj.optInt("calls", 0).coerceAtLeast(0),
                    tokenLimit = tokenLimit,
                    callLimit = callLimit,
                )
            } else {
                AppLinkUsage(today, 0L, 0, tokenLimit, callLimit)
            }
        }
    }

    fun record(
        tokensDelta: Long,
        callsDelta: Int = 1,
        today: String = LocalDate.now().toString(),
        tokenLimit: Long = AppLinkConfig.DEFAULT_DAILY_TOKEN_LIMIT,
        callLimit: Int = AppLinkConfig.DEFAULT_DAILY_CALL_LIMIT,
    ): AppLinkUsage {
        synchronized(lock) {
            val current = read(today, tokenLimit, callLimit)
            val updated = current.copy(
                tokensUsed = (current.tokensUsed + tokensDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                callsUsed = (current.callsUsed + callsDelta.coerceAtLeast(0)).coerceAtLeast(0),
            )
            usageFile.parentFile?.mkdirs()
            val obj = JSONObject()
                .put("date", updated.date)
                .put("tokens", updated.tokensUsed)
                .put("calls", updated.callsUsed)
            usageFile.writeText(obj.toString(), Charsets.UTF_8)
            return updated
        }
    }

    private fun readJsonLocked(): JSONObject? {
        if (!usageFile.isFile) return null
        return runCatching { JSONObject(usageFile.readText(Charsets.UTF_8)) }.getOrNull()
    }
}

/** Android 端「应用关联」完整存储与系统能力桥接。 */
object PietoAppLinkStore {
    private const val PREFS = "pieto_applink_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SMS_ENABLED = "sms_enabled"
    private const val KEY_LEVEL = "level"
    private const val KEY_SENSITIVE = "sensitive_inference"
    private const val KEY_DAILY_DIGEST = "daily_digest"
    private const val KEY_ALLOWED_PKGS = "allowed_packages"
    private const val KEY_TOKEN_LIMIT = "daily_token_limit"
    private const val KEY_CALL_LIMIT = "daily_call_limit"

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun journal(context: Context): AppLinkJournal {
        val app = context.applicationContext ?: context
        return AppLinkJournal(File(File(app.filesDir, "pieto-data"), "applink-notices.jsonl"))
    }

    fun usageStore(context: Context): AppLinkUsageStore {
        val app = context.applicationContext ?: context
        return AppLinkUsageStore(File(File(app.filesDir, "pieto-data"), "applink-usage.json"))
    }

    fun loadConfig(context: Context): AppLinkConfig {
        val p = prefs(context)
        val allowed = p.getStringSet(KEY_ALLOWED_PKGS, null)?.toSet().orEmpty()
        val storedEnabled = p.getBoolean(KEY_ENABLED, false)
        return AppLinkConfig(
            enabled = storedEnabled && allowed.isNotEmpty(),
            smsEnabled = p.getBoolean(KEY_SMS_ENABLED, false),
            level = AppLinkLevel.parse(p.getString(KEY_LEVEL, AppLinkLevel.Conservative.name)),
            sensitiveInference = p.getBoolean(KEY_SENSITIVE, false),
            dailyDigest = p.getBoolean(KEY_DAILY_DIGEST, false),
            allowedPackages = allowed,
            dailyTokenLimit = p.getLong(KEY_TOKEN_LIMIT, AppLinkConfig.DEFAULT_DAILY_TOKEN_LIMIT),
            dailyCallLimit = p.getInt(KEY_CALL_LIMIT, AppLinkConfig.DEFAULT_DAILY_CALL_LIMIT),
        )
    }

    fun saveConfig(context: Context, config: AppLinkConfig) {
        val normalized = config.copy(enabled = config.allowedPackages.isNotEmpty())
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, normalized.enabled)
            .putBoolean(KEY_SMS_ENABLED, normalized.smsEnabled)
            .putString(KEY_LEVEL, normalized.level.name)
            .putBoolean(KEY_SENSITIVE, normalized.sensitiveInference)
            .putBoolean(KEY_DAILY_DIGEST, normalized.dailyDigest)
            .putStringSet(KEY_ALLOWED_PKGS, HashSet(normalized.allowedPackages))
            .putLong(KEY_TOKEN_LIMIT, normalized.dailyTokenLimit)
            .putInt(KEY_CALL_LIMIT, normalized.dailyCallLimit)
            .apply()

        if (!normalized.enabled || !normalized.dailyDigest) {
            journal(context).clear()
        }
        PietoNoticeListenerService.syncBinding(context, normalized.shouldBindNoticeListener)
    }

    /** 检查是否已授予系统短信读取/接收权限。 */
    fun hasSmsPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val pm = android.content.pm.PackageManager.PERMISSION_GRANTED
        return app.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) == pm &&
            app.checkSelfPermission(android.Manifest.permission.READ_SMS) == pm
    }

    fun readTodayUsage(context: Context): AppLinkUsage {
        val cfg = loadConfig(context)
        return usageStore(context).read(
            tokenLimit = cfg.dailyTokenLimit,
            callLimit = cfg.dailyCallLimit,
        )
    }

    /** 检查系统是否已授予本应用「通知使用权」。 */
    fun isNotificationAccessGranted(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val expected = ComponentName(app, PietoNoticeListenerService::class.java).flattenToString()
        val expectedShort = ComponentName(app, PietoNoticeListenerService::class.java).flattenToShortString()
        val enabledListeners = runCatching {
            Settings.Secure.getString(app.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        return enabledListeners.split(':').any { entry ->
            entry.equals(expected, ignoreCase = true) || entry.equals(expectedShort, ignoreCase = true)
        }
    }

    fun openNotificationListenerSettings(context: Context): Boolean {
        val intents = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        for (intent in intents) {
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        return false
    }

    /** 扫描本机真实已安装的可启动应用（参考 Mika launchableApps），已勾选应用优先排前。 */
    fun loadInstalledApps(context: Context, allowedPackages: Set<String>): List<InstalledAppEntry> {
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val ownPkg = app.packageName
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val queried = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
        return queried
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == ownPkg) return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrNull().orEmpty()
                InstalledAppEntry(
                    name = label.ifEmpty { pkg },
                    pkg = pkg,
                    enabled = pkg in allowedPackages,
                )
            }
            .distinctBy { it.pkg }
            .sortedWith(compareByDescending<InstalledAppEntry> { it.enabled }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}
