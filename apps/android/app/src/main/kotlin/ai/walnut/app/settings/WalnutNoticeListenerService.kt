package ai.walnut.app.settings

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
 * 核桃 Agent系统通知监听服务。
 * - 遵循「事件监听 -> 第三方应用通知」中各应用的开关，仅将已开启应用的非自身、非常驻通知转发至 Agent 事件层。
 */
class WalnutNoticeListenerService : NotificationListenerService() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        current = this
        connected = true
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
        if (title.isBlank() && text.isBlank()) return
        val timestampMs = posted.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val noticeKey = posted.key.orEmpty()
        ioScope.launch {
            val cfg = WalnutAppLinkStore.loadConfig(applicationContext)
            if (!cfg.enabled || pkg !in cfg.allowedPackages) return@launch
            val appLabel = runCatching {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai)?.toString()?.trim().orEmpty()
            }.getOrDefault("").ifEmpty { pkg }
            WalnutEventForwarder.pushNotification(
                packageName = pkg,
                appName = appLabel,
                timestampMs = timestampMs,
                title = title,
                text = text,
                key = noticeKey,
            )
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
        private var current: WalnutNoticeListenerService? = null

        fun syncBinding(context: Context, enabled: Boolean) {
            val app = context.applicationContext ?: context
            if (!enabled) {
                current?.unbindQuietly()
                return
            }
            if (!WalnutAppLinkStore.isNotificationAccessGranted(app)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val component = ComponentName(app, WalnutNoticeListenerService::class.java)
                runCatching { requestRebind(component) }
            }
        }
    }
}
