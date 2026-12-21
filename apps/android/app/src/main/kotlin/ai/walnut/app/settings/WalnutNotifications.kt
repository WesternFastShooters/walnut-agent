package ai.walnut.app.settings

import ai.walnut.app.i18n.WalnutStrings
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.time.LocalTime

/** 通知发送前的统一守卫判定结果（总开关 + 夜间免打扰）。 */
enum class DeliveryDecision {
    /** 允许立即发送通知。 */
    Allowed,
    /** 用户在应用内关闭了消息提醒总开关。 */
    DisabledByUser,
    /** 当前处于夜间免打扰时段。 */
    QuietHours,
}

/** 一个通知频道当前在系统里的展示级别（参考 Mika NotificationOverview）。 */
enum class ChannelLevel {
    /** 频道被关闭或应用总通知开关关闭。 */
    Off,
    /** 会弹出（IMPORTANCE_HIGH 及以上）。 */
    HeadsUp,
    /** 只安静进入通知栏。 */
    Quiet,
}

/** 单个通知频道的行状态；warn 为真表示本应弹出却被调低或关闭。 */
data class ChannelRowState(
    val channelId: String,
    val level: ChannelLevel,
    val warn: Boolean,
)

/** 设置首页「通知」右侧的总览摘要。 */
sealed interface NotificationSummary {
    data object Normal : NotificationSummary
    data class Lowered(val count: Int) : NotificationSummary
    data object AllOff : NotificationSummary
}

data class NotificationOverview(
    val appAllowed: Boolean,
    val attention: ChannelRowState,
    val result: ChannelRowState,
    val progress: ChannelRowState,
    val summary: NotificationSummary,
)

/**
 * 核桃 Agent任务通知频道与系统通知设置桥接（参考 Mika TaskService / NotificationOverview / MainActivity）。
 *
 * - CHANNEL_ATTENTION 与 PhoneBridgeServer 的 "walnut_phone_attention" 保持同一 ID；
 * - CHANNEL_PROGRESS 与 WalnutRuntimeService 的 "walnut_runtime_channel" 保持同一 ID；
 * - CHANNEL_RESULT 用于任务完成结果提醒。
 */
object WalnutNotifications {
    const val CHANNEL_ATTENTION = "walnut_phone_attention"
    const val CHANNEL_RESULT = "walnut_task_result"
    const val CHANNEL_PROGRESS = "walnut_runtime_channel"

    private val INITIAL_IMPORTANCE = mapOf(
        CHANNEL_ATTENTION to NotificationManager.IMPORTANCE_HIGH,
        CHANNEL_RESULT to NotificationManager.IMPORTANCE_HIGH,
        CHANNEL_PROGRESS to NotificationManager.IMPORTANCE_LOW,
    )

    /** 确保三类任务通知频道已向系统注册，并同步当前语言的名称与说明。 */
    fun ensureChannels(context: Context, strings: WalnutStrings? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val app = context.applicationContext ?: context
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val s = strings ?: WalnutStrings.forContext(app)

        val attention = NotificationChannel(
            CHANNEL_ATTENTION,
            s.notifAttentionTitle,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = s.notifAttentionSubtitle
            enableVibration(true)
        }
        val result = NotificationChannel(
            CHANNEL_RESULT,
            s.notifResultTitle,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = s.notifResultSubtitle
            enableVibration(true)
        }
        val progress = NotificationChannel(
            CHANNEL_PROGRESS,
            s.notifProgressTitle,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = s.notifProgressSubtitle
            setShowBadge(false)
        }
        runCatching {
            nm.createNotificationChannels(listOf(attention, result, progress))
        }
    }

    /** 实时读取系统应用通知总开关及三个频道的当前重要程度。 */
    fun readOverview(context: Context): NotificationOverview {
        val app = context.applicationContext ?: context
        val nm = app.getSystemService(NotificationManager::class.java)
        val permissionGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val appAllowed = permissionGranted && (nm?.areNotificationsEnabled() ?: true)

        fun channelImportance(id: String): Int? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm?.getNotificationChannel(id)?.importance
            } else {
                INITIAL_IMPORTANCE[id]
            }

        fun buildRow(id: String, shouldPopUp: Boolean): ChannelRowState {
            val imp = channelImportance(id) ?: (INITIAL_IMPORTANCE[id] ?: NotificationManager.IMPORTANCE_DEFAULT)
            val level = if (!appAllowed) ChannelLevel.Off else levelOf(imp)
            return ChannelRowState(
                channelId = id,
                level = level,
                warn = appAllowed && shouldPopUp && level != ChannelLevel.HeadsUp,
            )
        }

        val attention = buildRow(CHANNEL_ATTENTION, shouldPopUp = true)
        val result = buildRow(CHANNEL_RESULT, shouldPopUp = true)
        val progress = buildRow(CHANNEL_PROGRESS, shouldPopUp = false)
        val lowered = listOf(attention, result, progress).count { it.warn }
        val summary = when {
            !appAllowed -> NotificationSummary.AllOff
            lowered > 0 -> NotificationSummary.Lowered(lowered)
            else -> NotificationSummary.Normal
        }
        return NotificationOverview(
            appAllowed = appAllowed,
            attention = attention,
            result = result,
            progress = progress,
            summary = summary,
        )
    }

    fun needsRuntimePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val app = context.applicationContext ?: context
        return app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    }

    /** 统一判定当前是否允许发送提醒通知（总开关优先于免打扰）。 */
    fun evaluateDelivery(
        remindersEnabled: Boolean,
        quietHours: ScheduledQuietHours,
        now: LocalTime = LocalTime.now(),
    ): DeliveryDecision = when {
        !remindersEnabled -> DeliveryDecision.DisabledByUser
        quietHours.isQuietAt(now) -> DeliveryDecision.QuietHours
        else -> DeliveryDecision.Allowed
    }

    /** 读取本地偏好，判定当前是否允许发送提醒通知。 */
    fun checkDelivery(
        context: Context,
        now: LocalTime = LocalTime.now(),
    ): DeliveryDecision = evaluateDelivery(
        remindersEnabled = WalnutPreferences.getRemindersEnabled(context),
        quietHours = WalnutPreferences.getScheduledQuietHours(context),
        now = now,
    )

    private fun levelOf(importance: Int): ChannelLevel = when {
        importance == NotificationManager.IMPORTANCE_NONE -> ChannelLevel.Off
        importance >= NotificationManager.IMPORTANCE_HIGH -> ChannelLevel.HeadsUp
        else -> ChannelLevel.Quiet
    }

    private fun appNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openAppNotificationSettings(context: Context): Boolean =
        startFirstAvailable(
            context,
            listOf(
                appNotificationSettingsIntent(context),
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ),
        )

    /** 直接打开某个通知频道的系统设置页，不支持时回退到应用通知总页。 */
    fun openChannelSettings(context: Context, channelId: String): Boolean {
        ensureChannels(context)
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            add(appNotificationSettingsIntent(context))
        }
        return startFirstAvailable(context, intents)
    }

    /** 打开 Android 16+ 实时任务通知（Promoted Live Updates）设置页；低版本回退到应用通知设置。 */
    fun openLiveTaskNotificationSettings(context: Context): Boolean {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= 36) {
                add(
                    Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            add(appNotificationSettingsIntent(context))
        }
        return startFirstAvailable(context, intents)
    }

    private fun startFirstAvailable(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // try fallback
            } catch (_: SecurityException) {
                // try fallback
            }
        }
        return false
    }
}
