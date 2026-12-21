package ai.walnut.app.phone

import ai.walnut.app.MainActivity
import ai.walnut.app.phone.core.PhoneSecurityAudit
import ai.walnut.app.sandbox.WalnutSandboxEnv
import ai.walnut.app.settings.WalnutVaultCrypto
import ai.walnut.app.sandbox.PrivacyTaintRegistry
import ai.walnut.app.sandbox.SandboxError
import ai.walnut.app.settings.DeliveryDecision
import ai.walnut.app.settings.WalnutNotifications
import ai.walnut.app.settings.WalnutPreferences
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Walnut 本地 Android Phone Bridge HTTP 服务（仅绑定 127.0.0.1 临时端口，Bearer Token 强鉴权）：
 * - 直接将 `/tool` 路由到移植自 Mika Agent 的 [WalnutMikaPhoneEngine]（独立 VirtualDisplay、
 *   [Ai/AndroidScreen]、ML Kit OCR、开屏广告跳过与不可逆操作安全检查）；
 * - 通过 [WalnutBubbleGate] + [WalnutPreviewTap] 将确认卡、人工接管、实时状态与虚拟屏画面
 *   无缝桥接到 Walnut 待办任务的全屏实时画面，绝不绘制悬浮球/胶囊；
 * - 保留 `/health`、`/state`、`/frame`、`/tool`、`/stop` HTTP 契约；`/confirm`、`/resume` 路由保留但一律 403：
 *   桥 token 会注入 Node 运行时环境，确认/恢复只能由 App 进程内的用户界面直接调用 [WalnutBubbleGate]。
 */
class PhoneBridgeServer private constructor(
    private val context: Context?,
    private val env: WalnutPhoneEnv?,
    private val previewTap: WalnutPreviewTap,
    private val sandboxEnv: WalnutSandboxEnv?,
    private val screenWorker: SerialWorker,
    private val defaultBudgetMs: Long,
    private val runBudgetMs: Long,
    private val maxTotalMs: Long,
    private val queueTimeoutMs: Long,
    private val handoffTimeoutMs: Long,
    private val testBubbleGate: WalnutBubbleGate?,
    private val testToolExecutor: ((String, String, JSONObject) -> ToolOutput)?,
    private val testHandoffPreparer: ((String) -> Unit)?,
    private val testHandoffCompleter: ((String) -> ToolOutput)?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    constructor(
        context: Context,
        env: WalnutPhoneEnv = WalnutPhoneEnv(context),
        previewTap: WalnutPreviewTap = WalnutPreviewTap.shared,
        sandboxEnv: WalnutSandboxEnv = WalnutSandboxEnv.get(context),
    ) : this(
        context = context,
        env = env,
        previewTap = previewTap,
        sandboxEnv = sandboxEnv,
        screenWorker = SerialWorker("walnut-phone"),
        defaultBudgetMs = DEFAULT_SCREEN_BUDGET_MS,
        runBudgetMs = RUN_SCREEN_BUDGET_MS,
        maxTotalMs = MAX_SCREEN_TOTAL_MS,
        queueTimeoutMs = SCREEN_QUEUE_TIMEOUT_MS,
        handoffTimeoutMs = HANDOFF_TIMEOUT_MS,
        testBubbleGate = null,
        testToolExecutor = null,
        testHandoffPreparer = null,
        testHandoffCompleter = null,
        marker = Unit,
    )

    /** Internal constructor for JVM unit tests exercising sandbox HTTP routes over real loopback HTTP. */
    internal constructor(sandboxEnv: WalnutSandboxEnv) : this(
        context = null,
        env = null,
        previewTap = WalnutPreviewTap.shared,
        sandboxEnv = sandboxEnv,
        screenWorker = SerialWorker("walnut-phone"),
        defaultBudgetMs = DEFAULT_SCREEN_BUDGET_MS,
        runBudgetMs = RUN_SCREEN_BUDGET_MS,
        maxTotalMs = MAX_SCREEN_TOTAL_MS,
        queueTimeoutMs = SCREEN_QUEUE_TIMEOUT_MS,
        handoffTimeoutMs = HANDOFF_TIMEOUT_MS,
        testBubbleGate = null,
        testToolExecutor = null,
        testHandoffPreparer = null,
        testHandoffCompleter = null,
        marker = Unit,
    )

    /** Internal constructor for JVM unit tests exercising phone HTTP routes (e.g. the forbidden `/confirm`). */
    internal constructor() : this(
        context = null,
        env = null,
        previewTap = WalnutPreviewTap.shared,
        sandboxEnv = null,
        screenWorker = SerialWorker("walnut-phone"),
        defaultBudgetMs = DEFAULT_SCREEN_BUDGET_MS,
        runBudgetMs = RUN_SCREEN_BUDGET_MS,
        maxTotalMs = MAX_SCREEN_TOTAL_MS,
        queueTimeoutMs = SCREEN_QUEUE_TIMEOUT_MS,
        handoffTimeoutMs = HANDOFF_TIMEOUT_MS,
        testBubbleGate = null,
        testToolExecutor = null,
        testHandoffPreparer = null,
        testHandoffCompleter = null,
        marker = Unit,
    )

    /** Internal constructor for JVM unit tests exercising `/tool` and `/stop` concurrency over real loopback HTTP. */
    internal constructor(
        bubbleGate: WalnutBubbleGate,
        screenWorker: SerialWorker = SerialWorker("walnut-phone-test"),
        defaultBudgetMs: Long = DEFAULT_SCREEN_BUDGET_MS,
        runBudgetMs: Long = RUN_SCREEN_BUDGET_MS,
        maxTotalMs: Long = MAX_SCREEN_TOTAL_MS,
        queueTimeoutMs: Long = SCREEN_QUEUE_TIMEOUT_MS,
        toolExecutor: (taskId: String, canonicalTool: String, argsJson: JSONObject) -> ToolOutput,
    ) : this(
        context = null,
        env = null,
        previewTap = WalnutPreviewTap.shared,
        sandboxEnv = null,
        screenWorker = screenWorker,
        defaultBudgetMs = defaultBudgetMs,
        runBudgetMs = runBudgetMs,
        maxTotalMs = maxTotalMs,
        queueTimeoutMs = queueTimeoutMs,
        handoffTimeoutMs = HANDOFF_TIMEOUT_MS,
        testBubbleGate = bubbleGate,
        testToolExecutor = toolExecutor,
        testHandoffPreparer = null,
        testHandoffCompleter = null,
        marker = Unit,
    )

    /** Internal constructor for JVM unit tests exercising 3-phase handoff release over real loopback HTTP. */
    internal constructor(
        bubbleGate: WalnutBubbleGate,
        screenWorker: SerialWorker = SerialWorker("walnut-phone-test"),
        defaultBudgetMs: Long = DEFAULT_SCREEN_BUDGET_MS,
        runBudgetMs: Long = RUN_SCREEN_BUDGET_MS,
        maxTotalMs: Long = MAX_SCREEN_TOTAL_MS,
        queueTimeoutMs: Long = SCREEN_QUEUE_TIMEOUT_MS,
        handoffTimeoutMs: Long = HANDOFF_TIMEOUT_MS,
        handoffPreparer: (taskId: String) -> Unit,
        handoffCompleter: (taskId: String) -> ToolOutput,
        toolExecutor: (taskId: String, canonicalTool: String, argsJson: JSONObject) -> ToolOutput,
    ) : this(
        context = null,
        env = null,
        previewTap = WalnutPreviewTap.shared,
        sandboxEnv = null,
        screenWorker = screenWorker,
        defaultBudgetMs = defaultBudgetMs,
        runBudgetMs = runBudgetMs,
        maxTotalMs = maxTotalMs,
        queueTimeoutMs = queueTimeoutMs,
        handoffTimeoutMs = handoffTimeoutMs,
        testBubbleGate = bubbleGate,
        testToolExecutor = toolExecutor,
        testHandoffPreparer = handoffPreparer,
        testHandoffCompleter = handoffCompleter,
        marker = Unit,
    )

    init {
        // 首次构造即开始监听亮屏/解锁事件；拿不到 context（JVM 单测）时静默降级
        context?.let { WalnutDeviceStateTracker.attach(it) }
    }
    companion object {
        private const val TAG = "WalnutPhoneBridge"
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val ATTENTION_CHANNEL_ID = "walnut_phone_attention"
        private const val ATTENTION_NOTIF_BASE_ID = 9200
        internal const val DEFAULT_SCREEN_BUDGET_MS = 60_000L
        internal const val RUN_SCREEN_BUDGET_MS = 120_000L
        internal const val MAX_SCREEN_TOTAL_MS = 600_000L
        internal const val SCREEN_QUEUE_TIMEOUT_MS = 5_000L
        internal const val HANDOFF_TIMEOUT_MS = 600_000L

        private val NON_SCREEN_TOOLS = setOf(
            PhoneToolCatalog.APPS,
            PhoneToolCatalog.NOTIFY,
            PhoneToolCatalog.CLIPBOARD,
            PhoneToolCatalog.CALENDAR_LIST,
            PhoneToolCatalog.ANDROID_SHELL,
        )

        private val SCREEN_CAPTURING_TOOLS = setOf(
            PhoneToolCatalog.OPEN,
            PhoneToolCatalog.SCREEN,
            PhoneToolCatalog.COLLECT,
            PhoneToolCatalog.TAP,
            PhoneToolCatalog.TYPE,
            PhoneToolCatalog.SCROLL,
            PhoneToolCatalog.KEY,
            PhoneToolCatalog.TAP_XY,
            PhoneToolCatalog.RUN,
            PhoneToolCatalog.HANDOFF,
        )

        private val NATIVE_GATED_TOOLS = setOf("photos_recent", "photo_view", "sms_list", "contacts_search", "call_log", "location", "system_state")

        private fun generateRandomHexToken(byteCount: Int = 32): String {
            val bytes = ByteArray(byteCount)
            SecureRandom().nextBytes(bytes)
            val sb = StringBuilder(byteCount * 2)
            for (b in bytes) sb.append(String.format("%02x", b))
            return sb.toString()
        }

        internal fun canonicalToolName(raw: String): String = when (val name = raw.trim().lowercase()) {
            "phone_apps", "apps" -> PhoneToolCatalog.APPS
            "phone_open", "open" -> PhoneToolCatalog.OPEN
            "phone_intent", "intent" -> PhoneToolCatalog.INTENT
            "phone_calendar_list", "calendar_list" -> PhoneToolCatalog.CALENDAR_LIST
            "phone_notify", "notify" -> PhoneToolCatalog.NOTIFY
            "phone_clipboard", "clipboard" -> PhoneToolCatalog.CLIPBOARD
            "phone_screen", "screen" -> PhoneToolCatalog.SCREEN
            "phone_collect", "collect" -> PhoneToolCatalog.COLLECT
            "phone_tap", "tap" -> PhoneToolCatalog.TAP
            "phone_type", "type" -> PhoneToolCatalog.TYPE
            "phone_scroll", "scroll" -> PhoneToolCatalog.SCROLL
            "phone_key", "key" -> PhoneToolCatalog.KEY
            "phone_tap_xy", "tap_xy" -> PhoneToolCatalog.TAP_XY
            "phone_run", "run" -> PhoneToolCatalog.RUN
            "phone_handoff", "handoff" -> PhoneToolCatalog.HANDOFF
            "phone_android_shell", "android_shell" -> PhoneToolCatalog.ANDROID_SHELL
            "phone_photos_recent", "photos_recent" -> "photos_recent"
            "phone_photo_view", "photo_view" -> "photo_view"
            "phone_sms_list", "sms_list" -> "sms_list"
            "phone_contacts_search", "contacts_search" -> "contacts_search"
            "phone_call_log", "call_log" -> "call_log"
            "phone_location", "location" -> "location"
            "phone_system_state", "system_state" -> "system_state"
            "phone_recorder", "recorder" -> "recorder"
            else -> name
        }

        private fun valueToJson(raw: Any?): Any = when (raw) {
            null -> JSONObject.NULL
            is JSONObject, is JSONArray, is Boolean, is Int, is Long, is Double, is Float, is String -> raw
            is Number -> raw.toDouble()
            is Map<*, *> -> JSONObject().apply {
                for ((k, v) in raw) {
                    if (k != null) put(k.toString(), valueToJson(v))
                }
            }
            is Iterable<*> -> JSONArray().apply {
                for (item in raw) put(valueToJson(item))
            }
            is Array<*> -> JSONArray().apply {
                for (item in raw) put(valueToJson(item))
            }
            else -> raw.toString()
        }

        private fun jsonToValue(raw: Any?): Any? = when (raw) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                val map = LinkedHashMap<String, Any?>(raw.length())
                val keys = raw.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = jsonToValue(raw.opt(k))
                }
                map
            }
            is JSONArray -> {
                val list = ArrayList<Any?>(raw.length())
                for (i in 0 until raw.length()) list.add(jsonToValue(raw.opt(i)))
                list
            }
            is Int -> raw.toLong()
            is Long, is Double, is Boolean, is String -> raw
            is Number -> raw.toDouble()
            else -> raw.toString()
        }

        private fun toConditionMap(raw: Any?): Any? = when (raw) {
            is String -> {
                val s = raw.trim()
                if (s.isEmpty()) null else linkedMapOf("exists" to linkedMapOf("text" to s))
            }
            else -> raw
        }

        private fun toSelectorMap(raw: Any?, fallbackScreen: String?): Any? = when (raw) {
            is String -> {
                val s = raw.trim()
                val num = s.removePrefix("#").toIntOrNull()
                when {
                    s.isEmpty() -> null
                    num != null && !fallbackScreen.isNullOrBlank() ->
                        linkedMapOf("screen" to fallbackScreen, "id" to num.toLong())
                    else -> linkedMapOf("text" to s)
                }
            }
            else -> raw
        }

        /**
         * Normalizes Walnut tool payloads (supporting both full DSH-Go canonical parameters and
         * earlier Walnut shorthand aliases) into the exact `Map<String, Any?>` that DSH-Go's
         * [PhoneCore.call] expects.
         */
        internal fun normalizeArgsForCore(
            canonicalTool: String,
            argsJson: JSONObject,
            latestScreenId: String? = null,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
            defaultBackground: Boolean = false,
        ): Map<String, Any?> {
            @Suppress("UNCHECKED_CAST")
            val raw = (jsonToValue(argsJson) as? MutableMap<String, Any?>) ?: LinkedHashMap()
            return when (canonicalTool) {
                PhoneToolCatalog.OPEN -> {
                    val out = LinkedHashMap<String, Any?>(raw)
                    val appArg = (raw["app"] as? String)?.trim().orEmpty()
                    val urlArg = (raw["url"] as? String)?.trim().orEmpty()
                    if (defaultBackground && raw["background"] == null && appArg.isNotEmpty() && urlArg.isEmpty()) {
                        out["background"] = true
                    }
                    out
                }

                PhoneToolCatalog.SCREEN -> {
                    val out = LinkedHashMap<String, Any?>()
                    when (val d = raw["detail"]) {
                        is Boolean -> out["detail"] = d
                        is String -> out["detail"] = d.equals("full", ignoreCase = true) || d.equals("true", ignoreCase = true)
                    }
                    when (val img = raw["image"]) {
                        is Boolean -> out["image"] = img
                    }
                    when (val bg = raw["background"]) {
                        is Boolean -> out["background"] = bg
                        null -> if (defaultBackground) out["background"] = true
                    }
                    out
                }

                PhoneToolCatalog.KEY -> {
                    val out = LinkedHashMap<String, Any?>(raw)
                    val screenArg = (raw["screen"] as? String)?.trim().orEmpty()
                    if (defaultBackground && screenArg.isEmpty() && !latestScreenId.isNullOrBlank() && latestScreenId.startsWith("b")) {
                        out["screen"] = latestScreenId
                    }
                    out
                }

                PhoneToolCatalog.CALENDAR_LIST -> {
                    val out = LinkedHashMap<String, Any?>()
                    val today = LocalDate.now(zone)
                    val startRaw = (raw["start_date"] as? String)?.trim()?.take(10).orEmpty()
                    val endRaw = (raw["end_date"] as? String)?.trim()?.take(10).orEmpty()
                    val start = startRaw.ifEmpty { today.toString() }
                    val end = endRaw.ifEmpty {
                        runCatching { LocalDate.parse(start).plusDays(7).toString() }
                            .getOrDefault(today.plusDays(7).toString())
                    }
                    out["start_date"] = start
                    out["end_date"] = end
                    out
                }

                PhoneToolCatalog.INTENT -> {
                    val out = LinkedHashMap<String, Any?>()
                    val kind = (raw["kind"] as? String)?.trim().orEmpty()
                    if (kind.isNotEmpty()) out["kind"] = kind
                    for ((k, v) in raw) {
                        if (v == null || k == "kind") continue
                        when (k) {
                            "phone" -> out.putIfAbsent("number", v)
                            "start_time" -> out.putIfAbsent("begin", v)
                            "end_time" -> out.putIfAbsent("end", v)
                            "setting" -> {
                                val mapped = when (v.toString().trim().lowercase()) {
                                    "main", "settings" -> "home"
                                    "app" -> "app_notifications"
                                    else -> v.toString().trim().lowercase()
                                }
                                out.putIfAbsent("page", mapped)
                            }
                            "title" -> {
                                if (kind == "alarm" || kind == "timer" || kind == "alarm_dismiss" || kind == "timer_dismiss") {
                                    out.putIfAbsent("message", v)
                                } else {
                                    out["title"] = v
                                }
                            }
                            "body" -> {
                                if (kind == "email_draft") out.putIfAbsent("text", v) else out[k] = v
                            }
                            else -> out[k] = v
                        }
                    }
                    out
                }

                PhoneToolCatalog.RUN -> {
                    val out = LinkedHashMap<String, Any?>()
                    val explicitScreen = (raw["screen"] as? String)?.trim()?.ifEmpty { null }
                    if (explicitScreen != null) {
                        out["screen"] = explicitScreen
                    } else if (defaultBackground) {
                        out["screen"] = "background"
                    }
                    val rawSteps = raw["steps"] as? List<*>
                    if (rawSteps != null) {
                        val normalizedSteps = ArrayList<Map<String, Any?>>(rawSteps.size)
                        for (item in rawSteps) {
                            val stepMap = (item as? Map<*, *>) ?: continue
                            val s = LinkedHashMap<String, Any?>()
                            for ((sk, sv) in stepMap) {
                                val key = sk?.toString() ?: continue
                                if (sv == null) continue
                                when (key) {
                                    "on" -> toSelectorMap(sv, latestScreenId)?.let { s["on"] = it }
                                    "until" -> {
                                        val doName = stepMap["do"]?.toString()?.lowercase()
                                        if (doName == "collect") s["until"] = sv
                                        else toConditionMap(sv)?.let { s["until"] = it }
                                    }
                                    "expect" -> toConditionMap(sv)?.let { s["expect"] = it }
                                    else -> s[key] = sv
                                }
                            }
                            normalizedSteps.add(s)
                        }
                        out["steps"] = normalizedSteps
                    }
                    out
                }

                else -> raw
            }
        }
    }

    val token: String = generateRandomHexToken(32)

    @Volatile
    var port: Int = -1
        private set

    val baseUrl: String
        get() = if (port > 0) "http://127.0.0.1:$port" else ""

    private val running = AtomicBoolean(false)
    private val taskStates = ConcurrentHashMap<String, PhoneLiveState>()
    private val nativeCapabilities: PhoneNativeCapabilities? = context?.let { PhoneNativeCapabilities(it) }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Synchronized
    fun start() {
        if (running.get()) return
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        running.set(true)
        if (context != null && env != null) {
            attachAttentionNotifier()
        }
        val pool = Executors.newFixedThreadPool(16) { r ->
            Thread(r, "walnut-phone-bridge-worker").apply { isDaemon = true }
        }
        executor = pool

        acceptThread = Thread({
            safeLogI("PhoneBridgeServer listening on 127.0.0.1:$port")
            while (running.get() && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (t: Throwable) {
                    if (!running.get() || ss.isClosed) {
                        if (running.get()) {
                            running.set(false)
                            port = 0
                        }
                        break
                    }
                    safeLogE("PhoneBridgeServer accept error", t)
                    continue
                }
                try {
                    pool.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
            if (ss.isClosed && running.get()) {
                running.set(false)
                port = 0
            }
        }, "walnut-phone-bridge-accept").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        env?.bubbleGate?.attentionListener = null
        screenWorker.shutdown()
        env?.shutdown()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
        port = -1
        safeLogI("PhoneBridgeServer stopped")
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogE(msg: String, t: Throwable) {
        runCatching { Log.e(TAG, msg, t) }
    }

    private fun attachAttentionNotifier() {
        val phoneEnv = env ?: return
        ensureAttentionNotificationChannel()
        phoneEnv.bubbleGate.attentionListener = object : WalnutBubbleGate.AttentionListener {
            override fun onConfirmationRequested(prompt: PendingConfirmation) {
                if (isAppInForeground()) return
                val appLabel = prompt.appName.ifBlank { "当前应用" }
                val summary = "$appLabel：${prompt.reason.ifBlank { prompt.action }}"
                postAttentionNotification(
                    taskId = prompt.taskId,
                    title = "需要你确认敏感操作",
                    body = "$summary（点此返回气泡拍板）",
                )
            }

            override fun onHandoffRequested(taskId: String, reason: String) {
                if (isAppInForeground()) return
                postAttentionNotification(
                    taskId = taskId,
                    title = "等待你人工接管",
                    body = reason.ifBlank { "请完成当前隐私操作后返回应用继续" },
                )
            }

            override fun onAttentionCleared(taskId: String) {
                cancelAttentionNotification(taskId)
            }

            override fun onStatusChanged(taskId: String, statusText: String?) {
                if (taskId.isNotBlank() && !statusText.isNullOrBlank()) {
                    updateTaskState(taskId, currentAction = statusText)
                }
            }
        }
    }

    private fun isAppInForeground(): Boolean = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    private fun ensureAttentionNotificationChannel() {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                val ch = NotificationChannel(
                    ATTENTION_CHANNEL_ID,
                    "手机操控安全确认",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "后台控屏触发敏感操作或人工接管时的高优先级强提醒"
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun notifIdForTask(taskId: String): Int =
        ATTENTION_NOTIF_BASE_ID + (taskId.hashCode() and 0x3FF)

    private fun postAttentionNotification(taskId: String, title: String, body: String) {
        val ctx = context ?: return
        val decision = WalnutNotifications.checkDelivery(ctx)
        if (decision != DeliveryDecision.Allowed) {
            safeLogI("Skip attention notification for task=$taskId ($decision)")
            return
        }
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("walnut_phone_task_id", taskId)
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val contentIntent = PendingIntent.getActivity(ctx, notifIdForTask(taskId), openIntent, pendingFlags)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, ATTENTION_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_ALL)
            }
            val notif = builder
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .build()
            nm.notify(notifIdForTask(taskId), notif)
        }.onFailure { err ->
            Log.w(TAG, "Unable to post attention notification: ${err.message}")
        }
    }

    private fun cancelAttentionNotification(taskId: String) {
        val ctx = context ?: return
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(notifIdForTask(taskId))
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 180_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val request = readHttpRequest(input) ?: return
            if (!isAuthorized(request.headers["authorization"])) {
                writeJson(output, 401, JSONObject().put("ok", false).put("error", "Unauthorized"))
                return
            }

            try {
                route(request, output)
            } catch (e: SandboxError) {
                writeJson(
                    output,
                    400,
                    JSONObject()
                        .put("ok", false)
                        .put("error", e.code)
                        .put("message", e.message ?: e.code)
                        .put("recoverable", e.recoverable),
                )
            } catch (t: Throwable) {
                safeLogE("Error handling ${request.method} ${request.path}", t)
                writeJson(
                    output,
                    500,
                    JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName),
                )
            }
        }
    }

    private fun route(req: HttpRequest, output: OutputStream) {
        val taskIdQuery = req.query["taskId"].orEmpty()

        when {
            req.method == "POST" && req.path == "/vault/encrypt" -> {
                val json = parseJsonBody(req.body)
                if (!json.has("plaintext")) {
                    writeJson(output, 400, JSONObject().put("ok", false).put("error", "plaintext is required"))
                    return
                }
                val plaintext = json.optString("plaintext", "")
                val result = runCatching { WalnutVaultCrypto.encrypt(plaintext) }.getOrElse { err ->
                    writeJson(output, 500, JSONObject().put("ok", false).put("error", err.message ?: "vault_encrypt_failed"))
                    return
                }
                writeJson(output, 200, result)
            }

            req.method == "POST" && req.path == "/vault/decrypt" -> {
                val json = parseJsonBody(req.body)
                val iv = json.optString("iv", "")
                val ciphertext = json.optString("ciphertext", "")
                val tag = json.optString("tag", "")
                if (iv.isBlank() || ciphertext.isBlank() || tag.isBlank()) {
                    writeJson(output, 400, JSONObject().put("ok", false).put("error", "iv, ciphertext and tag are required"))
                    return
                }
                val plaintext = runCatching { WalnutVaultCrypto.decrypt(iv, ciphertext, tag) }.getOrElse { err ->
                    writeJson(output, 500, JSONObject().put("ok", false).put("error", err.message ?: "vault_decrypt_failed"))
                    return
                }
                writeJson(output, 200, JSONObject().put("ok", true).put("plaintext", plaintext))
            }

            req.method == "GET" && req.path == "/sandbox/status" -> {
                val sb = requireSandboxEnv()
                writeJson(output, 200, sb.status())
            }

            req.method == "POST" && req.path == "/sandbox/prepare" -> {
                val sb = requireSandboxEnv()
                val json = parseJsonBody(req.body)
                val waitMs = json.optLong("waitMs", json.optLong("wait_ms", 0L)).coerceAtLeast(0L)
                writeJson(output, 200, sb.prepare(waitMs))
            }

            req.method == "GET" && req.path == "/sandbox/workspace" -> {
                val sb = requireSandboxEnv()
                val key = req.query["key"].orEmpty().ifBlank { "default" }
                writeJson(output, 200, sb.workspaceInfo(key))
            }

            req.method == "POST" && req.path == "/sandbox/exec" -> {
                val sb = requireSandboxEnv()
                val json = parseJsonBody(req.body)
                val workspaceKey = json.optString("workspaceKey", json.optString("workspace_key", "")).trim().ifEmpty { "default" }
                val command = json.optString("command", "")
                if (command.isBlank()) {
                    writeJson(output, 400, JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "command is required"))
                    return
                }
                val timeoutMs = json.optLong("timeoutMs", json.optLong("timeout_ms", 30_000L))
                val allowNetwork = json.optBoolean("allowNetwork", json.optBoolean("allow_network", false))
                val cwd = json.optString("cwd", "").trim().ifEmpty { null }
                val extraEnv = LinkedHashMap<String, String>()
                json.optJSONObject("env")?.let { envObj ->
                    val keys = envObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!envObj.isNull(k)) extraEnv[k] = envObj.optString(k, "")
                    }
                }
                val res = sb.exec(
                    workspaceKey = workspaceKey,
                    command = command,
                    timeoutMs = timeoutMs,
                    allowNetwork = allowNetwork,
                    cwd = cwd,
                    env = extraEnv,
                )
                writeJson(output, 200, res)
            }

            req.method == "POST" && req.path == "/sandbox/export" -> {
                val sb = requireSandboxEnv()
                val json = parseJsonBody(req.body)
                val workspaceKey = json.optString("workspaceKey", json.optString("workspace_key", "")).trim().ifEmpty { "default" }
                val relativePath = json.optString("relativePath", json.optString("relative_path", json.optString("path", ""))).trim()
                if (relativePath.isEmpty()) {
                    writeJson(output, 400, JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "relativePath is required"))
                    return
                }
                val name = json.optString("name", "").trim().ifEmpty { null }
                val res = sb.exportFile(workspaceKey, relativePath, name)
                writeJson(output, 200, res)
            }

            req.method == "POST" && req.path == "/sandbox/cleanup" -> {
                val sb = requireSandboxEnv()
                val json = parseJsonBody(req.body)
                val workspaceKey = json.optString("workspaceKey", json.optString("workspace_key", "")).trim()
                if (workspaceKey.isEmpty()) {
                    writeJson(output, 400, JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "workspaceKey is required"))
                    return
                }
                writeJson(output, 200, sb.cleanupWorkspace(workspaceKey))
            }

            req.method == "GET" && req.path == "/health" -> {
                val phoneEnv = env
                val bg = phoneEnv?.backgroundStatus().orEmpty()
                val a11yReady = phoneEnv?.isA11yConnected() == true
                val body = JSONObject().apply {
                    put("ok", true)
                    put("screenMode", if (bg["ready"] == true) ScreenMode.VIRTUAL.wireName else ScreenMode.MAIN.wireName)
                    put("a11yReady", a11yReady)
                    put("a11yState", if (a11yReady) "connected" else "unavailable")
                    put("backgroundReady", bg["ready"] == true)
                    put("backgroundBackend", bg["backend"] ?: "unavailable")
                    put("sandboxReady", sandboxEnv?.status()?.optBoolean("ready", false) == true)
                    put("port", port)
                }
                writeJson(output, 200, body)
            }

            req.method == "GET" && req.path == "/background/status" -> {
                val phoneEnv = requirePhoneEnv()
                val bg = phoneEnv.backgroundStatus()
                val sh = phoneEnv.shellStatus()
                val body = JSONObject().apply {
                    put("ok", true)
                    put("ready", bg["ready"] == true)
                    put("backend", bg["backend"] ?: "unavailable")
                    put("background", valueToJson(bg))
                    put("shell", valueToJson(sh))
                }
                writeJson(output, 200, body)
            }

            // 夜间自进化调度用：只读快照，不触发任何手机操作
            req.method == "GET" && req.path == "/device-state" -> {
                val ctx = context
                if (ctx == null) {
                    writeJson(
                        output,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("degraded", true)
                            .put("charging", false)
                            .put("screenOn", true)
                            .put("network", false)
                            .put("lastInteractionAt", JSONObject.NULL),
                    )
                } else {
                    val state = WalnutDeviceStateTracker.snapshot(ctx)
                    val body = JSONObject()
                    for ((key, value) in state) {
                        body.put(key, value ?: JSONObject.NULL)
                    }
                    writeJson(output, 200, body)
                }
            }

            req.method == "GET" && req.path == "/state" -> {
                val phoneEnv = requirePhoneEnv()
                val bg = phoneEnv.backgroundStatus()
                val bgReady = bg["ready"] == true
                val base = taskStates[taskIdQuery] ?: PhoneLiveState(
                    taskId = taskIdQuery,
                    status = "idle",
                    screenMode = if (bgReady) ScreenMode.VIRTUAL else ScreenMode.MAIN,
                    frameSeq = previewTap.currentSeq(),
                )
                val prompt = phoneEnv.bubbleGate.currentPendingConfirmation(taskIdQuery.ifBlank { null })
                val handoff = phoneEnv.bubbleGate.currentHandoffReason(taskIdQuery.ifBlank { null })
                val effectiveStatus = when {
                    prompt != null -> "confirm"
                    handoff != null -> "handoff"
                    else -> base.status
                }
                val (driverApp, driverPkg) = phoneEnv.engine.latestAppInfo(taskIdQuery.ifBlank { null })
                val taskFrameSeq = if (taskIdQuery.isNotBlank()) {
                    previewTap.latestFrameForTask(taskIdQuery)?.first ?: 0L
                } else {
                    previewTap.currentSeq()
                }
                val merged = base.copy(
                    status = effectiveStatus,
                    appName = base.appName.ifBlank { driverApp.orEmpty() },
                    packageName = base.packageName.ifBlank { driverPkg.orEmpty() },
                    frameSeq = maxOf(base.frameSeq, taskFrameSeq),
                    pendingPrompt = prompt,
                    handoffReason = handoff,
                    updatedAt = System.currentTimeMillis(),
                )
                val payload = merged.toJson().apply {
                    put("background", JSONObject().apply {
                        put("ready", bgReady)
                        put("backend", bg["backend"] ?: "unavailable")
                        put("mode", bg["mode"] ?: "off")
                        (bg["reason"] as? String)?.let { put("reason", it) }
                    })
                }
                writeJson(output, 200, payload)
            }

            req.method == "GET" && req.path == "/frame" -> {
                val taskId = taskIdQuery.trim()
                val frame = if (taskId.isNotBlank()) {
                    previewTap.latestFrameForTask(taskId)
                } else {
                    previewTap.latestFrame()
                }
                if (frame == null) {
                    writeJson(output, 404, JSONObject().put("ok", false).put("error", "No preview frame"))
                    return
                }
                writeBinary(
                    output = output,
                    status = 200,
                    contentType = "image/jpeg",
                    bytes = frame.second,
                    extraHeaders = mapOf(
                        "X-Frame-Seq" to frame.first.toString(),
                        "Cache-Control" to "no-store",
                    ),
                )
            }

            req.method == "POST" && req.path == "/tool" -> {
                val json = parseJsonBody(req.body)
                val taskId = json.optString("taskId", "").trim()
                val traceId = req.headers["x-trace-id"]?.trim().orEmpty().ifEmpty { json.optString("traceId", "").trim() }
                val callId = req.headers["x-call-id"]?.trim().orEmpty().ifEmpty { json.optString("callId", "").trim() }
                val tool = json.optString("tool", "").trim()
                val args = json.optJSONObject("args") ?: JSONObject()
                if (json.optBoolean("unattended", false) && !args.has("unattended")) {
                    args.put("unattended", true)
                }
                val startedAt = System.currentTimeMillis()
                val canonical = canonicalToolName(tool)
                val isAlarmIntent = canonical == PhoneToolCatalog.INTENT &&
                    args.optString("kind", "").trim().equals("alarm", ignoreCase = true)
                val alarmBeforeMs = if (isAlarmIntent) readNextAlarmTriggerMs() else null
                val flashWatcher = startMainScreenFlashWatch(canonical)

                val result = try {
                    dispatchTool(taskId, tool, args)
                } finally {
                    flashWatcher.stop()
                }
                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                val flashReport = flashWatcher.report()
                if (flashReport.optBoolean("flashed", false)) {
                    Log.w(
                        "WalnutMainFlash",
                        "tool=$canonical task=$taskId trace=$traceId before=${flashReport.optString("beforeTop")} flashed=${flashReport.optString("flashedComponent")} durationMs=${flashReport.optLong("flashDurationMs")} returned=${flashReport.optBoolean("returnedToOrigin")}",
                    )
                }

                var alarmCheck: AlarmVerifyResult? = null
                val verification = when {
                    !result.ok -> "error"
                    isAlarmIntent -> {
                        val h = args.optInt("hour", -1)
                        val m = args.optInt("minute", -1)
                        alarmCheck = verifyAlarmScheduled(h, m, alarmBeforeMs)
                        alarmCheck.verification
                    }
                    canonical == PhoneToolCatalog.INTENT && args.optString("kind", "").trim().equals("timer", ignoreCase = true) -> "verified"
                    canonical == PhoneToolCatalog.INTENT -> "dispatched_unverified"
                    else -> "ok"
                }
                val payload = result.toJson()
                if (alarmCheck != null && alarmCheck.note.isNotEmpty()) {
                    val baseText = payload.optString("text", "").trim()
                    payload.put("text", if (baseText.isEmpty()) alarmCheck.note else "$baseText；${alarmCheck.note}")
                }
                val traceEvidence = JSONObject()
                    .put("traceId", traceId)
                    .put("callId", callId)
                    .put("canonicalTool", canonical)
                    .put("durationMs", durationMs)
                    .put("verification", verification)
                    .put("appName", result.appName)
                    .put("packageName", result.packageName)
                    .put("screenMode", result.screenMode)
                if (alarmCheck != null) {
                    traceEvidence.put("alarmCheck", alarmCheck.checkCode)
                    if (alarmCheck.nextTriggerMs != null) {
                        traceEvidence.put("nextAlarmTriggerMs", alarmCheck.nextTriggerMs)
                    }
                }
                if (flashReport.length() > 0) {
                    traceEvidence.put("mainScreenFlash", flashReport)
                }
                runCatching {
                    val audits = PhoneSecurityAudit.toJsonArray(taskId.ifBlank { null }, 1)
                    if (audits.length() > 0) {
                        traceEvidence.put("recentAudit", audits.getJSONObject(0))
                    }
                }
                payload.put("traceEvidence", traceEvidence)
                writeJson(output, 200, payload)
            }

            // 安全：确认与恢复不接受 HTTP（任何持有 token 的进程都可能是被注入的 Agent），只能在 App 界面内完成
            req.method == "POST" && (req.path == "/confirm" || req.path == "/resume") -> {
                PhoneSecurityAudit.record(
                    taskId = runCatching { parseJsonBody(req.body).optString("taskId", "") }.getOrDefault(""),
                    tool = req.path.removePrefix("/"),
                    packageName = "",
                    decision = "HTTP_REJECTED",
                    category = "CONFIRM_CHANNEL",
                    detail = "HTTP ${req.path} rejected; confirmations are in-process only",
                )
                writeJson(output, 403, forbiddenConfirmBody(req.path))
            }

            req.method == "POST" && req.path == "/stop" -> {
                val phoneEnv = env
                val gate = phoneEnv?.bubbleGate ?: testBubbleGate
                if (phoneEnv == null && gate == null) {
                    requirePhoneEnv()
                }
                WalnutDeviceStateTracker.markInteraction()
                val json = parseJsonBody(req.body)
                val taskId = json.optString("taskId", "").trim()
                val reason = json.optString("reason", "user_stop").trim()
                if (taskId.isNotEmpty()) {
                    gate?.abortTask(taskId, reason)
                    updateTaskState(taskId, status = "stopped", currentAction = "")
                } else {
                    gate?.abortTask(null, reason)
                }
                screenWorker.interruptCurrent(taskId.ifBlank { null })
                phoneEnv?.stopActiveTask(taskId.ifBlank { null }, reason)
                previewTap.endTask(taskId.ifBlank { null })
                writeJson(output, 200, JSONObject().put("ok", true).put("stopped", true))
            }

            req.method == "GET" && req.path == "/safety/audit" -> {
                val limit = req.query["limit"]?.toIntOrNull() ?: 50
                val body = JSONObject()
                    .put("ok", true)
                    .put("events", PhoneSecurityAudit.toJsonArray(taskIdQuery.ifBlank { null }, limit))
                writeJson(output, 200, body)
            }

            else -> {
                writeJson(
                    output,
                    404,
                    JSONObject().put("ok", false).put("error", "Not found: ${req.method} ${req.path}"),
                )
            }
        }
    }

    private inner class MainScreenFlashWatcher(
        private val shell: ai.walnut.app.phone.shell.IWalnutShell?,
        private val beforeTop: String,
    ) {
        private val running = AtomicBoolean(shell != null && beforeTop.isNotEmpty())
        @Volatile private var flashedComponent: String = ""
        @Volatile private var firstFlashAt: Long = 0L
        @Volatile private var lastFlashAt: Long = 0L
        @Volatile private var returnedAt: Long = 0L
        @Volatile private var afterTop: String = beforeTop
        private val worker: Thread? = if (running.get()) {
            Thread({
                val beforePkg = beforeTop.substringBefore('/')
                while (running.get()) {
                    val cur = runCatching { shell?.topActivity(0).orEmpty() }.getOrDefault("")
                    if (cur.isNotEmpty()) {
                        afterTop = cur
                        val curPkg = cur.substringBefore('/')
                        val now = System.currentTimeMillis()
                        if (curPkg != beforePkg) {
                            if (firstFlashAt == 0L) {
                                firstFlashAt = now
                                flashedComponent = cur
                            }
                            lastFlashAt = now
                        } else if (firstFlashAt > 0L && returnedAt == 0L) {
                            returnedAt = now
                        }
                    }
                    try { Thread.sleep(60L) } catch (_: InterruptedException) { break }
                }
            }, "walnut-main-flash-watch").apply {
                isDaemon = true
                start()
            }
        } else null

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            runCatching { worker?.interrupt() }
            runCatching { worker?.join(150L) }
            val endTop = runCatching { shell?.topActivity(0).orEmpty() }.getOrDefault("")
            if (endTop.isNotEmpty()) {
                afterTop = endTop
                val beforePkg = beforeTop.substringBefore('/')
                if (firstFlashAt > 0L && returnedAt == 0L && endTop.substringBefore('/') == beforePkg) {
                    returnedAt = System.currentTimeMillis()
                }
            }
        }

        fun report(): JSONObject {
            if (beforeTop.isEmpty()) return JSONObject()
            val flashed = firstFlashAt > 0L
            val flashDurationMs = when {
                !flashed -> 0L
                returnedAt > firstFlashAt -> returnedAt - firstFlashAt
                lastFlashAt >= firstFlashAt -> (lastFlashAt - firstFlashAt).coerceAtLeast(60L)
                else -> 60L
            }
            val returned = flashed && afterTop.substringBefore('/') == beforeTop.substringBefore('/')
            return JSONObject()
                .put("beforeTop", beforeTop)
                .put("afterTop", afterTop)
                .put("flashed", flashed)
                .put("flashedComponent", flashedComponent)
                .put("flashDurationMs", flashDurationMs)
                .put("returnedToOrigin", returned)
        }
    }

    private fun startMainScreenFlashWatch(canonicalTool: String): MainScreenFlashWatcher {
        if (canonicalTool == PhoneToolCatalog.APPS || canonicalTool == PhoneToolCatalog.CALENDAR_LIST) {
            return MainScreenFlashWatcher(null, "")
        }
        val shell = env?.helperHub?.current()
        val beforeTop = if (shell != null) runCatching { shell.topActivity(0).orEmpty() }.getOrDefault("") else ""
        return MainScreenFlashWatcher(shell, beforeTop)
    }

    private data class AlarmVerifyResult(
        val verification: String,
        val checkCode: String,
        val note: String,
        val nextTriggerMs: Long?,
    )

    private fun readNextAlarmTriggerMs(): Long? = runCatching {
        val am = context?.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return@runCatching null
        am.nextAlarmClock?.triggerTime
    }.getOrNull()

    private fun verifyAlarmScheduled(hour: Int, minute: Int, beforeNextMs: Long?): AlarmVerifyResult {
        if (context == null || hour !in 0..23 || minute !in 0..59) {
            return AlarmVerifyResult("dispatched_unverified", "unknown", "", null)
        }
        val expectedCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() - 30_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val expectedMs = expectedCal.timeInMillis
        val deadline = System.currentTimeMillis() + 2500L
        var lastNextMs = readNextAlarmTriggerMs()
        while (System.currentTimeMillis() <= deadline) {
            lastNextMs = readNextAlarmTriggerMs()
            if (lastNextMs != null) {
                val nextCal = Calendar.getInstance().apply { timeInMillis = lastNextMs }
                val sameClock = nextCal.get(Calendar.HOUR_OF_DAY) == hour &&
                    nextCal.get(Calendar.MINUTE) == minute
                if (sameClock || kotlin.math.abs(lastNextMs - expectedMs) <= 120_000L) {
                    return AlarmVerifyResult(
                        verification = "verified",
                        checkCode = "verified",
                        note = "系统闹钟已静默保存并核验生效",
                        nextTriggerMs = lastNextMs,
                    )
                }
            }
            try { Thread.sleep(250L) } catch (_: InterruptedException) { break }
        }
        if (lastNextMs != null && lastNextMs < expectedMs) {
            return AlarmVerifyResult(
                verification = "verified",
                checkCode = "earlier_alarm_first",
                note = "已静默下发闹钟（系统当前排在最前的是更早的闹钟）",
                nextTriggerMs = lastNextMs,
            )
        }
        if (lastNextMs != null && beforeNextMs != null && lastNextMs != beforeNextMs) {
            return AlarmVerifyResult(
                verification = "verified",
                checkCode = "next_alarm_changed",
                note = "系统闹钟列表已更新并核验生效",
                nextTriggerMs = lastNextMs,
            )
        }
        return AlarmVerifyResult(
            verification = "dispatched_unverified",
            checkCode = "not_seen",
            note = "闹钟指令已发出但尚未在系统闹钟中核验到，可能停留在确认页",
            nextTriggerMs = lastNextMs,
        )
    }

    private fun forbiddenConfirmBody(path: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("resolved", false)
        .put("error", "confirm_channel_forbidden")
        .put(
            "message",
            "$path 已禁用：敏感操作确认与人工接管恢复只能由用户在 Walnut 界面内亲手点击完成，不接受 HTTP 调用。",
        )

    private fun requireSandboxEnv(): WalnutSandboxEnv =
        sandboxEnv ?: throw SandboxError("sandbox_unavailable", "Sandbox environment is not attached", recoverable = false)

    private fun requirePhoneEnv(): WalnutPhoneEnv =
        env ?: throw IllegalStateException("Phone environment is not attached")

    private fun dispatchTool(taskId: String, rawTool: String, argsJson: JSONObject): PhoneActionResult {
        val phoneEnv = env
        val gate = phoneEnv?.bubbleGate ?: testBubbleGate
        val engineCaller: (String, String, JSONObject) -> ToolOutput = when {
            phoneEnv != null -> { tid, tool, args -> phoneEnv.engine.call(tid, tool, args) }
            testToolExecutor != null -> testToolExecutor
            else -> {
                requirePhoneEnv()
                error("unreachable")
            }
        }
        val canonical = canonicalToolName(rawTool)
        if (canonical in NATIVE_GATED_TOOLS && phoneEnv != null) {
            val unattendedArgs = argsJson
            phoneEnv.engine.gateway.gateNative(taskId.ifBlank { "default" }, canonical, unattendedArgs)?.let { refusal ->
                return PhoneActionResult(
                    ok = false,
                    text = refusal.text,
                    frameSeq = previewTap.currentSeq(),
                    error = "safety_refusal",
                )
            }
        }
        if (canonical == "photos_recent") {
            return dispatchPhotosRecent(argsJson)
        }
        if (canonical == "photo_view") {
            return dispatchPhotoView(argsJson)
        }
        if (canonical == "sms_list") {
            return dispatchSmsList(argsJson)
        }
        if (canonical == "contacts_search") {
            return dispatchContactsSearch(argsJson)
        }
        if (canonical == "call_log") {
            return dispatchCallLog(argsJson)
        }
        if (canonical == "location") {
            return dispatchLocation()
        }
        if (canonical == "system_state") {
            return dispatchSystemState(argsJson)
        }
        if (canonical == "recorder") {
            return dispatchRecorder(argsJson)
        }

        val screenTool = canonical in SCREEN_CAPTURING_TOOLS
        if (screenTool && context != null && !WalnutPreferences.getCrossAppEnabled(context)) {
            val isUrlOnlyOpen = canonical == PhoneToolCatalog.OPEN &&
                argsJson.optString("url", "").trim().isNotEmpty() &&
                argsJson.optString("app", "").trim().isEmpty()
            if (!isUrlOnlyOpen) {
                return PhoneActionResult(
                    ok = false,
                    text = "跨应用操作已在设置中关闭。请在「设置 → 智能与隐私 → 跨应用操作」开启「允许跨应用操作」后再试。",
                    frameSeq = previewTap.currentSeq(),
                    error = "cross_app_disabled",
                )
            }
        }
        val bgReady = phoneEnv?.backgroundStatus()?.get("ready") == true
        val captureFrameRequested = argsJson.optBoolean("capture_frame", true)
        if (screenTool && taskId.isNotBlank() && previewTap.activeTaskId != taskId) {
            previewTap.beginTask(taskId)
        }

        val frameSeqBefore = previewTap.currentSeq()
        val isNonScreenTool = canonical in NON_SCREEN_TOOLS
        val useThreePhaseHandoff = canonical == PhoneToolCatalog.HANDOFF &&
            (phoneEnv != null || testHandoffPreparer != null || testHandoffCompleter != null)
        val output = if (isNonScreenTool) {
            if (taskId.isNotBlank()) {
                gate?.clearAborted(taskId)
            }
            engineCaller(taskId, canonical, argsJson)
        } else if (useThreePhaseHandoff) {
            val effectiveTaskId = taskId.ifBlank { "default" }
            val reason = argsJson.optString("reason", "需要你手动完成当前步骤").trim().ifEmpty { "需要你手动完成当前步骤" }

            // Phase 1 (inside screenWorker, short budget): present app to user & release VirtualDisplay
            val phase1 = screenWorker.run(
                budgetMs = defaultBudgetMs,
                maxTotalMs = maxTotalMs,
                owner = taskId.ifBlank { null },
                queueTimeoutMs = queueTimeoutMs,
            ) {
                if (taskId.isNotBlank()) {
                    gate?.clearAborted(taskId)
                    updateTaskState(
                        taskId = taskId,
                        status = "handoff",
                        currentAction = rawTool,
                    )
                }
                if (phoneEnv != null) {
                    phoneEnv.engine.prepareHandoff(effectiveTaskId)
                } else {
                    testHandoffPreparer?.invoke(effectiveTaskId)
                }
            }
            if (phase1 !is SerialWorker.Outcome.Done) {
                return mapWorkerFailure(canonical, phase1)
            }

            // Phase 2 (OUTSIDE screenWorker, on HTTP worker thread): wait for user handoff with explicit taskId
            val handoffResult = gate?.handoff(
                reason = reason,
                timeoutMs = handoffTimeoutMs,
                taskId = effectiveTaskId,
            ) ?: HandoffResult.STOP

            // Phase 3 (back inside screenWorker, only if CONTINUE): clear circuit breaker & consume note
            when (handoffResult) {
                HandoffResult.CONTINUE -> {
                    val phase3 = screenWorker.run(
                        budgetMs = defaultBudgetMs,
                        maxTotalMs = maxTotalMs,
                        owner = taskId.ifBlank { null },
                        queueTimeoutMs = queueTimeoutMs,
                    ) {
                        if (taskId.isNotBlank()) {
                            updateTaskState(
                                taskId = taskId,
                                status = "running",
                                currentAction = rawTool,
                            )
                        }
                        if (phoneEnv != null) {
                            phoneEnv.engine.completeHandoff(effectiveTaskId)
                        } else {
                            testHandoffCompleter?.invoke(effectiveTaskId)
                                ?: ToolOutput("用户已完成手动操作并继续")
                        }
                    }
                    when (phase3) {
                        is SerialWorker.Outcome.Done -> phase3.value
                        else -> return mapWorkerFailure(canonical, phase3)
                    }
                }
                HandoffResult.STOP -> ToolOutput("用户停止了当前人工接管任务。", isError = true)
                HandoffResult.TIMEOUT -> ToolOutput("等待人工接管超时（10 分钟）。", isError = true)
            }
        } else {
            val budgetMs = if (canonical == PhoneToolCatalog.RUN) runBudgetMs else defaultBudgetMs
            val outcome = screenWorker.run(
                budgetMs = budgetMs,
                maxTotalMs = maxTotalMs,
                owner = taskId.ifBlank { null },
                queueTimeoutMs = queueTimeoutMs,
            ) {
                if (taskId.isNotBlank()) {
                    gate?.clearAborted(taskId)
                }
                val prevActive = gate?.activeTaskId.orEmpty()
                if (taskId.isNotBlank()) {
                    gate?.activeTaskId = taskId
                    updateTaskState(
                        taskId = taskId,
                        status = if (canonical == PhoneToolCatalog.HANDOFF) "handoff" else "running",
                        currentAction = rawTool,
                    )
                }
                try {
                    engineCaller(taskId, canonical, argsJson)
                } finally {
                    if (taskId.isNotBlank() && gate != null && gate.activeTaskId == taskId) {
                        gate.activeTaskId = prevActive
                    }
                }
            }
            when (outcome) {
                is SerialWorker.Outcome.Done -> outcome.value
                else -> return mapWorkerFailure(canonical, outcome)
            }
        }

        val handoffNote = if (canonical == PhoneToolCatalog.HANDOFF && taskId.isNotBlank()) {
            gate?.consumeHandoffNote(taskId).orEmpty()
        } else {
            ""
        }

        val effectiveMode = if (bgReady) ScreenMode.VIRTUAL else ScreenMode.MAIN
        val (driverApp, driverPkg) = phoneEnv?.engine?.latestAppInfo(taskId.ifBlank { null }) ?: (null to null)
        val effectivePkg = output.openedPackage ?: driverPkg.orEmpty()
        val effectiveApp = driverApp.orEmpty()
        val isOwnApp = effectivePkg == SafetyRules.OWN_PACKAGE ||
            (phoneEnv != null && effectivePkg == phoneEnv.installedPackage)

        if (screenTool && captureFrameRequested && !isOwnApp && previewTap.currentSeq() == frameSeqBefore) {
            val imgBytes = output.image
            val targetTaskId = taskId.ifBlank { previewTap.activeTaskId }
            if (imgBytes != null && imgBytes.isNotEmpty()) {
                previewTap.publishJpeg(imgBytes, targetTaskId)
            }
        }

        val finalText = if (handoffNote.isNotBlank() && !output.isError) {
            "（用户备注：$handoffNote）\n${output.text}"
        } else {
            output.text
        }
        val effectiveScreenId = phoneEnv?.engine?.latestScreenId(taskId.ifBlank { null }).orEmpty()
        val effectiveSeq = previewTap.currentSeq()
        val imageBase64 = output.image?.takeIf { it.isNotEmpty() }?.let {
            Base64.encodeToString(it, Base64.NO_WRAP)
        }

        val prompt = gate?.currentPendingConfirmation(taskId.ifBlank { null })
        val handoff = gate?.currentHandoffReason(taskId.ifBlank { null })
        val effectiveStatus = when {
            prompt != null -> "confirm"
            handoff != null -> "handoff"
            else -> "running"
        }

        if (taskId.isNotBlank()) {
            updateTaskState(
                taskId = taskId,
                status = effectiveStatus,
                screenMode = effectiveMode,
                appName = effectiveApp,
                packageName = effectivePkg,
                currentAction = "",
                frameSeq = effectiveSeq,
            )
        }

        return PhoneActionResult(
            ok = !output.isError,
            text = finalText,
            screenId = effectiveScreenId,
            appName = effectiveApp,
            packageName = effectivePkg,
            frameSeq = effectiveSeq,
            screenMode = effectiveMode,
            pendingPrompt = prompt,
            handoffReason = handoff,
            status = effectiveStatus,
            imageBase64 = imageBase64,
            imageMime = output.imageMime,
            error = if (output.isError) "tool_error" else null,
        )
    }

    private fun mapWorkerFailure(canonical: String, outcome: SerialWorker.Outcome<*>): PhoneActionResult = when (outcome) {
        is SerialWorker.Outcome.TimedOut -> {
            val (errCode, msg) = if (outcome.queued) {
                "phone_busy" to "屏幕正忙（另一个屏幕操作正在进行或等待用户确认），请稍后重试。"
            } else {
                "timeout" to "屏幕操作超时（$canonical）。"
            }
            PhoneActionResult(
                ok = false,
                text = msg,
                frameSeq = previewTap.currentSeq(),
                error = errCode,
            )
        }
        SerialWorker.Outcome.Interrupted -> PhoneActionResult(
            ok = false,
            text = "操作已停止。",
            frameSeq = previewTap.currentSeq(),
            error = "stopped",
        )
        is SerialWorker.Outcome.Failed -> PhoneActionResult(
            ok = false,
            text = "工具 $canonical 执行失败：${outcome.error.message ?: outcome.error.javaClass.simpleName}",
            frameSeq = previewTap.currentSeq(),
            error = "tool_error",
        )
        is SerialWorker.Outcome.Done -> error("Unexpected Done in mapWorkerFailure")
    }

    private fun dispatchPhotosRecent(argsJson: JSONObject): PhoneActionResult {
        val env = requirePhoneEnv()
        val limit = argsJson.optInt("limit", PhonePhotos.DEFAULT_LIMIT)
        return when (val res = env.photos.recentPhotos(limit)) {
            is PhonePhotos.RecentResult.Ok -> {
                PrivacyTaintRegistry.markTainted("photos_recent")
                PhoneActionResult(
                    ok = true,
                    text = res.toJson().toString(),
                    frameSeq = previewTap.currentSeq(),
                )
            }
            is PhonePhotos.RecentResult.Err -> PhoneActionResult(
                ok = false,
                text = res.toJson().toString(),
                frameSeq = previewTap.currentSeq(),
                error = res.code,
            )
        }
    }

    private fun dispatchPhotoView(argsJson: JSONObject): PhoneActionResult {
        val env = requirePhoneEnv()
        val id = argsJson.optString("id", "").trim()
        val maxEdge = argsJson.optInt("max_edge", argsJson.optInt("maxEdge", PhonePhotos.DEFAULT_MAX_EDGE))
        val question = argsJson.optString("question", "").trim()
        return when (val res = env.photos.readPhoto(id, maxEdge)) {
            is PhonePhotos.ReadResult.Ok -> {
                PrivacyTaintRegistry.markTainted("photo_view")
                val metaJson = res.toMetadataJson().apply {
                    if (question.isNotEmpty()) put("question", question)
                }
                PhoneActionResult(
                    ok = true,
                    text = metaJson.toString(),
                    frameSeq = previewTap.currentSeq(),
                    imageBase64 = res.imageBase64,
                    imageMime = res.mimeType,
                )
            }
            is PhonePhotos.ReadResult.Err -> PhoneActionResult(
                ok = false,
                text = res.toJson().toString(),
                frameSeq = previewTap.currentSeq(),
                error = res.code,
            )
        }
    }

    private fun dispatchSmsList(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生短信查询不可用", error = "native_unavailable")
        val res = cap.smsList(
            query = argsJson.optString("query", ""),
            limit = argsJson.optInt("limit", 20),
            sinceHours = argsJson.optInt("since_hours", argsJson.optInt("sinceHours", 72)),
            includeMarketing = argsJson.optBoolean("include_marketing", false),
        )
        if (res.ok) {
            PrivacyTaintRegistry.markTainted("sms_list")
        }
        return res
    }

    private fun dispatchContactsSearch(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生通讯录查询不可用", error = "native_unavailable")
        return cap.contactsSearch(
            query = argsJson.optString("query", ""),
            limit = argsJson.optInt("limit", 20),
        )
    }

    private fun dispatchCallLog(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生通话记录查询不可用", error = "native_unavailable")
        val res = cap.callLogList(
            query = argsJson.optString("query", ""),
            missedOnly = argsJson.optBoolean("missed_only", argsJson.optBoolean("missedOnly", false)),
            limit = argsJson.optInt("limit", 20),
            sinceHours = argsJson.optInt("since_hours", argsJson.optInt("sinceHours", 72)),
        )
        if (res.ok) {
            PrivacyTaintRegistry.markTainted("call_log")
        }
        return res
    }

    private fun dispatchLocation(): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生定位查询不可用", error = "native_unavailable")
        return cap.readLocation()
    }

    private fun dispatchSystemState(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生系统状态查询不可用", error = "native_unavailable")
        val dndEnabled = if (argsJson.has("dnd_enabled") && !argsJson.isNull("dnd_enabled")) {
            argsJson.optBoolean("dnd_enabled")
        } else {
            null
        }
        return cap.systemState(
            action = argsJson.optString("action", "get"),
            dndEnabled = dndEnabled,
            target = argsJson.optString("target", ""),
        )
    }

    private fun dispatchRecorder(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生录音机能力不可用", error = "native_unavailable")
        return cap.recorder(
            action = argsJson.optString("action", "list"),
            limit = argsJson.optInt("limit", 15),
            userRequested = argsJson.optBoolean("user_requested", false),
        )
    }

    private fun updateTaskState(
        taskId: String,
        status: String? = null,
        screenMode: ScreenMode? = null,
        appName: String? = null,
        packageName: String? = null,
        currentAction: String? = null,
        frameSeq: Long? = null,
    ) {
        if (taskId.isBlank()) return
        val prev = taskStates[taskId] ?: PhoneLiveState(taskId = taskId, status = "idle", screenMode = ScreenMode.MAIN)
        taskStates[taskId] = prev.copy(
            status = status ?: prev.status,
            screenMode = screenMode ?: prev.screenMode,
            appName = if (!appName.isNullOrBlank()) appName else prev.appName,
            packageName = if (!packageName.isNullOrBlank()) packageName else prev.packageName,
            currentAction = currentAction ?: prev.currentAction,
            frameSeq = maxOf(prev.frameSeq, frameSeq ?: 0L),
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun isAuthorized(authHeader: String?): Boolean {
        if (authHeader.isNullOrBlank()) return false
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
        val provided = authHeader.substring(prefix.length).trim()
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            if (headerBytes.size() > 64 * 1024) return null
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }

        val headerText = headerBytes.toString(Charsets.UTF_8.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val query = parseQuery(queryStr)

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                val k = lines[i].substring(0, colon).trim().lowercase()
                val v = lines[i].substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(body, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }

        return HttpRequest(method, path, query, headers, if (offset == contentLength) body else body.copyOf(offset))
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in qs.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
        }
        return map
    }

    private fun parseJsonBody(bytes: ByteArray): JSONObject {
        if (bytes.isEmpty()) return JSONObject()
        val text = String(bytes, Charsets.UTF_8).trim()
        if (text.isEmpty()) return JSONObject()
        return JSONObject(text)
    }

    private fun writeJson(output: OutputStream, status: Int, json: JSONObject) {
        writeBinary(
            output = output,
            status = status,
            contentType = "application/json; charset=utf-8",
            bytes = json.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeBinary(
        output: OutputStream,
        status: Int,
        contentType: String,
        bytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(bytes.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }
}
