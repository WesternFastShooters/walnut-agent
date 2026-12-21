package ai.walnut.app.settings

import ai.walnut.app.ambient.AmbientEventOutbox
import ai.walnut.app.phone.SmsPolicyHelper
import ai.walnut.app.runtime.WalnutRuntimeController
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 统一事件上行转发器：将底层事件源
 * （1. 收到新短信；2. 收到白名单应用通知；3. 听你所听环境语音）推送至机内 Node 引擎 `POST /api/events/ingest`。
 */
object WalnutEventForwarder {
    private const val TAG = "WalnutEventForwarder"
    private const val DEFAULT_INGEST_URL = "http://127.0.0.1:8787/api/events/ingest"

    @Volatile
    var ingestUrl: String = DEFAULT_INGEST_URL

    private val ambientDedup = AmbientSpeechDedup(windowMs = 2_000L)

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "walnut-event-forwarder").apply { isDaemon = true }
    }
    private val ambientOutbox = AmbientEventOutbox()
    private val outboxSeq = AtomicLong(0L)
    @Volatile
    private var retryFuture: ScheduledFuture<*>? = null

    /** 推送「收到新短信」事件；营销短信本地拦截，验证码标记绝不入长期记忆。 */
    fun pushSms(
        sender: String,
        timestampMs: Long,
        body: String,
        onComplete: (() -> Unit)? = null,
        context: Context? = null,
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

        enqueuePost(context = context, payload = payload, onComplete = onComplete)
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
        context: Context? = null,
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

        enqueuePost(context = context, payload = payload, onComplete = null)
        return true
    }

    /** 推送「听你所听（环境语音转写）」事件；噪声与短窗重复在端侧先拦截，投递走可靠重试队列。 */
    fun pushAmbientSpeech(
        text: String,
        timestampMs: Long = System.currentTimeMillis(),
        durationMs: Long = 0L,
        confidence: Float? = null,
        speaker: String = "unknown",
        speakerLabel: String? = null,
        speakerNote: String? = null,
        speakerScore: Float? = null,
        clientEventId: String? = null,
        source: String = "phone_mic",
        sessionId: String = AmbientSpeechPolicy.currentSessionId(timestampMs),
        onComplete: (() -> Unit)? = null,
    ): Boolean {
        val payload = AmbientSpeechPolicy.buildPayload(
            text = text,
            timestampMs = timestampMs,
            durationMs = durationMs,
            confidence = confidence,
            speaker = speaker,
            speakerLabel = speakerLabel,
            speakerNote = speakerNote,
            speakerScore = speakerScore,
            clientEventId = clientEventId,
            source = source,
            sessionId = sessionId,
        ) ?: run {
            onComplete?.invoke()
            return false
        }
        if (!ambientDedup.shouldAccept(payload.optString("text"), timestampMs)) {
            onComplete?.invoke()
            return false
        }
        val id = payload.optString("clientEventId").ifBlank { "amb-$timestampMs" }
        ambientOutbox.enqueue(id = id, jsonBody = payload.toString(), createdAtMs = timestampMs)
        scheduleOutboxFlush(delayMs = 0L, onComplete = onComplete)
        return true
    }

    /** 引擎恢复就绪时立即触发一次积压事件（环境语音 / 短信 / 通知）补发。 */
    fun flushPendingEvents(context: Context? = null) {
        @Suppress("UNUSED_VARIABLE")
        val appContext = context?.applicationContext
        ambientOutbox.forceRetryNow()
        scheduleOutboxFlush(delayMs = 0L, onComplete = null)
    }

    /** 引擎恢复就绪时立即触发一次积压语音事件补发（Spec 7.2 / 7.3）。 */
    fun flushAmbientOutbox() {
        flushPendingEvents(context = null)
    }

    fun pendingAmbientOutboxCount(): Int = ambientOutbox.size()

    private fun scheduleOutboxFlush(delayMs: Long, onComplete: (() -> Unit)?) {
        executor.schedule({
            try {
                drainOutboxNow()
            } finally {
                onComplete?.invoke()
            }
        }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }

    private fun drainOutboxNow() {
        try {
            ambientOutbox.flush { item ->
                val code = postJson(ingestUrl, item.jsonBody)
                code in 200..299
            }
            if (ambientOutbox.size() > 0) {
                scheduleOutboxRetry()
            }
        } catch (t: Throwable) {
            runCatching { Log.d(TAG, "Event outbox flush deferred: ${t.message}") }
        }
    }

    private fun scheduleOutboxRetry() {
        val waitMs = ambientOutbox.nextRetryDelayMs()
            .coerceAtLeast(AmbientEventOutbox.DEFAULT_BASE_BACKOFF_MS)
        retryFuture?.cancel(false)
        retryFuture = executor.schedule(
            { scheduleOutboxFlush(delayMs = 0L, onComplete = null) },
            waitMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun buildOutboxEventId(kind: String, payload: JSONObject, timestampMs: Long): String {
        val explicitId = payload.optString("clientEventId").ifBlank { payload.optString("key") }
        val seq = outboxSeq.incrementAndGet()
        return if (explicitId.isNotBlank()) "$kind-$explicitId-$seq" else "$kind-$timestampMs-$seq"
    }

    /** 推送本人本地转写文字（只插入社交前台文本上下文，不上传音频）。 */
    fun pushSelfSpeech(
        text: String,
        startedMs: Long,
        endedMs: Long,
        durationMs: Long = (endedMs - startedMs).coerceAtLeast(0L),
        confidence: Float? = null,
        clientEventId: String? = null,
        onComplete: (() -> Unit)? = null,
    ): Boolean {
        val payload = AmbientSpeechPolicy.buildSelfSpeechPayload(
            text = text,
            startedMs = startedMs,
            endedMs = endedMs,
            durationMs = durationMs,
            confidence = confidence,
            clientEventId = clientEventId,
        ) ?: run {
            onComplete?.invoke()
            return false
        }
        // 不上传音频，也不进入长期记忆；直接投递，失败不落 outbox
        enqueuePost(context = null, payload = payload.put("allowLongTermMemory", false), onComplete = onComplete)
        return true
    }

    /** 将三态模式「关闭 / 被动监听 / 主动响应」同步到机内引擎 `POST /api/ambient/mode`。 */
    fun syncAmbientMode(mode: AmbientMode, onComplete: (() -> Unit)? = null, enabled: Boolean = true) {
        val target = resolveEngineEndpoint("/api/ambient/mode")
        val wire = if (!enabled) "off" else mode.wireValue
        val body = JSONObject().put("mode", wire).toString()
        executor.execute {
            try {
                postJson(target, body)
            } catch (t: Throwable) {
                runCatching { Log.d(TAG, "Ambient mode sync skipped (engine not ready): ${t.message}") }
            } finally {
                onComplete?.invoke()
            }
        }
    }

    internal fun resetAmbientDedupForTest() {
        ambientDedup.clear()
        ambientOutbox.clear()
    }

    internal fun resolveEngineEndpoint(path: String): String {
        val base = ingestUrl.substringBefore("/api/events/ingest").trimEnd('/')
        return "$base$path"
    }

    private fun enqueuePost(payload: JSONObject, onComplete: (() -> Unit)?) {
        enqueuePost(context = null, payload = payload, onComplete = onComplete)
    }

    private fun enqueuePost(
        context: Context?,
        payload: JSONObject,
        onComplete: (() -> Unit)? = null,
    ) {
        val body = payload.toString()
        val kind = payload.optString("kind", "event").ifBlank { "event" }
        val allowOutbox = payload.optBoolean("allowLongTermMemory", true)
        val timestampMs = payload.optLong("timestampMs", 0L).takeIf { it > 0L }
            ?: System.currentTimeMillis()
        @Suppress("UNUSED_VARIABLE")
        val appContext = context?.applicationContext
        executor.execute {
            try {
                var delivered = false
                try {
                    val code = postJson(ingestUrl, body)
                    delivered = code in 200..299
                    if (!delivered) {
                        runCatching { Log.d(TAG, "Event ingest returned HTTP $code for kind=$kind") }
                    }
                } catch (t: Throwable) {
                    runCatching { Log.d(TAG, "Event ingest failed (engine not ready): ${t.message}") }
                }

                if (delivered) {
                    if (ambientOutbox.size() > 0) {
                        ambientOutbox.forceRetryNow()
                        drainOutboxNow()
                    }
                } else if (allowOutbox) {
                    val id = buildOutboxEventId(kind, payload, timestampMs)
                    ambientOutbox.enqueue(id = id, jsonBody = body, createdAtMs = timestampMs)
                    scheduleOutboxRetry()
                } else {
                    runCatching { Log.d(TAG, "Skip outbox enqueue for sensitive event kind=$kind") }
                }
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
            val token = WalnutRuntimeController.apiToken().trim()
            if (token.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}
