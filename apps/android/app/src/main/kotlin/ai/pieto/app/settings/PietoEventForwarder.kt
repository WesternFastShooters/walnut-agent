package ai.pieto.app.settings

import ai.pieto.app.phone.SmsPolicyHelper
import android.util.Log
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 统一事件上行转发器：将 Spec 第 0 章规定的仅有的 2 个底层事件源
 * （1. 收到新短信；2. 收到白名单应用通知）推送至机内 Node 引擎 `POST /api/events/ingest`。
 */
object PietoEventForwarder {
    private const val TAG = "PietoEventForwarder"
    private const val DEFAULT_INGEST_URL = "http://127.0.0.1:8787/api/events/ingest"

    @Volatile
    var ingestUrl: String = DEFAULT_INGEST_URL

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pieto-event-forwarder").apply { isDaemon = true }
    }

    /** 推送「收到新短信」事件；营销短信本地拦截，验证码标记绝不入长期记忆。 */
    fun pushSms(
        sender: String,
        timestampMs: Long,
        body: String,
        onComplete: (() -> Unit)? = null,
    ): Boolean {
        val cleanSender = sender.trim()
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) {
            onComplete?.invoke()
            return false
        }
        if (SmsPolicyHelper.isMarketing(cleanBody)) {
            onComplete?.invoke()
            return false
        }
        val isOtp = SmsPolicyHelper.isVerificationCode(cleanBody)
        val payload = JSONObject()
            .put("kind", "sms")
            .put("sender", cleanSender)
            .put("timestampMs", timestampMs)
            .put("body", cleanBody)
            .put("isVerificationCode", isOtp)
            .put("allowLongTermMemory", !isOtp)

        enqueuePost(payload, onComplete)
        return true
    }

    /** 推送「收到白名单应用通知」事件。 */
    fun pushNotification(
        packageName: String,
        appName: String,
        timestampMs: Long,
        title: String,
        text: String,
        key: String = "",
    ): Boolean {
        val cleanPkg = packageName.trim()
        val cleanTitle = title.trim()
        val cleanText = text.trim()
        if (cleanPkg.isEmpty() || (cleanTitle.isEmpty() && cleanText.isEmpty())) return false
        val payload = JSONObject()
            .put("kind", "notification")
            .put("packageName", cleanPkg)
            .put("appName", appName.trim().ifEmpty { cleanPkg })
            .put("timestampMs", timestampMs)
            .put("title", cleanTitle)
            .put("text", cleanText)
            .put("key", key)

        enqueuePost(payload, null)
        return true
    }

    private fun enqueuePost(payload: JSONObject, onComplete: (() -> Unit)?) {
        executor.execute {
            try {
                postJson(ingestUrl, payload.toString())
            } catch (t: Throwable) {
                runCatching { Log.d(TAG, "Event ingest skipped (engine not ready): ${t.message}") }
            } finally {
                onComplete?.invoke()
            }
        }
    }

    internal fun postJson(targetUrl: String, jsonBody: String): Int {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 1500
            readTimeout = 2000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}
