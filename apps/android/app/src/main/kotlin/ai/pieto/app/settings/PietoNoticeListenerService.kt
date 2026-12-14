package ai.pieto.app.settings

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 撇脱「应用关联」系统通知监听服务（参考 Mika NoticeListenerService）。
 * - 仅在总开关开启时保持绑定；关闭时主动 requestUnbind 节省电量；
 * - 只处理白名单内、非自身、非常驻通知；开启「当日消息归纳」时留存到本机日志（48 小时自动清理）。
 */
class PietoNoticeListenerService : NotificationListenerService() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        current = this
        connected = true
        val config = PietoAppLinkStore.loadConfig(applicationContext)
        if (!config.shouldBindNoticeListener) {
            unbindQuietly()
        }
    }

    override fun onListenerDisconnected() {
        if (current === this) current = null
        connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        if (posted.isOngoing) return
        val pkg = posted.packageName ?: return
        if (pkg == packageName) return

        val extras = posted.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val text = bigText.ifBlank {
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        }
        val notice = CapturedNotice(
            timestampMs = posted.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
            pkg = pkg,
            title = title,
            text = text,
            key = posted.key.orEmpty(),
        )
        ioScope.launch {
            val cfg = PietoAppLinkStore.loadConfig(applicationContext)
            PietoAppLinkStore.journal(applicationContext).appendIfEligible(
                config = cfg,
                ownPackage = packageName,
                notice = notice,
            )
            if (cfg.shouldBindNoticeListener && pkg in cfg.allowedPackages) {
                val appLabel = runCatching {
                    val ai = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(ai)?.toString()?.trim().orEmpty()
                }.getOrDefault("").ifEmpty { pkg }
                PietoEventForwarder.pushNotification(
                    packageName = pkg,
                    appName = appLabel,
                    timestampMs = notice.timestampMs,
                    title = notice.title,
                    text = notice.text,
                    key = notice.key,
                )
            }
        }
    }

    private fun unbindQuietly() {
        runCatching { requestUnbind() }
    }

    companion object {
        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        private var current: PietoNoticeListenerService? = null

        fun syncBinding(context: Context, enabled: Boolean) {
            val app = context.applicationContext ?: context
            if (!enabled) {
                current?.unbindQuietly()
                return
            }
            if (!PietoAppLinkStore.isNotificationAccessGranted(app)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val component = ComponentName(app, PietoNoticeListenerService::class.java)
                runCatching { requestRebind(component) }
            }
        }
    }
}
