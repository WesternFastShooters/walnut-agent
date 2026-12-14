package ai.pieto.app.phone

import ai.pieto.app.phone.a11y.MainScreenDriver
import ai.pieto.app.phone.a11y.PhoneA11yService
import ai.pieto.app.phone.background.BackgroundControl
import ai.pieto.app.phone.background.BackgroundDisplay
import ai.pieto.app.phone.background.BackgroundPreview
import ai.pieto.app.phone.background.Proto
import ai.pieto.app.phone.shell.AndroidShellController
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.time.ZoneId

/**
 * Compatibility facade referenced by verbatim DSH-Go [BackgroundControl] and
 * [ai.pieto.app.phone.background.PrivilegedKeepJob].
 */
object PhoneControl {
    @Volatile
    private var activeEnv: PietoPhoneEnv? = null

    fun attach(env: PietoPhoneEnv) {
        activeEnv = env
    }

    fun detach(env: PietoPhoneEnv) {
        if (activeEnv === env) activeEnv = null
    }

    fun peek(): PietoPhoneEnv? = activeEnv

    fun switchedOn(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true
}

/**
 * Pieto's [PhoneEnv] implementation wiring real DSH-Go:
 * - [PhoneCore] + [PhoneTasks] + [SafetyGate]
 * - Main screen: [PhoneA11yService] / [MainScreenDriver] + [SystemActions] + ML Kit OCR
 * - Background virtual display (Android 14+): [BackgroundControl] / [BackgroundDisplay] / [BackgroundPreview]
 * - Privileged Android shell: [AndroidShellController] (`android_shell`)
 * - Live UI bridge: [PietoBubbleGate] + [PietoPreviewTap] (feeds `PhoneLiveBubbleCard` directly)
 */
class PietoPhoneEnv(
    private val context: Context,
    val bubbleGate: PietoBubbleGate = PietoBubbleGate.shared,
    private val previewTap: PietoPreviewTap = PietoPreviewTap.shared,
) : PhoneEnv {
    companion object {
        private const val TAG = "PietoPhoneEnv"

        fun peek(): PietoPhoneEnv? = PhoneControl.peek()
    }

    private val appContext: Context = context.applicationContext ?: context
    private val systemActions = SystemActions(appContext)
    private val keyguard = runCatching { appContext.getSystemService(KeyguardManager::class.java) }.getOrNull()
    private val power = runCatching { appContext.getSystemService(PowerManager::class.java) }.getOrNull()

    @Volatile
    private var currentPolicies: PhonePolicies = PhonePolicies()

    val tasks: PhoneTasks = PhoneTasks()
    val actionLog: ActionLog = ActionLog()
    val worker: SerialWorker = SerialWorker("pieto-phone")
    val core: PhoneCore = PhoneCore(
        env = this,
        tasks = tasks,
        log = actionLog,
        worker = worker,
    )

    val photos: PhonePhotos = PhonePhotos(appContext, ::zone)

    /** Real DSH-Go Android 14+ virtual-display controller (Shizuku / Sui / Root / wireless self-ADB). */
    val background: BackgroundControl? by lazy {
        runCatching {
            BackgroundControl.get(appContext).also { bg ->
                bg.localOcrAllowed = { target ->
                    enabled() && !isLocked() &&
                        target.packageName != appContext.packageName &&
                        target.packageName !in currentPolicies.denyPackages
                }
                bg.onPreviewChanged = {
                    syncBackgroundPreviewConsumer()
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "BackgroundControl unavailable in current environment: ${err.message}")
        }.getOrNull()
    }

    /** Real DSH-Go privileged Android shell controller (Shizuku / wireless self-ADB). */
    val shell: AndroidShellController? by lazy {
        runCatching {
            AndroidShellController(appContext)
        }.onFailure { err ->
            Log.w(TAG, "AndroidShellController unavailable in current environment: ${err.message}")
        }.getOrNull()
    }

    private val previewConsumerToken = Any()
    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }

    private val backgroundPreview: BackgroundPreview? by lazy {
        val bg = background ?: return@lazy null
        runCatching {
            BackgroundPreview(
                context = appContext,
                target = bg::previewTarget,
                allowed = { taskId ->
                    val snap = tasks.snapshot()
                    snap.active && snap.id == taskId && !isLocked()
                },
                onSettingChanged = {},
            )
        }.getOrNull()
    }

    @Volatile
    private var lastBackgroundDriver: BackgroundDisplay? = null

    /**
     * Optional override hook for tests or custom virtual display drivers.
     * When null, delegates directly to DSH-Go [BackgroundControl.driverForTask].
     */
    @Volatile
    var backgroundDriverSupplier: ((PhoneTasks.Owner?) -> PhoneDriver?)? = null

    /**
     * Optional override hook for tests or custom shell executors.
     * When null, delegates directly to DSH-Go [AndroidShellController.execute].
     */
    @Volatile
    var androidShellSupplier: (() -> PhoneShellExecutor?)? = null

    init {
        PhoneControl.attach(this)
        (appContext as? Application)?.let { AppVisibility.register(it) }
        PhoneRegistry.overlayGate = bubbleGate
        PhoneRegistry.policies = ::policies
        PhoneRegistry.unlocks = { currentPolicies.unlocks }
        PhoneRegistry.controlListener = object : ControlListener {
            override fun onStopAllRequested(reason: String, source: PhoneTasks.StopSource) {
                Log.i(TAG, "Stop all requested ($source): $reason")
                tasks.stop(reason, source)
                shell?.cancelAll()
                bubbleGate.abortAll(reason)
            }

            override fun onAccessibilityChanged(connected: Boolean) {
                Log.i(TAG, "Accessibility service connected=$connected")
            }
        }
        tasks.addListener { snap ->
            if (!snap.active) {
                val activeOwner = lastBackgroundDriver
                if (activeOwner != null) {
                    runCatching { background?.endTask(snap.id) }
                    lastBackgroundDriver = null
                }
                detachBackgroundPreviewConsumer()
            } else {
                syncBackgroundPreviewConsumer()
            }
        }
    }

    override val installedPackage: String
        get() = appContext.packageName

    override fun enabled(): Boolean = true

    override fun policies(): PhonePolicies = currentPolicies

    fun updatePolicies(next: PhonePolicies) {
        currentPolicies = next
    }

    override fun isLocked(): Boolean {
        val screenOff = power?.isInteractive == false
        val locked = keyguard?.isKeyguardLocked == true
        return screenOff || locked
    }

    override fun gate(): UserGate = bubbleGate

    override fun driver(screen: PhoneScreen): PhoneDriver? {
        if (screen == PhoneScreen.MAIN) return PhoneRegistry.mainDriver
        val owner = tasks.activeOwner()
        return if (owner != null) driver(PhoneScreen.BACKGROUND, owner) else backgroundDriverSupplier?.invoke(null)
    }

    override fun driver(screen: PhoneScreen, owner: PhoneTasks.Owner): PhoneDriver? {
        if (screen == PhoneScreen.MAIN) return PhoneRegistry.mainDriver
        backgroundDriverSupplier?.let { supplier ->
            return supplier.invoke(owner).also { drv ->
                if (drv is BackgroundDisplay) lastBackgroundDriver = drv
            }
        }
        val bg = background ?: return null
        return runCatching {
            bg.driverForTask(owner, { tasks.isCurrent(owner) }) { commit ->
                tasks.runIfCurrent(owner, commit)
            }
        }.getOrNull()?.also { drv ->
            lastBackgroundDriver = drv
            syncBackgroundPreviewConsumer()
        }
    }

    override fun beforeHandoff(screen: PhoneScreen, owner: PhoneTasks.Owner): String? {
        if (screen != PhoneScreen.BACKGROUND) return null
        val bg = background ?: return null
        if (!bg.hasTask(owner)) return null
        return "后台屏和应用已保留，停在刚才的页面。需要亲自操作时请在主屏接手，完成后返回撇脱继续。"
    }

    override fun a11yState(): A11yState = when {
        PhoneA11yService.isConnected() && PhoneRegistry.mainDriver != null -> A11yState.CONNECTED
        PhoneA11yService.isEnabled(appContext) -> A11yState.ENABLED_NOT_CONNECTED
        else -> A11yState.DISABLED
    }

    override fun backgroundUnavailable(): String {
        val status = backgroundStatus()
        val reason = (status["reason"] as? String)?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        return "不打扰模式（后台虚拟屏）暂不可用$reason；当前请在主屏执行操作（background: false），或先配置 Shizuku / Sui / Root / 无线调试自连 ADB。"
    }

    override fun androidShell(): PhoneShellExecutor? {
        androidShellSupplier?.let { return it.invoke() }
        val controller = shell ?: return null
        return PhoneShellExecutor { ownerId, command, timeoutMs, live, confirm ->
            controller.execute(ownerId, command, timeoutMs, live, confirm)
        }
    }

    override fun system(): SystemApi = systemActions

    override fun zone(): ZoneId = ZoneId.systemDefault()

    override fun notifyFix(kind: String) {
        Log.i(TAG, "Phone fix hint: $kind")
    }

    internal fun mainDriver(): MainScreenDriver? = PhoneRegistry.mainDriver as? MainScreenDriver

    internal fun activeBackgroundDriver(): BackgroundDisplay? {
        val owner = tasks.activeOwner()
        if (owner != null) {
            background?.previewTarget(owner.taskId)?.driver?.let { return it }
        }
        return lastBackgroundDriver
    }

    internal fun latestBackgroundAppInfo(): Pair<String?, String?> =
        activeBackgroundDriver()?.latestAppInfo() ?: (null to null)

    internal fun latestBackgroundScreenId(): String? =
        activeBackgroundDriver()?.latestScreenId()

    /**
     * Pulls one lightweight JPEG preview frame from the active background virtual display
     * and publishes it straight into [PietoPreviewTap] (feeding `PhoneLiveBubbleCard`).
     */
    fun captureBackgroundPreviewFrame(): Boolean {
        val driver = activeBackgroundDriver() ?: return false
        if (driver.previewClosed()) return false
        val req = Bundle().apply {
            putString(Proto.OP, Proto.OP_PREVIEW)
            putString(Proto.OWNER, driver.ownerToken)
            putBoolean(Proto.PREVIEW_ENABLED, true)
            putLong(Proto.PREVIEW_AFTER_SEQUENCE, -1L)
        }
        val reply = runCatching { driver.tryPreview(req) }.getOrNull() ?: return false
        return publishBackgroundPreviewBundle(reply)
    }

    internal fun publishBackgroundPreviewBundle(reply: Bundle): Boolean {
        if (!reply.getBoolean(Proto.OK, false)) return false
        val state = reply.getString(Proto.PREVIEW_STATE)
        return when (state) {
            "protected" -> {
                runCatching { previewTap.publishProtectedPlaceholder() }
                true
            }
            "frame" -> {
                val bytes = reply.getByteArray(Proto.PREVIEW_BYTES)
                if (bytes != null && bytes.isNotEmpty()) {
                    previewTap.publishJpeg(bytes)
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    internal fun publishBackgroundPreviewEvent(event: Map<String, Any?>) {
        when (event["state"]) {
            "protected" -> runCatching { previewTap.publishProtectedPlaceholder() }
            "frame" -> {
                val bytes = event["imageBytes"] as? ByteArray
                if (bytes != null && bytes.isNotEmpty()) {
                    previewTap.publishJpeg(bytes)
                }
            }
        }
    }

    private fun syncBackgroundPreviewConsumer() {
        val handler = mainHandler ?: return
        val preview = backgroundPreview ?: return
        val taskId = tasks.activeOwner()?.taskId ?: return
        if (background?.previewTarget(taskId) == null) return
        handler.post {
            runCatching {
                if (!preview.enabled) preview.setEnabled(true)
                preview.addConsumer(
                    owner = previewConsumerToken,
                    taskId = taskId,
                    kind = BackgroundPreview.ConsumerKind.APP_DIALOG,
                    onFrame = ::publishBackgroundPreviewEvent,
                )
            }
        }
    }

    private fun detachBackgroundPreviewConsumer() {
        val handler = mainHandler ?: return
        val preview = backgroundPreview ?: return
        handler.post {
            runCatching { preview.removeConsumer(previewConsumerToken) }
        }
    }

    /**
     * Inspects background-control readiness/backend (shizuku / sui / root / adb / unavailable)
     * without starting any privileged process.
     */
    fun backgroundStatus(): Map<String, Any?> {
        val raw = runCatching { background?.status() }.getOrNull()
        if (raw == null) {
            return linkedMapOf(
                "ready" to false,
                "backend" to "unavailable",
                "mode" to "off",
                "androidSupported" to (Build.VERSION.SDK_INT >= 34),
                "reason" to "后台虚拟屏控制器不可用",
            )
        }
        val mode = (raw["mode"] as? String)?.ifBlank { "off" } ?: "off"
        val ready = raw["ready"] == true
        val backend = when {
            mode in setOf("shizuku", "sui", "root", "adb") -> mode
            else -> "unavailable"
        }
        return LinkedHashMap<String, Any?>(raw).apply {
            put("ready", ready)
            put("backend", backend)
            put("mode", mode)
            putIfAbsent("androidSupported", Build.VERSION.SDK_INT >= 34)
        }
    }

    fun shellStatus(): Map<String, Any?> {
        val raw = runCatching { shell?.status() }.getOrNull()
        if (raw != null) return raw
        return linkedMapOf(
            "v" to 1,
            "enabled" to false,
            "backend" to "unavailable",
            "ready" to false,
            "reasonCode" to "unavailable",
        )
    }

    fun isMainReady(): Boolean = PhoneRegistry.mainDriver?.availability()?.ok == true

    fun stopActiveTask(reason: String) {
        val activeId = tasks.snapshot().id
        tasks.stop(reason, PhoneTasks.StopSource.USER)
        (PhoneRegistry.mainDriver as? MainScreenDriver)?.abort()
        runCatching { shell?.cancel(activeId) }
        runCatching { background?.endTask(activeId) }
        detachBackgroundPreviewConsumer()
        bubbleGate.abortAll(reason)
    }

    fun shutdown() {
        tasks.stop("bridge_stopped", PhoneTasks.StopSource.ENVIRONMENT)
        runCatching { shell?.cancelAll() }
        detachBackgroundPreviewConsumer()
        bubbleGate.abortAll("bridge_stopped")
        PhoneControl.detach(this)
    }
}
