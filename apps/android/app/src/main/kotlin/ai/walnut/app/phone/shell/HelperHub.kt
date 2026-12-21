package ai.walnut.app.phone.shell

import ai.walnut.app.BuildConfig
import ai.walnut.app.phone.core.HandoffDiagnostics
import ai.walnut.app.phone.core.HandoffNonces
import ai.walnut.app.phone.core.HelperHandoff
import ai.walnut.app.phone.core.HelperRestoreReport
import ai.walnut.app.phone.core.NonceSlots
import ai.walnut.app.phone.core.NonceStore
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.File

class HelperHub internal constructor(context: Context) {
    private val app = context.applicationContext
    private val _shell = MutableStateFlow<IWalnutShell?>(null)
    val shell: StateFlow<IWalnutShell?> = _shell.asStateFlow()

    private val _restores = MutableStateFlow<HelperRestoreReport?>(null)
    val restores: StateFlow<HelperRestoreReport?> = _restores.asStateFlow()

    private val handoffDiagnostics = HandoffDiagnostics()
    val lastHandoffRejection: String? get() = handoffDiagnostics.lastRejection

    @Volatile
    var viaShizuku: Boolean = false
        private set

    private val token = Binder()
    private val detachScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val nonces: HandoffNonces by lazy {
        HandoffNonces(PrefsNonceStore(app), SystemClock::elapsedRealtime, System::currentTimeMillis)
    }

    private var shizukuConnection: ServiceConnection? = null
    private var shizukuBinding = false

    fun current(): IWalnutShell? = _shell.value

    fun isConnected(): Boolean {
        val sh = _shell.value ?: return false
        return runCatching { sh.asBinder().isBinderAlive && sh.asBinder().pingBinder() }.getOrDefault(false)
    }

    fun issueLaunchNonce(): String {
        handoffDiagnostics.launchStarted()
        return nonces.issueLaunch()
    }

    fun usbNonce(): String = nonces.usbNonce()
    val nonceResets: StateFlow<Int> get() = nonces.resets

    fun usbScriptFile(): File? {
        val dir = app.getExternalFilesDir(null) ?: return null
        return File(dir, HelperHandoff.USB_SCRIPT)
    }

    fun usbScriptPath(): String =
        usbScriptFile()?.absolutePath ?: "/sdcard/Android/data/${app.packageName}/files/${HelperHandoff.USB_SCRIPT}"

    fun usbCommand(): String = HelperHandoff.usbScriptCommand(usbScriptPath())

    @Synchronized
    fun writeUsbScript() {
        val file = usbScriptFile() ?: return
        val connected = isConnected()
        val certPin = currentCertPin() ?: return
        val content = HelperHandoff.usbFile(
            connected = connected,
            apkPath = app.applicationInfo.sourceDir,
            packageName = app.packageName,
            appUid = Process.myUid(),
            certPin = { certPin },
            nonce = { usbNonce() },
            scriptPath = file.absolutePath,
        )
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "writeUsbScript failed: ${it.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun currentCertPin(): String? = runCatching {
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
        HelperHandoff.certPin(certs)
    }.getOrNull()

    fun forget() {
        nonces.clear()
        handoffDiagnostics.clear()
        viaShizuku = false
        _shell.value = null
        detachScope.launch { writeUsbScript() }
    }

    @Synchronized
    fun offer(extras: Bundle?, callingUid: Int, callingPid: Int): Bundle {
        val binder = extras?.getBinder(HelperHandoff.KEY_BINDER)
        HelperHandoff.check(
            callingUid, callingPid,
            reportedUid = extras?.getInt(HelperHandoff.KEY_UID, -1) ?: -1,
            reportedPid = extras?.getInt(HelperHandoff.KEY_PID, -1) ?: -1,
            helperApk = extras?.getString(HelperHandoff.KEY_APK),
            appApk = app.applicationInfo.sourceDir,
            hasBinder = binder != null,
        )?.let { return reject(callingUid, it) }

        val nonce = extras?.getString(HelperHandoff.KEY_NONCE)
        if (!nonces.matches(nonce)) return reject(callingUid, HelperHandoff.Reject.BadNonce)
        val shell = IWalnutShell.Stub.asInterface(binder!!)
        val ids = runCatching { shell.identity() }.getOrNull()
        if (ids == null || ids.size < 2 || ids[0] != callingUid || ids[1] != callingPid) {
            return reject(callingUid, HelperHandoff.Reject.BinderElsewhere)
        }
        val next = nonces.accept(nonce) ?: return reject(callingUid, HelperHandoff.Reject.BadNonce)
        try {
            binder.linkToDeath(
                {
                    if (_shell.compareAndSet(shell, null)) {
                        viaShizuku = false
                        detachScope.launch { writeUsbScript() }
                    }
                },
                0,
            )
        } catch (_: Exception) {
            return reject(callingUid, HelperHandoff.Reject.NoBinder)
        }
        handoffDiagnostics.clear()
        viaShizuku = false
        _shell.value = shell
        if (extras?.containsKey(HelperHandoff.KEY_RESTORED_AT) == true) {
            _restores.value = HelperRestoreReport(
                extras.getLong(HelperHandoff.KEY_RESTORED_AT),
                extras.getInt(HelperHandoff.KEY_RESTORES),
                extras.getLong(HelperHandoff.KEY_GAVE_UP_AT),
            )
        }
        Log.i(TAG, "helper pid $callingPid handed off")
        detachScope.launch { writeUsbScript() }
        return Bundle().apply {
            putBoolean(HelperHandoff.KEY_ACCEPTED, true)
            putString(HelperHandoff.KEY_NEXT, next)
            putBinder(HelperHandoff.KEY_TOKEN, token)
        }
    }

    @Synchronized
    fun attachShizuku(binder: IBinder): IWalnutShell? {
        val shell = IWalnutShell.Stub.asInterface(binder) ?: return null
        val ids = runCatching { shell.identity() }.getOrNull()
        if (ids == null || ids.size < 2 || (ids[0] != HelperHandoff.SHELL_UID && ids[0] != 0)) {
            Log.w(TAG, "shizuku helper identity rejected: ${ids?.contentToString()}")
            return null
        }
        try {
            binder.linkToDeath(
                {
                    if (_shell.compareAndSet(shell, null)) {
                        viaShizuku = false
                        detachScope.launch { writeUsbScript() }
                    }
                },
                0,
            )
        } catch (_: Exception) {
            return null
        }
        handoffDiagnostics.clear()
        viaShizuku = true
        _shell.value = shell
        Log.i(TAG, "shizuku helper pid ${ids[1]} uid ${ids[0]} attached")
        detachScope.launch { writeUsbScript() }
        return shell
    }

    fun detachShizuku(shell: IWalnutShell? = null) {
        val target = synchronized(this) {
            val current = _shell.value
            if (shell == null || (viaShizuku && current === shell)) {
                _shell.value = null
                viaShizuku = false
                current
            } else null
        }
        if (target != null) {
            detachScope.launch {
                runCatching { target.releaseAll() }
                writeUsbScript()
            }
        }
    }

    @Synchronized
    fun tryBindShizuku(): Boolean {
        if (isConnected()) return true
        val pingOk = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = pingOk && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        if (!granted) return false
        if (shizukuBinding) return true
        shizukuBinding = true
        val args = Shizuku.UserServiceArgs(ComponentName(app.packageName, ShizukuShellUserService::class.java.name))
            .daemon(true)
            .processNameSuffix("shizuku_helper")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                shizukuBinding = false
                if (service != null) attachShizuku(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                shizukuBinding = false
                if (viaShizuku) _shell.value = null
            }
        }
        shizukuConnection = conn
        return runCatching {
            Shizuku.bindUserService(args, conn)
            true
        }.getOrElse {
            shizukuBinding = false
            Log.w(TAG, "Shizuku.bindUserService failed: ${it.message}")
            false
        }
    }

    private fun reject(callingUid: Int, why: HelperHandoff.Reject): Bundle {
        handoffDiagnostics.reject(why, callingUid)
        Log.w(TAG, "helper handoff rejected: ${handoffDiagnostics.lastRejection}")
        return Bundle().apply {
            putBoolean(HelperHandoff.KEY_ACCEPTED, false)
            putString(HelperHandoff.KEY_REASON, why.name)
        }
    }

    private class PrefsNonceStore(context: Context) : NonceStore {
        private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        override fun load() = NonceSlots(
            prefs.getString("resume", null), prefs.getString("launch", null), prefs.getLong("launchAt", 0),
            prefs.getString("usb", null), prefs.getLong("usbAt", 0),
        )

        override fun save(slots: NonceSlots) {
            prefs.edit().putString("resume", slots.resume).putString("launch", slots.launch).putLong("launchAt", slots.launchAt)
                .putString("usb", slots.usb).putLong("usbAt", slots.usbAt).commit()
        }
    }

    companion object {
        private const val TAG = "WalnutHelperHub"
        private const val PREFS = "builtin_helper"

        @Volatile
        private var instance: HelperHub? = null

        fun get(context: Context): HelperHub {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: HelperHub(context.applicationContext).also {
                    instance = it
                    it.detachScope.launch {
                        it.writeUsbScript()
                        it.tryBindShizuku()
                    }
                }
            }
        }
    }
}

class WalnutHelperHandoffProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != HelperHandoff.METHOD_ATTACH) return null
        val ctx = context ?: return null
        return HelperHub.get(ctx).offer(extras, Binder.getCallingUid(), Binder.getCallingPid())
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
