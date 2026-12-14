package ai.pieto.app.phone

import ai.pieto.app.MainActivity
import ai.pieto.app.sandbox.PietoSandboxEnv
import ai.pieto.app.sandbox.SandboxError
import ai.pieto.app.settings.PietoPreferences
import android.app.ActivityManager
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pieto 本地 Android Phone Bridge HTTP 服务（仅绑定 127.0.0.1 临时端口，Bearer Token 强鉴权）：
 * - 直接将 `/tool` 路由到真实移植的 DSH-Go [PhoneCore]（含完整 [SafetyGate]、[MainScreenDriver]、
 *   ML Kit 本地 OCR、`PhonePlanParser` / `PhoneInterpreter` 计划引擎与全部 15 个主屏/系统工具）；
 * - 通过 [PietoBubbleGate] + [PietoPreviewTap] 将确认卡、人工接管、实时状态与缩略图画面
 *   无缝桥接到 Pieto 气泡内嵌 `PhoneLiveBubbleCard`，绝不绘制悬浮球/胶囊；
 * - 完整保留 `/health`、`/state`、`/frame`、`/tool`、`/confirm`、`/resume`、`/stop` HTTP 契约。
 */
class PhoneBridgeServer private constructor(
    private val context: Context?,
    private val env: PietoPhoneEnv?,
    private val previewTap: PietoPreviewTap,
    private val sandboxEnv: PietoSandboxEnv?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    constructor(
        context: Context,
        env: PietoPhoneEnv = PietoPhoneEnv(context),
        previewTap: PietoPreviewTap = PietoPreviewTap.shared,
        sandboxEnv: PietoSandboxEnv = PietoSandboxEnv.get(context),
    ) : this(context, env, previewTap, sandboxEnv, Unit)

    /** Internal constructor for JVM unit tests exercising sandbox HTTP routes over real loopback HTTP. */
    internal constructor(sandboxEnv: PietoSandboxEnv) : this(null, null, PietoPreviewTap.shared, sandboxEnv, Unit)

    init {
        // 首次构造即开始监听亮屏/解锁事件；拿不到 context（JVM 单测）时静默降级
        context?.let { PietoDeviceStateTracker.attach(it) }
    }
    companion object {
        private const val TAG = "PietoPhoneBridge"
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val ATTENTION_CHANNEL_ID = "pieto_phone_attention"
        private const val ATTENTION_NOTIF_BASE_ID = 9200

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
         * Normalizes Pieto tool payloads (supporting both full DSH-Go canonical parameters and
         * earlier Pieto shorthand aliases) into the exact `Map<String, Any?>` that DSH-Go's
         * [PhoneCore.call] expects.
         */
        internal fun normalizeArgsForCore(
            canonicalTool: String,
            argsJson: JSONObject,
            latestScreenId: String? = null,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): Map<String, Any?> {
            @Suppress("UNCHECKED_CAST")
            val raw = (jsonToValue(argsJson) as? MutableMap<String, Any?>) ?: LinkedHashMap()
            return when (canonicalTool) {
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
                                if (kind == "alarm" || kind == "timer") {
                                    out.putIfAbsent("message", v)
                                } else {
                                    out["title"] = v
                                }
                            }
                            else -> out[k] = v
                        }
                    }
                    out
                }

                PhoneToolCatalog.RUN -> {
                    val out = LinkedHashMap<String, Any?>()
                    (raw["screen"] as? String)?.let { out["screen"] = it }
                    (raw["skill"] as? String)?.let { out["skill"] = it }
                    (raw["params"] as? Map<*, *>)?.let { out["params"] = it }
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
        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "pieto-phone-bridge-worker").apply { isDaemon = true }
        }
        executor = pool

        acceptThread = Thread({
            safeLogI("PhoneBridgeServer listening on 127.0.0.1:$port")
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                pool.execute { handleClient(client) }
            }
        }, "pieto-phone-bridge-accept").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        env?.bubbleGate?.attentionListener = null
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
        phoneEnv.bubbleGate.attentionListener = object : PietoBubbleGate.AttentionListener {
            override fun onConfirmationRequested(prompt: PendingConfirmation) {
                if (isAppInForeground()) return
                val appLabel = prompt.appName.ifBlank { "当前应用" }
                val summary = "$appLabel：${prompt.reason.ifBlank { prompt.action }}"
                postAttentionNotification(
                    taskId = prompt.taskId,
                    title = "撇脱需要你确认敏感操作",
                    body = "$summary（点此返回气泡拍板）",
                )
            }

            override fun onHandoffRequested(taskId: String, reason: String) {
                if (isAppInForeground()) return
                postAttentionNotification(
                    taskId = taskId,
                    title = "撇脱等待你人工接管",
                    body = reason.ifBlank { "请完成当前隐私操作后返回撇脱继续" },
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
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("pieto_phone_task_id", taskId)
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

            req.method == "GET" && req.path == "/background/status" -> {
                val phoneEnv = env
                val bg = phoneEnv?.backgroundStatus().orEmpty()
                val body = JSONObject().apply {
                    put("ok", true)
                    put("screenMode", if (bg["ready"] == true) ScreenMode.VIRTUAL.wireName else ScreenMode.MAIN.wireName)
                    put("a11yReady", phoneEnv?.isMainReady() == true)
                    put("a11yState", phoneEnv?.a11yState()?.name?.lowercase() ?: "unavailable")
                    put("backgroundReady", bg["ready"] == true)
                    put("backgroundBackend", bg["backend"] ?: "unavailable")
                    put("sandboxReady", sandboxEnv?.status()?.optBoolean("ready", false) == true)
                    put("port", port)
                }
                writeJson(output, 200, body)
            }

            req.method == "GET" && req.path == "/health" -> {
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
                    val state = PietoDeviceStateTracker.snapshot(ctx)
                    val body = JSONObject()
                    for ((key, value) in state) {
                        body.put(key, value ?: JSONObject.NULL)
                    }
                    writeJson(output, 200, body)
                }
            }

            req.method == "GET" && req.path == "/state" -> {
                val phoneEnv = requirePhoneEnv()
                val base = taskStates[taskIdQuery] ?: PhoneLiveState(
                    taskId = taskIdQuery,
                    status = "idle",
                    screenMode = ScreenMode.MAIN,
                    frameSeq = previewTap.currentSeq(),
                )
                val prompt = phoneEnv.bubbleGate.currentPendingConfirmation(taskIdQuery.ifBlank { null })
                val handoff = phoneEnv.bubbleGate.currentHandoffReason(taskIdQuery.ifBlank { null })
                val effectiveStatus = when {
                    prompt != null -> "confirm"
                    handoff != null -> "handoff"
                    else -> base.status
                }
                val (driverApp, driverPkg) = if (base.screenMode == ScreenMode.VIRTUAL) {
                    phoneEnv.latestBackgroundAppInfo()
                } else {
                    phoneEnv.mainDriver()?.latestAppInfo() ?: (null to null)
                }
                val merged = base.copy(
                    status = effectiveStatus,
                    appName = base.appName.ifBlank { driverApp.orEmpty() },
                    packageName = base.packageName.ifBlank { driverPkg.orEmpty() },
                    frameSeq = maxOf(base.frameSeq, previewTap.currentSeq()),
                    pendingPrompt = prompt,
                    handoffReason = handoff,
                    updatedAt = System.currentTimeMillis(),
                )
                val bg = phoneEnv.backgroundStatus()
                val payload = merged.toJson().apply {
                    put("background", JSONObject().apply {
                        put("ready", bg["ready"] == true)
                        put("backend", bg["backend"] ?: "unavailable")
                        put("mode", bg["mode"] ?: "off")
                        (bg["reason"] as? String)?.let { put("reason", it) }
                    })
                }
                writeJson(output, 200, payload)
            }

            req.method == "GET" && req.path == "/frame" -> {
                val frame = previewTap.latestFrame()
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
                val tool = json.optString("tool", "").trim()
                val args = json.optJSONObject("args") ?: JSONObject()
                val result = dispatchTool(taskId, tool, args)
                writeJson(output, 200, result.toJson())
            }

            req.method == "POST" && req.path == "/confirm" -> {
                val phoneEnv = requirePhoneEnv()
                PietoDeviceStateTracker.markInteraction()
                val json = parseJsonBody(req.body)
                val taskId = json.optString("taskId", "").trim().ifEmpty { null }
                val promptId = json.optString("promptId", "").trim().ifEmpty { null }
                val allow = json.optBoolean("allow", false)
                val waiveApp = json.optBoolean("waiveApp", false)
                val resolved = phoneEnv.bubbleGate.resolveConfirmation(taskId, promptId, allow, waiveApp)
                writeJson(output, 200, JSONObject().put("ok", true).put("resolved", resolved))
            }

            req.method == "POST" && req.path == "/resume" -> {
                val phoneEnv = requirePhoneEnv()
                PietoDeviceStateTracker.markInteraction()
                val json = parseJsonBody(req.body)
                val taskId = json.optString("taskId", "").trim().ifEmpty { null }
                val note = json.optString("note", "").trim()
                val resolved = phoneEnv.bubbleGate.resolveHandoff(taskId, note)
                writeJson(output, 200, JSONObject().put("ok", true).put("resolved", resolved))
            }

            req.method == "POST" && req.path == "/stop" -> {
                val phoneEnv = requirePhoneEnv()
                PietoDeviceStateTracker.markInteraction()
                val json = parseJsonBody(req.body)
                val taskId = json.optString("taskId", "").trim()
                val reason = json.optString("reason", "user_stop").trim()
                phoneEnv.stopActiveTask(reason)
                if (taskId.isNotEmpty()) {
                    phoneEnv.bubbleGate.abortTask(taskId, reason)
                    updateTaskState(taskId, status = "stopped", currentAction = "")
                }
                writeJson(output, 200, JSONObject().put("ok", true).put("stopped", true))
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

    private fun requireSandboxEnv(): PietoSandboxEnv =
        sandboxEnv ?: throw SandboxError("sandbox_unavailable", "Sandbox environment is not attached", recoverable = false)

    private fun requirePhoneEnv(): PietoPhoneEnv =
        env ?: throw IllegalStateException("Phone environment is not attached")

    private fun dispatchTool(taskId: String, rawTool: String, argsJson: JSONObject): PhoneActionResult {
        val env = requirePhoneEnv()
        val canonical = canonicalToolName(rawTool)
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
        if (screenTool && context != null && !PietoPreferences.getCrossAppEnabled(context)) {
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
        val captureFrameRequested = argsJson.optBoolean("capture_frame", true)

        if (taskId.isNotBlank()) {
            env.bubbleGate.clearAborted(taskId)
        }
        val prevActive = env.bubbleGate.activeTaskId
        if (taskId.isNotBlank()) {
            env.bubbleGate.activeTaskId = taskId
            updateTaskState(
                taskId = taskId,
                status = if (canonical == PhoneToolCatalog.HANDOFF) "handoff" else "running",
                currentAction = rawTool,
            )
        }

        val frameSeqBefore = previewTap.currentSeq()
        val latestKnownScreenId = if (env.core.lastObservedScreen() == PhoneScreen.BACKGROUND) {
            env.latestBackgroundScreenId() ?: env.mainDriver()?.latestScreenId()
        } else {
            env.mainDriver()?.latestScreenId()
        }
        val normalizedArgs = normalizeArgsForCore(
            canonicalTool = canonical,
            argsJson = argsJson,
            latestScreenId = latestKnownScreenId,
            zone = env.zone(),
        )

        val output = try {
            env.core.call(canonical, normalizedArgs)
        } finally {
            if (taskId.isNotBlank() && env.bubbleGate.activeTaskId == taskId) {
                env.bubbleGate.activeTaskId = prevActive
            }
        }

        val handoffNote = if (canonical == PhoneToolCatalog.HANDOFF && taskId.isNotBlank()) {
            env.bubbleGate.consumeHandoffNote(taskId)
        } else {
            ""
        }

        val effectiveMode = if (env.core.lastObservedScreen() == PhoneScreen.BACKGROUND) {
            ScreenMode.VIRTUAL
        } else {
            ScreenMode.MAIN
        }

        // Route any captured image (including background virtual display frames) into PietoPreviewTap,
        // or pull a lightweight preview thumbnail so PhoneLiveBubbleCard updates seamlessly.
        if (screenTool && captureFrameRequested && !output.isError && previewTap.currentSeq() == frameSeqBefore) {
            val imgBytes = output.image
            if (imgBytes != null && imgBytes.isNotEmpty()) {
                previewTap.publishJpeg(imgBytes)
            } else if (effectiveMode == ScreenMode.VIRTUAL) {
                env.captureBackgroundPreviewFrame()
            } else {
                env.mainDriver()?.capturePreviewFrame()
            }
        }

        val finalText = if (handoffNote.isNotBlank() && !output.isError) {
            "（用户备注：$handoffNote）\n${output.text}"
        } else {
            output.text
        }
        val (driverApp, driverPkg) = if (effectiveMode == ScreenMode.VIRTUAL) {
            env.latestBackgroundAppInfo()
        } else {
            env.mainDriver()?.latestAppInfo() ?: (null to null)
        }
        val effectivePkg = output.openedPackage ?: driverPkg.orEmpty()
        val effectiveApp = driverApp.orEmpty()
        val effectiveScreenId = if (effectiveMode == ScreenMode.VIRTUAL) {
            env.latestBackgroundScreenId().orEmpty()
        } else {
            env.mainDriver()?.latestScreenId().orEmpty()
        }
        val effectiveSeq = previewTap.currentSeq()
        val imageBase64 = output.image?.takeIf { it.isNotEmpty() }?.let {
            Base64.encodeToString(it, Base64.NO_WRAP)
        }

        val prompt = env.bubbleGate.currentPendingConfirmation(taskId.ifBlank { null })
        val handoff = env.bubbleGate.currentHandoffReason(taskId.ifBlank { null })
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

    private fun dispatchPhotosRecent(argsJson: JSONObject): PhoneActionResult {
        val env = requirePhoneEnv()
        val limit = argsJson.optInt("limit", PhonePhotos.DEFAULT_LIMIT)
        return when (val res = env.photos.recentPhotos(limit)) {
            is PhonePhotos.RecentResult.Ok -> PhoneActionResult(
                ok = true,
                text = res.toJson().toString(),
                frameSeq = previewTap.currentSeq(),
            )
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
        return cap.smsList(
            query = argsJson.optString("query", ""),
            limit = argsJson.optInt("limit", 20),
            sinceHours = argsJson.optInt("since_hours", argsJson.optInt("sinceHours", 72)),
            includeMarketing = argsJson.optBoolean("include_marketing", false),
        )
    }

    private fun dispatchContactsSearch(argsJson: JSONObject): PhoneActionResult {
        val cap = nativeCapabilities ?: return PhoneActionResult(ok = false, text = "原生通讯录查询不可用", error = "native_unavailable")
        return cap.contactsSearch(
            query = argsJson.optString("query", ""),
            limit = argsJson.optInt("limit", 20),
        )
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
