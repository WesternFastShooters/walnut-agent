package ai.walnut.app.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Spec 第 0 章底层事件源 #1：收到新短信（携带发信人 + 时间 + 正文）。
 * - 遵循「事件监听 -> 系统短信」开关；
 * - 营销短信在本地直接拦截，验证码标记为绝不写入长期记忆；
 * - 通过 [WalnutEventForwarder] 推送给机内引擎 `event-hub.mjs`。
 */
class WalnutSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!WalnutAppLinkStore.loadConfig(context).smsEnabled) return

        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull()
            ?.filterNotNull()
            .orEmpty()
        if (parts.isEmpty()) return

        // Group multi-part PDUs by originating address into full messages
        val grouped = LinkedHashMap<String, Pair<Long, StringBuilder>>()
        for (part in parts) {
            val sender = part.displayOriginatingAddress ?: part.originatingAddress ?: ""
            val ts = part.timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
            val body = part.displayMessageBody ?: part.messageBody ?: ""
            val existing = grouped[sender]
            if (existing == null) {
                grouped[sender] = ts to StringBuilder(body)
            } else {
                existing.second.append(body)
            }
        }

        val pending = goAsync()
        var remaining = grouped.size
        val lock = Any()
        fun doneOne() {
            val finish = synchronized(lock) {
                remaining--
                remaining <= 0
            }
            if (finish) {
                runCatching { pending.finish() }
            }
        }

        for ((sender, pair) in grouped) {
            val (ts, bodyBuilder) = pair
            WalnutEventForwarder.pushSms(
                sender = sender,
                timestampMs = ts,
                body = bodyBuilder.toString(),
                onComplete = ::doneOne,
            )
        }
    }
}
