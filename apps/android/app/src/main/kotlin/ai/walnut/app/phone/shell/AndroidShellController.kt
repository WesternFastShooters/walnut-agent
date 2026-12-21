package ai.walnut.app.phone.shell

import android.content.Context
import android.content.pm.PackageManager
import ai.walnut.app.phone.setup.WalnutPhoneSetupManager
import android.os.Build
import rikka.shizuku.Shizuku

class AndroidShellController(private val context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("walnut_shell_prefs", Context.MODE_PRIVATE)
    private val hub = HelperHub.get(app)

    fun status(): Map<String, Any?> {
        val enabled = prefs.getBoolean("enabled", true)
        val backendPref = prefs.getString("backend", "auto") ?: "auto"
        val connected = hub.isConnected()
        val identity = if (connected) runCatching { hub.current()?.identity() }.getOrNull() else null
        val uid = identity?.getOrNull(0)
        val shizukuRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val shizukuGranted = shizukuRunning && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        val reasonCode = when {
            !enabled -> "disabled"
            connected -> "ready"
            shizukuRunning && !shizukuGranted -> "shizuku_permission_required"
            else -> "helper_not_running"
        }

        return linkedMapOf(
            "enabled" to enabled,
            "backend" to if (hub.viaShizuku) "shizuku" else backendPref,
            "ready" to (enabled && connected),
            "uid" to uid,
            "reasonCode" to reasonCode,
            "shizuku" to linkedMapOf(
                "running" to shizukuRunning,
                "granted" to shizukuGranted,
                "sdk" to Build.VERSION.SDK_INT,
            ),
            "adb" to linkedMapOf(
                "paired" to connected,
                "connected" to connected,
            ),
            "usbCommand" to hub.usbCommand(),
        )
    }

    fun configure(enabled: Boolean, backend: String) {
        prefs.edit().putBoolean("enabled", enabled).putString("backend", backend).apply()
        if (!enabled) {
            if (hub.viaShizuku) hub.detachShizuku()
        } else {
            hub.writeUsbScript()
            hub.tryBindShizuku()
        }
    }

    fun requestShizukuPermission(): Boolean {
        val pingOk = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!pingOk) return false
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (granted) {
            hub.tryBindShizuku()
            return true
        }
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            true
        }.getOrDefault(false)
    }

    fun startAdbPairing(): Map<String, Any?> {
        hub.writeUsbScript()
        if (hub.isConnected()) return linkedMapOf("ok" to true, "reason" to "后台助手已连接")
        if (hub.tryBindShizuku()) return linkedMapOf("ok" to true, "reason" to "手机操作助手已连接")
        WalnutPhoneSetupManager.ensureHelper(app)
        return linkedMapOf(
            "ok" to false,
            "reason" to "手机操作助手需要用户按提示完成授权",
        )
    }

    fun connect(): Map<String, Any?> {
        hub.writeUsbScript()
        if (hub.isConnected()) return linkedMapOf("ok" to true, "reason" to "后台助手已连接")
        if (hub.tryBindShizuku()) return linkedMapOf("ok" to true, "reason" to "手机操作助手已连接")
        WalnutPhoneSetupManager.ensureHelper(app)
        return linkedMapOf(
            "ok" to false,
            "reason" to "手机操作助手还没准备好，需要用户按提示完成授权",
        )
    }

    companion object {
        private const val SHIZUKU_REQ_CODE = 8701
    }
}
