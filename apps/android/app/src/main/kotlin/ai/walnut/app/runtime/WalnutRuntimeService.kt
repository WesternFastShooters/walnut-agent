package ai.walnut.app.runtime

import ai.walnut.app.i18n.WalnutStrings

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import ai.walnut.app.phone.PhoneBridgeServer
import ai.walnut.app.phone.core.PhoneSecurityAudit
import ai.walnut.app.sandbox.NetworkEgressPolicy
import ai.walnut.app.sandbox.WalnutSandboxEnv
import ai.walnut.app.sandbox.PrivacyTaintRegistry
import ai.walnut.app.sandbox.SandboxNetworkProxy
import ai.walnut.app.sandbox.SandboxProxyPolicy
import ai.walnut.app.sandbox.SandboxSecretVault
import ai.walnut.app.settings.WalnutAppLinkStore
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object WalnutRuntimeController {
    private const val PREFS = "walnut_runtime_config"
    private const val KEY_API_KEY = "deepseek_api_key"
    private const val KEY_MODEL = "walnut_model"
    private const val KEY_QWEN_API_KEY = "qwen_api_key"
    private const val KEY_QWEN_REGION = "qwen_region"
    private const val KEY_QWEN_WORKSPACE_ID = "qwen_workspace_id"
    private const val KEY_QWEN_MODEL = "qwen_realtime_model"
    private const val KEY_DOUBAO_API_KEY = "doubao_api_key"
    private const val KEY_DOUBAO_MODEL = "doubao_realtime_model"
    private const val KEY_REALTIME_PROVIDER = "realtime_provider"
    const val QWEN_DEFAULT_MODEL = "qwen3.8-omni-flash-realtime"
    const val DOUBAO_DEFAULT_MODEL = "1.3.0.0"

    const val ACTION_START = "ai.walnut.app.runtime.START"
    const val ACTION_RESTART = "ai.walnut.app.runtime.RESTART"

    // 进程级 32 字节随机 Hex Token（每次进程启动生成，注入 Node 引擎 WALNUT_API_TOKEN）
    private val processApiToken: String = ByteArray(32)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Volatile
    internal var activeService: WalnutRuntimeService? = null

    private val _lastRuntimeError = MutableStateFlow<String?>(null)
    val lastRuntimeError: StateFlow<String?> = _lastRuntimeError.asStateFlow()

    internal fun reportRuntimeError(message: String?) {
        _lastRuntimeError.value = message?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun clearRuntimeError() {
        _lastRuntimeError.value = null
    }

    fun apiToken(): String = processApiToken

    fun start(context: Context) {
        clearRuntimeError()
        val intent = Intent(context, WalnutRuntimeService::class.java).apply {
            action = ACTION_START
        }
        startServiceCompat(context, intent)
    }

    fun restart(context: Context) {
        clearRuntimeError()
        val intent = Intent(context, WalnutRuntimeService::class.java).apply {
            action = ACTION_RESTART
        }
        startServiceCompat(context, intent)
    }

    /**
     * 安全停机并等待 Node 进程刷盘退出（供备份/恢复前调用）。
     */
    fun stopAndWait(context: Context, timeoutMs: Long = 3500L) {
        val svc = activeService
        if (svc != null) {
            svc.stopAndWaitInternal(timeoutMs)
        }
        runCatching {
            context.stopService(Intent(context, WalnutRuntimeService::class.java))
        }
    }

    fun getApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_API_KEY, "") ?: ""
    }

    fun saveApiKey(context: Context, apiKey: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_API_KEY, apiKey.trim()).apply()
        restart(context)
    }

    fun getModel(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_MODEL, "deepseek-chat") ?: "deepseek-chat"
    }

    data class QwenConfig(
        val apiKey: String = "",
        val region: String = "beijing",
        val workspaceId: String = "",
        val model: String = QWEN_DEFAULT_MODEL,
    ) {
        val configured: Boolean
            get() = apiKey.isNotBlank() && workspaceId.isNotBlank()
    }

    /** 业务空间 ID 去掉空白和零宽字符，并把输入法产生的各种横线统一成 ASCII 连字符。 */
    fun normalizeWorkspaceId(raw: String): String = raw.trim()
        .replace(Regex("[\u2010-\u2015\u2212\uFF0D]"), "-")
        .filterNot { it.isWhitespace() || it == '\u200B' || it == '\uFEFF' }

    fun getQwenConfig(context: Context): QwenConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val region = prefs.getString(KEY_QWEN_REGION, "beijing")?.trim()?.lowercase()?.ifEmpty { "beijing" } ?: "beijing"
        val model = prefs.getString(KEY_QWEN_MODEL, QWEN_DEFAULT_MODEL)?.trim()?.ifEmpty { QWEN_DEFAULT_MODEL } ?: QWEN_DEFAULT_MODEL
        return QwenConfig(
            apiKey = prefs.getString(KEY_QWEN_API_KEY, "") ?: "",
            region = if (region == "singapore") "singapore" else "beijing",
            workspaceId = normalizeWorkspaceId(prefs.getString(KEY_QWEN_WORKSPACE_ID, "") ?: ""),
            model = model,
        )
    }

    fun hasQwenConfig(context: Context): Boolean = getQwenConfig(context).configured

    /** 保存通义千问（听你所听）配置；重启引擎使环境变量生效。 */
    fun saveQwenConfig(context: Context, config: QwenConfig, restartNow: Boolean = true) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_QWEN_API_KEY, config.apiKey.trim())
            .putString(KEY_QWEN_REGION, if (config.region.trim().lowercase() == "singapore") "singapore" else "beijing")
            .putString(KEY_QWEN_WORKSPACE_ID, normalizeWorkspaceId(config.workspaceId))
            .putString(KEY_QWEN_MODEL, config.model.trim().ifEmpty { QWEN_DEFAULT_MODEL })
            .apply()
        if (restartNow) restart(context)
    }

    data class DoubaoConfig(
        val apiKey: String = "",
        val model: String = DOUBAO_DEFAULT_MODEL,
    ) {
        val configured: Boolean
            get() = apiKey.isNotBlank()
    }

    fun getDoubaoConfig(context: Context): DoubaoConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val model = prefs.getString(KEY_DOUBAO_MODEL, DOUBAO_DEFAULT_MODEL)?.trim()?.ifEmpty { DOUBAO_DEFAULT_MODEL } ?: DOUBAO_DEFAULT_MODEL
        return DoubaoConfig(
            apiKey = prefs.getString(KEY_DOUBAO_API_KEY, "") ?: "",
            model = model,
        )
    }

    fun hasDoubaoConfig(context: Context): Boolean = getDoubaoConfig(context).configured

    fun saveDoubaoConfig(context: Context, config: DoubaoConfig, restartNow: Boolean = true) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_DOUBAO_API_KEY, config.apiKey.trim())
            .putString(KEY_DOUBAO_MODEL, config.model.trim().ifEmpty { DOUBAO_DEFAULT_MODEL })
            .apply()
        if (restartNow) restart(context)
    }

    /** 当前用于主动响应的实时语音提供方：qwen 或 doubao。 */
    fun getRealtimeProvider(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = prefs.getString(KEY_REALTIME_PROVIDER, "qwen")?.trim()?.lowercase() ?: "qwen"
        return if (v == "doubao") "doubao" else "qwen"
    }

    fun setRealtimeProvider(context: Context, provider: String, restartNow: Boolean = true) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val normalized = if (provider.trim().lowercase() == "doubao") "doubao" else "qwen"
        prefs.edit().putString(KEY_REALTIME_PROVIDER, normalized).apply()
        if (restartNow) restart(context)
    }

    fun hasActiveRealtimeConfig(context: Context): Boolean =
        if (getRealtimeProvider(context) == "doubao") hasDoubaoConfig(context) else hasQwenConfig(context)

    private fun startServiceCompat(context: Context, intent: Intent) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.onFailure { err ->
            Log.e("WalnutRuntime", "Failed to start WalnutRuntimeService (action=${intent.action})", err)
            reportRuntimeError("后台引擎服务无法启动，请检查系统自启或电池限制后重试")
        }
    }
}

class WalnutRuntimeService : Service() {
    companion object {
        private const val TAG = "WalnutRuntime"
        private const val CHANNEL_ID = "walnut_runtime_channel"
        private const val NOTIFICATION_ID = 8787
        internal const val NODE_NO_PROXY = "127.0.0.1,localhost,::1"

        internal val DEFAULT_LLM_TAINT_ALLOWED_DOMAINS: List<String> = listOf(
            "api.openai.com",
            "api.anthropic.com",
            "generativelanguage.googleapis.com",
            "api.deepseek.com",
            "openrouter.ai",
            "api.moonshot.cn",
            "dashscope.aliyuncs.com",
            "*.maas.aliyuncs.com",
            "openspeech.bytedance.com",
            "ark.cn-beijing.volces.com",
            "api.minimax.chat",
            "api.siliconflow.cn",
            "*.openai.azure.com",
        )

        private val CUSTOM_LLM_URL_ENV_KEYS = listOf(
            "OPENAI_BASE_URL",
            "OPENAI_API_BASE",
            "DEEPSEEK_BASE_URL",
            "ANTHROPIC_BASE_URL",
            "WALNUT_LLM_BASE_URL",
            "LLM_BASE_URL",
        )

        private val CUSTOM_LLM_URL_PREF_KEYS = listOf(
            "llm_base_url",
            "api_base_url",
            "openai_base_url",
            "deepseek_base_url",
            "custom_base_url",
        )

        private val NUMERIC_IP_LITERAL = Regex("^[0-9.]+$|^[0-9a-fA-F:]+$")

        internal fun buildTaintAllowedDomains(extraBaseUrls: Iterable<String> = emptyList()): List<String> {
            val out = LinkedHashSet<String>(DEFAULT_LLM_TAINT_ALLOWED_DOMAINS)
            for (raw in extraBaseUrls) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val uri = runCatching {
                    URI(if ("://" in trimmed) trimmed else "https://$trimmed")
                }.getOrNull() ?: continue
                val host = uri.host?.let { NetworkEgressPolicy.normalizeHost(it) }.orEmpty()
                if (host.isEmpty() || NetworkEgressPolicy.isLocalOrPrivateHost(host)) continue
                if (NUMERIC_IP_LITERAL.matches(host)) {
                    val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
                    if (addr == null || NetworkEgressPolicy.isLocalOrPrivateAddress(addr)) continue
                }
                out.add(host)
            }
            return out.toList()
        }
    }

    private val running = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)
    private val bridgeLock = Any()
    private val egressProxyLock = Any()
    @Volatile
    private var supervisorThread: Thread? = null
    private val nodeProcess = AtomicReference<Process?>(null)
    @Volatile
    private var phoneBridgeServer: PhoneBridgeServer? = null
    @Volatile
    private var sandboxEnv: WalnutSandboxEnv? = null
    @Volatile
    private var nodeEgressProxy: SandboxNetworkProxy? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WalnutRuntimeController.activeService = this
        val sb = WalnutSandboxEnv.get(applicationContext).also { sandboxEnv = it }
        // Non-blocking background Alpine 3.22.7 rootfs preparation — never delays chat/engine startup.
        sb.startBackgroundPrepare()
        ensurePhoneBridgeStarted()
        ensureNotificationChannel()
        val notif = buildNotification(WalnutStrings.forContext(this).runtimeServiceNotifText)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed to enter foreground state", err)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: WalnutRuntimeController.ACTION_START
        if (action == WalnutRuntimeController.ACTION_RESTART) {
            Log.i(TAG, "Restarting in-device DSH runtime...")
            stopNodeProcessAsync {
                if (!destroyed.get() && running.compareAndSet(false, true)) {
                    launchSupervisor()
                }
            }
        } else if (running.compareAndSet(false, true)) {
            launchSupervisor()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val cfg = WalnutAppLinkStore.loadConfig(applicationContext)
        // 只要开启了语音唤醒、事件监听（短信/听你所听/应用通知）或本地引擎仍在服务，绝不因划掉前台而误杀后台！
        if (!cfg.shouldKeepAliveInBackground) {
            Log.i(TAG, "App swiped away with no background listeners or wake word enabled; stopping DSH runtime cleanly.")
            running.set(false)
            stopNodeProcessAsync(1500L) {
                stopSelf()
            }
        } else {
            Log.i(
                TAG,
                "App swiped away; keeping DSH runtime alive (wakeWord=${cfg.isWakeWordActive}, ambient=${cfg.ambientListeningEnabled}, sms=${cfg.smsEnabled}).",
            )
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        if (WalnutRuntimeController.activeService === this) {
            WalnutRuntimeController.activeService = null
        }
        running.set(false)
        supervisorThread?.interrupt()
        stopNodeProcessAsync(2500L) {
            stopPhoneBridge()
            stopNodeEgressProxy()
        }
        super.onDestroy()
    }

    internal fun stopAndWaitInternal(timeoutMs: Long = 3500L) {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(500L)
        running.set(false)
        val gracefulMs = (timeoutMs - 500L).coerceIn(500L, 2500L)
        stopNodeProcess(gracefulMs)
        val thread = supervisorThread
        thread?.interrupt()
        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        if (thread != null && thread !== Thread.currentThread() && remaining > 0L) {
            runCatching { thread.join(remaining) }
        }
    }

    private fun ensurePhoneBridgeStarted(): PhoneBridgeServer? {
        val existing = phoneBridgeServer
        if (existing != null && existing.port > 0) return existing
        synchronized(bridgeLock) {
            val locked = phoneBridgeServer
            if (locked != null && locked.port > 0) return locked
            return runCatching {
                val sb = sandboxEnv ?: WalnutSandboxEnv.get(applicationContext).also { sandboxEnv = it }
                val server = PhoneBridgeServer(applicationContext, sandboxEnv = sb)
                server.start()
                phoneBridgeServer = server
                Log.i(TAG, "PhoneBridgeServer started at ${server.baseUrl}")
                server
            }.onFailure { err ->
                Log.e(TAG, "Failed to start PhoneBridgeServer", err)
            }.getOrNull()
        }
    }

    private fun stopPhoneBridge() {
        val server = synchronized(bridgeLock) {
            phoneBridgeServer.also { phoneBridgeServer = null }
        }
        if (server != null) {
            runCatching { server.stop() }
        }
    }

    private fun collectConfiguredCustomBaseUrls(env: Map<String, String>): List<String> {
        val urls = ArrayList<String>()
        for (key in CUSTOM_LLM_URL_ENV_KEYS) {
            env[key]?.trim()?.takeIf { it.isNotEmpty() }?.let { urls += it }
        }
        runCatching {
            val prefs = getSharedPreferences("walnut_runtime_config", Context.MODE_PRIVATE)
            for (key in CUSTOM_LLM_URL_PREF_KEYS) {
                prefs.getString(key, null)?.trim()?.takeIf { it.isNotEmpty() }?.let { urls += it }
            }
        }
        return urls
    }

    private fun ensureNodeEgressProxyStarted(env: Map<String, String>): SandboxNetworkProxy? {
        val allowed = buildTaintAllowedDomains(collectConfiguredCustomBaseUrls(env))
        val existing = nodeEgressProxy
        if (existing != null && existing.isRunning()) {
            existing.policy = existing.policy.copy(taintAllowedDomains = allowed)
            return existing
        }
        synchronized(egressProxyLock) {
            val locked = nodeEgressProxy
            if (locked != null && locked.isRunning()) {
                locked.policy = locked.policy.copy(taintAllowedDomains = allowed)
                return locked
            }
            return runCatching {
                val sb = sandboxEnv ?: WalnutSandboxEnv.get(applicationContext).also { sandboxEnv = it }
                val sharedVault = sb.secretVault ?: SandboxSecretVault.shared
                val proxy = SandboxNetworkProxy(
                    policy = SandboxProxyPolicy(
                        blockLocalAndPrivate = true,
                        secretVault = sharedVault,
                        taintAllowedDomains = allowed,
                    ),
                    onAudit = { decision, host, detail ->
                        PhoneSecurityAudit.record(
                            taskId = "node_runtime",
                            tool = "node_egress_proxy",
                            packageName = host,
                            decision = decision,
                            category = "NODE_NETWORK",
                            detail = detail,
                        )
                        if (decision.contains("DENY") || decision.contains("BLOCK")) {
                            Log.w(TAG, "[node-proxy:$decision] host=$host detail=$detail")
                        } else {
                            Log.i(TAG, "[node-proxy:$decision] host=$host detail=$detail")
                        }
                    },
                )
                proxy.start()
                PrivacyTaintRegistry.register(proxy)
                nodeEgressProxy = proxy
                Log.i(TAG, "Node egress proxy started at ${proxy.proxyUrl}")
                proxy
            }.onFailure { err ->
                Log.e(TAG, "Failed to start Node egress proxy", err)
            }.getOrNull()
        }
    }

    private fun stopNodeEgressProxy() {
        val proxy = synchronized(egressProxyLock) {
            nodeEgressProxy.also { nodeEgressProxy = null }
        }
        if (proxy != null) {
            PrivacyTaintRegistry.unregister(proxy)
            runCatching { proxy.stop() }
        }
    }

    private fun launchSupervisor() {
        running.set(true)
        WalnutRuntimeController.clearRuntimeError()
        supervisorThread = Thread({
            try {
                val runtimeDir = ensureRuntimeExtracted()
                val dataDir = File(filesDir, "walnut-data").apply { mkdirs() }
                val nodeBin = File(applicationInfo.nativeLibraryDir, "libwalnut_node.so")
                if (!nodeBin.exists()) {
                    Log.e(TAG, "Missing embedded Node binary: ${nodeBin.absolutePath}")
                    WalnutRuntimeController.reportRuntimeError("内置引擎组件缺失，请尝试重新安装应用")
                    running.set(false)
                    return@Thread
                }

                var consecutiveQuickCrashes = 0
                val maxQuickCrashes = 5
                while (running.get()) {
                    val startedAt = System.currentTimeMillis()
                    var lastFailureDetail: String? = null
                    try {
                        val exitCode = runNodeOnce(nodeBin, runtimeDir, dataDir)
                        Log.w(TAG, "Node runtime exited with code=$exitCode")
                        lastFailureDetail = "退出码 $exitCode"
                    } catch (e: InterruptedException) {
                        break
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed to run embedded Node runtime", t)
                        lastFailureDetail = t.message?.take(60) ?: t.javaClass.simpleName
                    }
                    if (!running.get()) break

                    val uptimeMs = System.currentTimeMillis() - startedAt
                    if (uptimeMs >= 15_000L) {
                        consecutiveQuickCrashes = 0
                        WalnutRuntimeController.clearRuntimeError()
                    } else {
                        consecutiveQuickCrashes += 1
                    }

                    if (consecutiveQuickCrashes >= maxQuickCrashes) {
                        val reason = lastFailureDetail?.let { "（$it）" }.orEmpty()
                        Log.e(TAG, "Node runtime crashed $consecutiveQuickCrashes times quickly; pausing auto-restart")
                        WalnutRuntimeController.reportRuntimeError("本地引擎连续异常退出$reason，已暂停自动重启，请点击重试")
                        break
                    }

                    val backoffMs = (1500L shl (consecutiveQuickCrashes - 1).coerceIn(0, 3)).coerceAtMost(12_000L)
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Runtime supervisor crashed", t)
                WalnutRuntimeController.reportRuntimeError("本地引擎初始化失败：${t.message?.take(80) ?: "未知异常"}")
            } finally {
                running.set(false)
            }
        }, "walnut-node-supervisor").apply {
            isDaemon = true
            start()
        }
    }

    private fun runNodeOnce(nodeBin: File, runtimeDir: File, dataDir: File): Int {
        val entry = File(runtimeDir, "src/bin/server.mjs")
        val cacert = File(runtimeDir, "cacert.pem")
        val pb = ProcessBuilder(nodeBin.absolutePath, entry.absolutePath)
            .directory(dataDir)
            .redirectErrorStream(true)

        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
        env["HOME"] = filesDir.absolutePath
        env["TMPDIR"] = cacheDir.absolutePath
        env["WALNUT_DATA_DIR"] = dataDir.absolutePath
        env["WALNUT_HOST"] = "127.0.0.1"
        env["WALNUT_PORT"] = "8787"
        env["WALNUT_API_TOKEN"] = WalnutRuntimeController.apiToken()
        env["WALNUT_WATCH_PARENT_STDIN"] = "1"
        env["WALNUT_MODEL"] = WalnutRuntimeController.getModel(this)
        if (cacert.exists()) {
            env["SSL_CERT_FILE"] = cacert.absolutePath
            env["NODE_EXTRA_CA_CERTS"] = cacert.absolutePath
        }
        val savedKey = WalnutRuntimeController.getApiKey(this)
        if (savedKey.isNotBlank()) {
            env["DEEPSEEK_API_KEY"] = savedKey
        }
        val qwen = WalnutRuntimeController.getQwenConfig(this)
        if (qwen.apiKey.isNotBlank()) {
            env["QWEN_API_KEY"] = qwen.apiKey.trim()
        }
        env["WALNUT_QWEN_REGION"] = qwen.region
        if (qwen.workspaceId.isNotBlank()) {
            env["WALNUT_QWEN_WORKSPACE_ID"] = qwen.workspaceId.trim()
        }
        env["WALNUT_QWEN_MODEL"] = qwen.model.ifBlank { WalnutRuntimeController.QWEN_DEFAULT_MODEL }
        val doubao = WalnutRuntimeController.getDoubaoConfig(this)
        if (doubao.apiKey.isNotBlank()) {
            env["DOUBAO_API_KEY"] = doubao.apiKey.trim()
        }
        env["WALNUT_DOUBAO_MODEL"] = doubao.model.ifBlank { WalnutRuntimeController.DOUBAO_DEFAULT_MODEL }
        env["WALNUT_REALTIME_PROVIDER"] = WalnutRuntimeController.getRealtimeProvider(this)
        val bridge = ensurePhoneBridgeStarted()
        if (bridge != null && bridge.baseUrl.isNotBlank()) {
            env["WALNUT_PHONE_BRIDGE_URL"] = bridge.baseUrl
            env["WALNUT_PHONE_BRIDGE_TOKEN"] = bridge.token
        }
        val sb = sandboxEnv ?: WalnutSandboxEnv.get(applicationContext).also { sandboxEnv = it }
        sb.workspacesDir.mkdirs()
        env["WALNUT_SANDBOX_WORKSPACES_DIR"] = sb.workspacesDir.absolutePath

        val egressProxy = ensureNodeEgressProxyStarted(env)
        if (egressProxy != null && egressProxy.proxyUrl.isNotBlank()) {
            val proxyUrl = egressProxy.proxyUrl
            env["HTTP_PROXY"] = proxyUrl
            env["HTTPS_PROXY"] = proxyUrl
            env["http_proxy"] = proxyUrl
            env["https_proxy"] = proxyUrl
            env["NODE_USE_ENV_PROXY"] = "1"
            env["NO_PROXY"] = NODE_NO_PROXY
            env["no_proxy"] = NODE_NO_PROXY
        }

        Log.i(TAG, "Starting in-device Node: ${nodeBin.absolutePath} ${entry.absolutePath}")
        val proc = pb.start()
        nodeProcess.set(proc)
        // Keep a strong reference to child stdin pipe for the lifetime of the process so GC never closes it early.
        val parentHeartbeatPipe = proc.outputStream

        try {
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    Log.i(TAG, "[node] $line")
                }
            }
            return proc.waitFor()
        } finally {
            runCatching { parentHeartbeatPipe.close() }
        }
    }

    private fun stopNodeProcess(gracefulTimeoutMs: Long = 2500L) {
        terminateProcess(nodeProcess.getAndSet(null), gracefulTimeoutMs)
    }

    private fun stopNodeProcessAsync(
        gracefulTimeoutMs: Long = 2500L,
        onComplete: (() -> Unit)? = null,
    ) {
        val proc = nodeProcess.getAndSet(null)
        Thread({
            try {
                terminateProcess(proc, gracefulTimeoutMs)
            } finally {
                onComplete?.invoke()
            }
        }, "walnut-node-stopper").apply {
            isDaemon = true
            start()
        }
    }

    private fun terminateProcess(proc: Process?, gracefulTimeoutMs: Long) {
        if (proc != null) {
            runCatching { proc.destroy() }
            val exited = runCatching {
                proc.waitFor(gracefulTimeoutMs, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!exited) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.waitFor(500L, TimeUnit.MILLISECONDS) }
            }
        }
    }

    private fun ensureRuntimeExtracted(): File {
        val runtimeDir = File(filesDir, "walnut-runtime")
        val stampFile = File(runtimeDir, ".extracted_version")
        val assetVersion = assets.open("walnut-runtime.version").bufferedReader().use { it.readText().trim() }

        if (stampFile.exists() && stampFile.readText().trim() == assetVersion && File(runtimeDir, "src/bin/server.mjs").exists()) {
            Log.i(TAG, "Embedded runtime up to date (version=$assetVersion)")
            return runtimeDir
        }

        Log.i(TAG, "Extracting embedded walnut-runtime (version=$assetVersion)...")
        val tmpDir = File(filesDir, "walnut-runtime-staging")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        val canonicalBase = tmpDir.canonicalPath + File.separator
        val buffer = ByteArray(16 * 1024)
        ZipInputStream(BufferedInputStream(assets.open("walnut-runtime.zip"))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(tmpDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalBase)) {
                    throw SecurityException("Blocked zip slip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read <= 0) break
                            fos.write(buffer, 0, read)
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        File(tmpDir, ".extracted_version").writeText(assetVersion)
        if (runtimeDir.exists()) runtimeDir.deleteRecursively()
        if (!tmpDir.renameTo(runtimeDir)) {
            tmpDir.copyRecursively(runtimeDir, overwrite = true)
            tmpDir.deleteRecursively()
        }
        Log.i(TAG, "Embedded walnut-runtime extracted cleanly to ${runtimeDir.absolutePath}")
        return runtimeDir
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val s = WalnutStrings.forContext(this)
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                s.runtimeServiceChannelName,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = s.runtimeServiceChannelDesc
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val s = WalnutStrings.forContext(this)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(s.appName)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }
}
