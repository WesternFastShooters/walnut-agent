package ai.walnut.app.settings

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

data class InstalledAppEntry(
    val name: String,
    val pkg: String,
    val enabled: Boolean,
)

data class AppLinkConfig(
    val enabled: Boolean = false,
    val smsEnabled: Boolean = false,
    val ambientListeningEnabled: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val wakeWordEnabled: Boolean = false,
    val wakeWordPhrase: String = "",
    val wakeWordRequireVoiceprint: Boolean = true,
    val wakeVoiceStyleId: String = ai.walnut.app.ambient.WakeVoiceStyle.CampusGirl.id,
) {
    /** 语音唤醒是否已实际激活（总开关开启且唤醒词非空）。 */
    val isWakeWordActive: Boolean
        get() = wakeWordEnabled && wakeWordPhrase.trim().length >= 2

    /** 划掉前台任务时是否必须保活后台引擎与监听服务（防误杀）。 */
    val shouldKeepAliveInBackground: Boolean
        get() = smsEnabled || ambientListeningEnabled || isWakeWordActive || allowedPackages.isNotEmpty()
    /** 已启用的事件监听目标总数（系统短信 + 听你所听 + 第三方应用通知）。 */
    val activeListenCount: Int
        get() = (if (smsEnabled) 1 else 0) +
            (if (ambientListeningEnabled) 1 else 0) +
            allowedPackages.size

    /** 「事件监听」子页内已启用的目标总数（系统短信 + 第三方应用通知，不含具身板块的听你所听）。 */
    val activeEventListenCount: Int
        get() = (if (smsEnabled) 1 else 0) + allowedPackages.size

    /** 是否应绑定系统通知监听服务：只要有任一应用在白名单内即绑定，全关即自动解绑省电。 */
    val shouldBindNoticeListener: Boolean
        get() = enabled && allowedPackages.isNotEmpty()

    /** 统一更新短信 / 听你所听 / 第三方应用通知监听目标，并自动联动总开关与通知监听绑定状态。 */
    fun withListenTargets(
        smsEnabled: Boolean = this.smsEnabled,
        ambientListeningEnabled: Boolean = this.ambientListeningEnabled,
        allowedPackages: Set<String> = this.allowedPackages,
    ): AppLinkConfig = copy(
        enabled = allowedPackages.isNotEmpty(),
        smsEnabled = smsEnabled,
        ambientListeningEnabled = ambientListeningEnabled,
        allowedPackages = allowedPackages,
    )
}

data class AppLinkUsage(
    val date: String,
    val tokensUsed: Long,
    val callsUsed: Int,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val lastContextTokens: Long = 0L,
    val contextWindow: Long = 0L,
) {
    val billedInputTokens: Long
        get() = (inputTokens + cacheReadTokens + cacheWriteTokens).coerceAtLeast(0L)

    val cacheHitRate: Float?
        get() = if (billedInputTokens <= 0L) null else (cacheReadTokens.toFloat() / billedInputTokens.toFloat()).coerceIn(0f, 1f)

    val contextFraction: Float?
        get() = if (contextWindow <= 0L || lastContextTokens <= 0L) {
            null
        } else {
            (lastContextTokens.toFloat() / contextWindow.toFloat()).coerceIn(0f, 1f)
        }
}

/** 纯 JVM 可测的每日 Token / 请求次数账本（按自然日自动清零）。 */
class AppLinkUsageStore(
    private val usageFile: File,
) {
    private val lock = Any()

    fun read(
        today: String = LocalDate.now().toString(),
    ): AppLinkUsage {
        synchronized(lock) {
            val obj = readJsonLocked()
            val storedDate = obj?.optString("date", "")
            return if (storedDate == today) {
                AppLinkUsage(
                    date = today,
                    tokensUsed = obj.optLong("tokens", 0L).coerceAtLeast(0L),
                    callsUsed = obj.optInt("calls", 0).coerceAtLeast(0),
                    inputTokens = obj.optLong("inputTokens", 0L).coerceAtLeast(0L),
                    outputTokens = obj.optLong("outputTokens", 0L).coerceAtLeast(0L),
                    cacheReadTokens = obj.optLong("cacheReadTokens", 0L).coerceAtLeast(0L),
                    cacheWriteTokens = obj.optLong("cacheWriteTokens", 0L).coerceAtLeast(0L),
                    lastContextTokens = obj.optLong("lastContextTokens", 0L).coerceAtLeast(0L),
                    contextWindow = obj.optLong("contextWindow", 0L).coerceAtLeast(0L),
                )
            } else {
                AppLinkUsage(today, 0L, 0)
            }
        }
    }

    fun record(
        tokensDelta: Long,
        callsDelta: Int = 1,
        today: String = LocalDate.now().toString(),
        inputDelta: Long = 0L,
        outputDelta: Long = 0L,
        cacheReadDelta: Long = 0L,
        cacheWriteDelta: Long = 0L,
        contextTokens: Long = 0L,
        contextWindow: Long = 0L,
    ): AppLinkUsage {
        synchronized(lock) {
            val current = read(today)
            val updated = current.copy(
                tokensUsed = (current.tokensUsed + tokensDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                callsUsed = (current.callsUsed + callsDelta.coerceAtLeast(0)).coerceAtLeast(0),
                inputTokens = (current.inputTokens + inputDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                outputTokens = (current.outputTokens + outputDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                cacheReadTokens = (current.cacheReadTokens + cacheReadDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                cacheWriteTokens = (current.cacheWriteTokens + cacheWriteDelta.coerceAtLeast(0L)).coerceAtLeast(0L),
                lastContextTokens = if (contextTokens > 0L) contextTokens else current.lastContextTokens,
                contextWindow = if (contextWindow > 0L) contextWindow else current.contextWindow,
            )
            val obj = JSONObject()
                .put("date", updated.date)
                .put("tokens", updated.tokensUsed)
                .put("calls", updated.callsUsed)
                .put("inputTokens", updated.inputTokens)
                .put("outputTokens", updated.outputTokens)
                .put("cacheReadTokens", updated.cacheReadTokens)
                .put("cacheWriteTokens", updated.cacheWriteTokens)
                .put("lastContextTokens", updated.lastContextTokens)
                .put("contextWindow", updated.contextWindow)
            writeJsonAtomically(obj)
            return updated
        }
    }

    private fun writeJsonAtomically(obj: JSONObject) {
        usageFile.parentFile?.mkdirs()
        val tmp = File(usageFile.parentFile, ".${usageFile.name}.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(usageFile)) {
            usageFile.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readJsonLocked(): JSONObject? {
        if (!usageFile.isFile) return null
        return runCatching { JSONObject(usageFile.readText(Charsets.UTF_8)) }.getOrNull()
    }
}

/** Android 端「应用关联」完整存储与系统能力桥接。 */
object WalnutAppLinkStore {
    private const val PREFS = "walnut_applink_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SMS_ENABLED = "sms_enabled"
    private const val KEY_AMBIENT_ENABLED = "ambient_listening_enabled"
    private const val KEY_ALLOWED_PKGS = "allowed_packages"
    private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
    private const val KEY_WAKE_WORD_PHRASE = "wake_word_phrase"
    private const val KEY_WAKE_WORD_REQUIRE_VOICEPRINT = "wake_word_require_voiceprint"
    private const val KEY_WAKE_VOICE_STYLE = "wake_voice_style"

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun usageStore(context: Context): AppLinkUsageStore {
        val app = context.applicationContext ?: context
        return AppLinkUsageStore(File(File(app.filesDir, "walnut-data"), "applink-usage.json"))
    }

    fun loadConfig(context: Context): AppLinkConfig {
        val p = prefs(context)
        val allowed = p.getStringSet(KEY_ALLOWED_PKGS, null)?.toSet().orEmpty()
        val storedEnabled = p.getBoolean(KEY_ENABLED, false)
        return AppLinkConfig(
            enabled = storedEnabled && allowed.isNotEmpty(),
            smsEnabled = p.getBoolean(KEY_SMS_ENABLED, false),
            ambientListeningEnabled = p.getBoolean(KEY_AMBIENT_ENABLED, false),
            allowedPackages = allowed,
            wakeWordEnabled = p.getBoolean(KEY_WAKE_WORD_ENABLED, false),
            wakeWordPhrase = p.getString(KEY_WAKE_WORD_PHRASE, "").orEmpty().trim(),
            wakeWordRequireVoiceprint = p.getBoolean(KEY_WAKE_WORD_REQUIRE_VOICEPRINT, true),
            wakeVoiceStyleId = p.getString(KEY_WAKE_VOICE_STYLE, ai.walnut.app.ambient.WakeVoiceStyle.CampusGirl.id).orEmpty()
                .ifBlank { ai.walnut.app.ambient.WakeVoiceStyle.CampusGirl.id },
        )
    }

    fun saveConfig(context: Context, config: AppLinkConfig) {
        val normalized = config.copy(
            enabled = config.allowedPackages.isNotEmpty(),
            wakeWordPhrase = config.wakeWordPhrase.trim().take(16),
        )
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, normalized.enabled)
            .putBoolean(KEY_SMS_ENABLED, normalized.smsEnabled)
            .putBoolean(KEY_AMBIENT_ENABLED, normalized.ambientListeningEnabled)
            .putStringSet(KEY_ALLOWED_PKGS, HashSet(normalized.allowedPackages))
            .putBoolean(KEY_WAKE_WORD_ENABLED, normalized.wakeWordEnabled)
            .putString(KEY_WAKE_WORD_PHRASE, normalized.wakeWordPhrase)
            .putBoolean(KEY_WAKE_WORD_REQUIRE_VOICEPRINT, normalized.wakeWordRequireVoiceprint)
            .putString(KEY_WAKE_VOICE_STYLE, normalized.wakeVoiceStyleId)
            .apply()

        WalnutNoticeListenerService.syncBinding(context, normalized.shouldBindNoticeListener)
    }

    /** 检查是否已授予「显示在其他应用上层」悬浮窗权限（用于桌面/跨应用弹出语音唤醒条）。 */
    fun hasOverlayPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        return Settings.canDrawOverlays(app)
    }

    fun openOverlayPermissionSettings(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val intents = listOf(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:${app.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        for (intent in intents) {
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        return false
    }

    /** 检查是否已授予系统短信读取/接收权限。 */
    fun hasSmsPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val pm = android.content.pm.PackageManager.PERMISSION_GRANTED
        return app.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) == pm &&
            app.checkSelfPermission(android.Manifest.permission.READ_SMS) == pm
    }

    /** 检查是否已授予麦克风录音权限（听你所听）。 */
    fun hasAudioPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val pm = android.content.pm.PackageManager.PERMISSION_GRANTED
        return app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == pm
    }

    /** 检查是否已授予定位权限（精确或大致位置任一即可）。 */
    fun hasLocationPermission(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val pm = android.content.pm.PackageManager.PERMISSION_GRANTED
        return app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == pm ||
            app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == pm
    }

    fun readTodayUsage(context: Context): AppLinkUsage {
        return usageStore(context).read()
    }

    /** 检查系统是否已授予本应用「通知使用权」。 */
    fun isNotificationAccessGranted(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val expected = ComponentName(app, WalnutNoticeListenerService::class.java).flattenToString()
        val expectedShort = ComponentName(app, WalnutNoticeListenerService::class.java).flattenToShortString()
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

    private val NON_NOTIFICATION_UTILITY_KEYWORDS = listOf(
        "calculator",
        "flashlight",
        "compass",
        "ruler",
        "torch",
    )

    private val LEGACY_NOTIFICATION_SIGNALS = setOf(
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.INTERNET,
        Manifest.permission.VIBRATE,
        Manifest.permission.WAKE_LOCK,
        Manifest.permission.RECEIVE_BOOT_COMPLETED,
        "android.permission.SCHEDULE_EXACT_ALARM",
        "android.permission.USE_EXACT_ALARM",
    )

    /**
     * 判断第三方应用是否具备通知能力（排除计算器等纯工具应用）：
     * - targetSdk >= 33 (Android 13+)：必须显式声明 POST_NOTIFICATIONS；
     * - targetSdk < 33：排除明显无通知工具并要求具备网络/提醒/后台唤醒等相关权限。
     */
    internal fun hasNotificationCapability(
        targetSdkVersion: Int,
        requestedPermissions: Collection<String>?,
        packageName: String,
    ): Boolean {
        val perms = requestedPermissions.orEmpty()
        if (Manifest.permission.POST_NOTIFICATIONS in perms) return true
        if (targetSdkVersion >= Build.VERSION_CODES.TIRAMISU) return false
        val lowerPkg = packageName.lowercase()
        if (NON_NOTIFICATION_UTILITY_KEYWORDS.any { lowerPkg.contains(it) }) return false
        return perms.any { it in LEGACY_NOTIFICATION_SIGNALS }
    }

    /**
     * 扫描本机已安装的可启动应用；默认仅保留具备通知能力的第三方（非系统原生）应用，
     * 已勾选应用优先排前。
     */
    fun loadInstalledApps(
        context: Context,
        allowedPackages: Set<String>,
        thirdPartyOnly: Boolean = true,
        notificationCapableOnly: Boolean = true,
    ): List<InstalledAppEntry> {
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val ownPkg = app.packageName
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val queried = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
        return queried
            .mapNotNull { info ->
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName ?: return@mapNotNull null
                if (pkg == ownPkg) return@mapNotNull null
                val appInfo = activityInfo.applicationInfo
                    ?: runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                if (thirdPartyOnly) {
                    val appFlags = appInfo?.flags ?: 0
                    val isSystemApp = (appFlags and ApplicationInfo.FLAG_SYSTEM) != 0
                    if (isSystemApp) return@mapNotNull null
                }
                if (notificationCapableOnly && pkg !in allowedPackages) {
                    val pkgInfo = runCatching {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                    }.getOrNull()
                    val targetSdk = appInfo?.targetSdkVersion ?: 0
                    val perms = pkgInfo?.requestedPermissions?.toList()
                    if (!hasNotificationCapability(targetSdk, perms, pkg)) return@mapNotNull null
                }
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
