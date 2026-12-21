package ai.walnut.app.phone.setup

import ai.walnut.app.MainActivity
import ai.walnut.app.phone.adb.AdbConnectPort
import ai.walnut.app.phone.adb.AdbConnection
import ai.walnut.app.phone.adb.AdbPairing
import ai.walnut.app.phone.adb.AdbPairingException
import ai.walnut.app.phone.adb.AdbServiceTypes
import ai.walnut.app.phone.adb.AndroidAdb
import ai.walnut.app.phone.adb.LocalPortScan
import ai.walnut.app.phone.adb.NioPortScanner
import ai.walnut.app.phone.adb.NsdAdbServiceFinder
import ai.walnut.app.phone.adb.PortCache
import ai.walnut.app.phone.a11y.PhoneA11yService
import ai.walnut.app.phone.a11y.breadthFirst
import ai.walnut.app.phone.a11y.SystemPickers
import ai.walnut.app.phone.core.HelperHandoff
import ai.walnut.app.phone.shell.HelperHub
import ai.walnut.app.phone.shell.IWalnutShell
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Display
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.security.MessageDigest

/**
 * 手机操作的一次性配对与后台助手启动。
 *
 * 用户点引导页第 5 步后：借无障碍替用户打开开发者选项、无线调试和配对窗口（系统确认框由用户点），
 * 从屏幕上读出 6 位配对码，走本机 adb 配对，随后经本机无线调试端口启动后台手机操作助手。
 * 配对钥匙存在 App 私有目录，配对一次以后手机重启前都能自动重连。
 */
object WalnutPhoneSetupManager {
    enum class Phase { Idle, Preparing, AwaitingConfirm, WaitingForWindow, Pairing, Connecting, Ready, Manual, Failed }

    enum class Failure { AndroidTooOld, A11yMissing, SettingsUnavailable, PairingFailed, ConnectFailed, ManualTimeout }

    data class SetupState(
        val phase: Phase = Phase.Idle,
        val failure: Failure? = null,
        val checking: Boolean = false,
    )

    private const val TAG = "WalnutPairing"
    private const val PREFS = "walnut_phone_setup"
    private const val KEY_PAIRED = "paired"
    private const val KEY_PORT = "connect_port"
    private const val KEY_BROWSER_WARNED = "wifi_note"
    private const val WIZARD_TIMEOUT_MS = 300_000L
    private const val READ_CODE_TIMEOUT_MS = 180_000L
    private const val HANDOFF_WAIT_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(SetupState())
    val state: StateFlow<SetupState> = _state.asStateFlow()

    private val connectLock = Mutex()
    private val pairLock = Mutex()
    private var wizardJob: Job? = null
    private var watchdogJob: Job? = null
    private val triedCodes = HashSet<String>()

    @Volatile
    private var started = false

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isPaired(context: Context): Boolean = prefs(context).getBoolean(KEY_PAIRED, false)

    fun isHelperReady(context: Context): Boolean = HelperHub.get(context).isConnected()

    /** 应用启动时调一次：后台看着助手，掉了就经已配对的无线调试重连。 */
    @Synchronized
    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        started = true
        watchdogJob = scope.launch {
            while (true) {
                val hub = HelperHub.get(app)
                if (isPaired(app) && !hub.isConnected()) {
                    val ok = runCatching { connectAndLaunch(app) }.getOrNull() == true
                    if (ok && (_state.value.phase == Phase.Idle || _state.value.phase == Phase.Failed)) {
                        _state.value = SetupState(phase = Phase.Ready)
                    }
                }
                delay(if (hub.isConnected()) 20_000L else 6_000L)
            }
        }
    }

    /** 其他人（后台控制、引擎）要用手机助手时调：已配对就立刻试一次连接。 */
    fun ensureHelper(context: Context) {
        val app = context.applicationContext
        if (!isPaired(app) || HelperHub.get(app).isConnected()) return
        scope.launch {
            val ok = runCatching { connectAndLaunch(app) }.getOrNull() == true
            if (ok && (_state.value.phase == Phase.Idle || _state.value.phase == Phase.Failed)) {
                _state.value = SetupState(phase = Phase.Ready)
            }
        }
    }

    /** 点「开始配对」/「重新配对」。 */
    fun startPairing(context: Context) {
        val app = context.applicationContext
        wizardJob?.cancel()
        triedCodes.clear()
        _state.value = SetupState(phase = Phase.Preparing)
        wizardJob = scope.launch { runWizard(app) }
    }

    fun cancelWizard() {
        wizardJob?.cancel()
        wizardJob = null
        if (_state.value.phase != Phase.Ready && _state.value.phase != Phase.Idle) {
            _state.value = SetupState(phase = Phase.Idle)
        }
    }

    /** 没自动读到时，用户在引导页手动填配对码和端口。 */
    fun submitCode(context: Context, rawCode: String, rawPort: String, onInvalid: () -> Unit) {
        val app = context.applicationContext
        val code = PairingCode.normalize(rawCode)
        if (code == null) {
            onInvalid()
            return
        }
        val port = if (rawPort.isBlank()) null else PairingCode.port(rawPort)
        if (rawPort.isNotBlank() && port == null) {
            onInvalid()
            return
        }
        _state.value = SetupState(phase = Phase.Pairing)
        scope.launch {
            val ok = pairAndConnect(app, code, port)
            if (!ok && _state.value.phase == Phase.Pairing) {
                _state.value = SetupState(phase = Phase.Manual, failure = Failure.PairingFailed)
            }
        }
    }

    private suspend fun runWizard(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            _state.value = SetupState(phase = Phase.Failed, failure = Failure.AndroidTooOld)
            return
        }
        val service = PhoneA11yService.instance.value
        if (service == null) {
            _state.value = SetupState(phase = Phase.Failed, failure = Failure.A11yMissing)
            return
        }
        val profile = DeveloperOptionsProfiles.forDevice()
        Log.i(TAG, "wizard start: sdk=${Build.VERSION.SDK_INT} profile=$profile")
        if (profile == null) {
            _state.value = SetupState(phase = Phase.Failed, failure = Failure.SettingsUnavailable)
            return
        }
        _state.value = SetupState(phase = Phase.Preparing)
        var reader: Job? = null
        try {
            withTimeoutOrNull(WIZARD_TIMEOUT_MS) {
                val devOn = runCatching { DeveloperSettings.developerOptions(app.contentResolver) }.getOrElse {
                    Log.w(TAG, "read developer options failed", it); false
                }
                Log.i(TAG, "developer options enabled=$devOn")
                if (!devOn) {
                    val entry = when (profile.start) {
                        DeveloperOptionsStart.AboutPhone -> DeveloperSettings.aboutPhone()
                        DeveloperOptionsStart.DeveloperOptions -> DeveloperSettings.developerOptionsPage()
                    }
                    val launchedAbout = openSettings(app, entry, newTask = true)
                    Log.i(TAG, "open about/developer settings=$launchedAbout")
                    if (!launchedAbout) {
                        _state.value = SetupState(phase = Phase.Failed, failure = Failure.SettingsUnavailable)
                        return@withTimeoutOrNull
                    }
                    _state.value = SetupState(phase = Phase.AwaitingConfirm)
                    val enabled = DeveloperOptionsNavigator.enable(app, profile) { confirming ->
                        if (confirming && _state.value.phase != Phase.Pairing && _state.value.phase != Phase.Connecting && _state.value.phase != Phase.Ready) {
                            _state.value = SetupState(phase = Phase.AwaitingConfirm)
                        }
                    }
                    Log.i(TAG, "developer options enable result=$enabled")
                    if (!enabled) {
                        _state.value = SetupState(phase = Phase.Failed, failure = Failure.SettingsUnavailable)
                        returnFromSettings(app)
                        return@withTimeoutOrNull
                    }
                }
                val launchedWireless = openSettings(app, DeveloperSettings.wirelessDebuggingPage(), newTask = true)
                Log.i(TAG, "open wireless settings=$launchedWireless")
                if (!launchedWireless) {
                    _state.value = SetupState(phase = Phase.Failed, failure = Failure.SettingsUnavailable)
                    return@withTimeoutOrNull
                }
                _state.value = SetupState(phase = Phase.WaitingForWindow)
                val opened = WirelessPairingNavigator.openPairing(app, profile.wirelessLayout) { confirming ->
                    if (_state.value.phase == Phase.WaitingForWindow) {
                        _state.value = SetupState(phase = if (confirming) Phase.AwaitingConfirm else Phase.WaitingForWindow)
                    }
                }
                Log.i(TAG, "openPairing result=$opened")
                if (!opened) {
                    if (_state.value.phase != Phase.Pairing && _state.value.phase != Phase.Connecting && _state.value.phase != Phase.Ready) {
                        _state.value = SetupState(phase = Phase.Manual, failure = Failure.SettingsUnavailable)
                        returnFromSettings(app)
                    }
                    return@withTimeoutOrNull
                }
                // 配对窗口已打开，开始读屏上的配对码
                reader = scope.launch { readPairingScreen(app, service) }
                reader.join()
            }
            val phase = _state.value.phase
            if (phase == Phase.Pairing) {
                _state.value = SetupState(phase = Phase.Manual, failure = Failure.ManualTimeout)
                returnFromSettings(app)
            } else if (phase == Phase.Manual) {
                returnFromSettings(app)
            } else if (phase != Phase.Ready && phase != Phase.Connecting) {
                _state.value = SetupState(phase = Phase.Manual, failure = Failure.ManualTimeout)
                returnFromSettings(app)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pairing wizard failed", e)
            _state.value = SetupState(phase = Phase.Failed, failure = Failure.PairingFailed)
            returnFromSettings(app)
        } finally {
            reader?.cancel()
        }
    }

    /** 打开系统设置页；失败时返回 false，交给引导页提示。 */
    private fun openSettings(context: Context, intents: List<Intent>, newTask: Boolean): Boolean = intents.any { intent ->
        val target = DeveloperOptionsNavigator.trustedSettingsIntent(context, intent) ?: return@any false
        if (newTask) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(target) }.isSuccess
    }

    /** 看着系统设置窗口：配对窗口里同时出现 6 位数字和端口就自动配对。 */
    private suspend fun readPairingScreen(app: Context, service: PhoneA11yService) {
        val settings = SystemPickers.settingsPackage(app.packageManager) ?: return
        withTimeoutOrNull(READ_CODE_TIMEOUT_MS) {
        while (true) {
            if (PhoneA11yService.instance.value !== service) return@withTimeoutOrNull
            val phase = _state.value.phase
            if (phase == Phase.Ready || phase == Phase.Connecting || phase == Phase.Failed) return@withTimeoutOrNull
            if (phase == Phase.Pairing) {
                delay(400)
                continue
            }
            val readings = runCatching {
                service.windowsOn(Display.DEFAULT_DISPLAY).mapNotNull { w ->
                    val root = runCatching { w.root }.getOrNull() ?: return@mapNotNull null
                    if (root.packageName?.toString() != settings) return@mapNotNull null
                    val texts = root.breadthFirst(MAX_NODES).mapNotNull { n ->
                        if (!n.isVisibleToUser) null else n.text?.toString()?.takeIf { it.isNotBlank() }
                    }.toList()
                    PairingScreen.read(texts)
                }
            }.getOrDefault(emptyList())
            val reading = readings.firstOrNull { it.code != null && it.code !in triedCodes }
            if (reading != null && reading.code != null) {
                val port = reading.port ?: findPairingPort(app)
                if (port != null) {
                    triedCodes += reading.code
                    Log.i(TAG, "read the pairing code from the screen")
                    _state.value = SetupState(phase = Phase.Pairing)
                    val ok = pairAndConnect(app, reading.code, port)
                    if (ok) return@withTimeoutOrNull
                    // 配对失败：交给引导页让用户手动填码，不再自动重试同一个窗口
                    return@withTimeoutOrNull
                }
            }
            delay(400)
        }
        }
    }

    private suspend fun findPairingPort(app: Context): Int? = runCatching {
        NsdAdbServiceFinder(app).findPorts(AdbServiceTypes.PAIRING, 3_000).firstOrNull()
    }.getOrNull()

    private suspend fun pairAndConnect(app: Context, code: String, port: Int?): Boolean = pairLock.withLock {
        val target = port ?: findPairingPort(app)
        if (target == null) {
            Log.w(TAG, "no pairing port found")
            return@withLock false
        }
        val paired = withContext(Dispatchers.IO) {
            try {
                val info = AdbPairing(AndroidAdb.tls(AndroidAdb.pairingIdentity(app))).pair(LOCALHOST, target, code)
                Log.i(TAG, "paired with device (type=${info.type})")
                true
            } catch (e: AdbPairingException) {
                Log.w(TAG, "pairing failed: ${e.reason} ${e.message}")
                _state.value = SetupState(phase = Phase.Manual, failure = Failure.PairingFailed)
                false
            } catch (e: Exception) {
                Log.w(TAG, "pairing failed", e)
                _state.value = SetupState(phase = Phase.Manual, failure = Failure.PairingFailed)
                false
            }
        }
        if (!paired) return@withLock false
        prefs(app).edit().putBoolean(KEY_PAIRED, true).apply()
        _state.value = SetupState(phase = Phase.Connecting)
        val started = withContext(Dispatchers.IO) {
            runCatching { connectAndLaunch(app) }.getOrElse {
                Log.w(TAG, "helper start failed: ${it.message}")
                false
            }
        }
        if (started) {
            _state.value = SetupState(phase = Phase.Ready)
            returnFromSettings(app)
            true
        } else {
            _state.value = SetupState(phase = Phase.Manual, failure = Failure.ConnectFailed)
            false
        }
    }

    /** 经本机无线调试端口连 adbd，启动后台手机操作助手，等它交回 Binder。 */
    private suspend fun connectAndLaunch(app: Context): Boolean = connectLock.withLock {
        val hub = HelperHub.get(app)
        if (hub.isConnected()) return@withLock true
        if (!isPaired(app)) return@withLock false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@withLock false
        val before = hub.shell.value
        val tls = AndroidAdb.tls(AndroidAdb.identity(app))
        val p = prefs(app)
        val cache = object : PortCache {
            override fun load(): Int? = p.getInt(KEY_PORT, 0).takeIf { it > 0 }
            override fun save(port: Int) { p.edit().putInt(KEY_PORT, port).apply() }
        }
        val finder = NsdAdbServiceFinder(app)
        val scan = LocalPortScan(NioPortScanner(), { localHosts(app) }, { LocalPortScan.parseRange(portRangeText()) })
        val connection = AdbConnectPort(
            property = ::tlsPort,
            finder = finder,
            cache = cache,
            scan = scan,
            localHost = LOCALHOST,
        ).connect { host, port -> AdbConnection.open(host, port, tls) }
        val command = HelperHandoff.command(
            app.applicationInfo.sourceDir,
            app.packageName,
            Process.myUid(),
            ownCertPin(app),
        )
        connection.use {
            val stream = it.exec(command)
            stream.write(HelperHandoff.stdinLine(hub.issueLaunchNonce()))
            val handed = withTimeoutOrNull(HANDOFF_WAIT_MS) {
                hub.shell.first { s: IWalnutShell? -> s != null && s !== before }
            }
            if (handed != null) {
                Log.i(TAG, "background helper connected")
                true
            } else {
                Log.w(TAG, "background helper handoff timed out")
                false
            }
        }
    }

    private fun returnFromSettings(app: Context) {
        val intent = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // 从后台拉回界面要走无障碍服务，普通 Context 在 Android 16 上会被系统拦截
        val viaA11y = PhoneA11yService.instance.value?.let { service ->
            runCatching { service.startActivity(intent) }.isSuccess
        } ?: false
        if (!viaA11y) runCatching { app.startActivity(intent) }
    }

    private fun localHosts(app: Context): List<String> = listOf(LOCALHOST) + runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .mapNotNull { (it.address as? Inet4Address)?.hostAddress }
    }.getOrDefault(emptyList())

    private fun portRangeText(): String? = runCatching {
        File("/proc/sys/net/ipv4/ip_local_port_range").readText()
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun tlsPort(): Int? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "service.adb.tls.port") as String?
    }.getOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 0 }

    @Suppress("DEPRECATION")
    private fun ownCertPin(app: Context): String {
        val pm = app.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES)
        }
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
        } else {
            info.signatures?.map { it.toByteArray() }
        }
        return HelperHandoff.certPin(certs) ?: ""
    }

    private const val LOCALHOST = "127.0.0.1"
    private const val MAX_NODES = 400
}
