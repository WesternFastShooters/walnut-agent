package ai.pieto.app.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Spec 第 0 章底层事件源 #1：收到新短信（携带发信人 + 时间 + 正文）。
 * - 严格遵循「监听能力」中的系统短信开关，未开启直接忽略；
 * - 营销短信在本地直接拦截，验证码标记为绝不写入长期记忆；
 * - 通过 [PietoEventForwarder] 推送给机内引擎 `event-hub.mjs`。
 */
class PietoSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext ?: context
        val config = PietoAppLinkStore.loadConfig(app)
        if (!config.smsEnabled) return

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
            PietoEventForwarder.pushSms(
                sender = sender,
                timestampMs = ts,
                body = bodyBuilder.toString(),
                onComplete = ::doneOne,
            )
        }
    }
}
