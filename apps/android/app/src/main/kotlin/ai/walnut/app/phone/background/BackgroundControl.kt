package ai.walnut.app.phone.background

import ai.walnut.app.phone.setup.WalnutPhoneSetupManager
import ai.walnut.app.phone.shell.HelperHub
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import rikka.shizuku.Shizuku

class BackgroundControl private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("walnut_background_prefs", Context.MODE_PRIVATE)
    private val hub = HelperHub.get(app)

    fun status(): Map<String, Any?> {
        val defaultMode = if (hub.viaShizuku) "shizuku" else "helper"
        val rawMode = prefs.getString("mode", null)
        val mode = if (rawMode.isNullOrBlank() || rawMode == "auto") defaultMode else rawMode
        val androidOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val connected = mode != "off" && hub.isConnected()
        val shizukuRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val shizukuGranted = shizukuRunning && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val backend = when {
            connected && hub.viaShizuku -> "shizuku"
            connected -> "helper"
            else -> "unavailable"
        }
        val reason = when {
            !androidOk -> "需要 Android 11 或更高版本"
            mode == "off" -> "后台无感模式已关闭"
            connected -> null
            hub.lastHandoffRejection != null -> "后台助手交接被拒：${hub.lastHandoffRejection}"
            else -> "手机操作助手还没准备好，需要用户按提示完成授权"
        }
        val priv = linkedMapOf<String, Any?>(
            "ready" to connected,
            "mode" to mode,
            "reason" to reason,
        )
        return linkedMapOf(
            "ready" to connected,
            "mode" to mode,
            "backend" to backend,
            "reason" to reason,
            "androidOk" to androidOk,
            "privileged" to priv,
            "shizuku" to linkedMapOf(
                "running" to shizukuRunning,
                "granted" to shizukuGranted,
            ),
            "adb" to linkedMapOf(
                "paired" to connected,
                "connected" to connected,
            ),
        )
    }

    fun setBackgroundMode(mode: String): Map<String, Any?> {
        prefs.edit().putString("mode", mode).apply()
        hub.writeUsbScript()
        if (mode == "off") {
            if (hub.viaShizuku) hub.detachShizuku()
            return linkedMapOf("ok" to true, "reason" to null)
        }
        if (hub.isConnected() || hub.tryBindShizuku()) {
            return linkedMapOf("ok" to true, "reason" to null)
        }
        WalnutPhoneSetupManager.ensureHelper(app)
        return linkedMapOf(
            "ok" to false,
            "reason" to "手机操作助手还没准备好，需要用户按提示完成授权",
        )
    }

    fun helperUsbCommand(): String {
        hub.writeUsbScript()
        return hub.usbCommand()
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

    fun adbStartPairing(): Map<String, Any?> {
        hub.writeUsbScript()
        if (hub.isConnected()) return linkedMapOf("ok" to true, "reason" to "后台助手已就绪")
        if (hub.tryBindShizuku()) return linkedMapOf("ok" to true, "reason" to "手机操作助手已连接")
        WalnutPhoneSetupManager.ensureHelper(app)
        return linkedMapOf(
            "ok" to false,
            "reason" to "手机操作助手需要用户按提示完成授权",
        )
    }

    fun adbConnect(): Map<String, Any?> {
        hub.writeUsbScript()
        if (hub.isConnected()) return linkedMapOf("ok" to true, "reason" to null)
        if (hub.tryBindShizuku()) return linkedMapOf("ok" to true, "reason" to null)
        WalnutPhoneSetupManager.ensureHelper(app)
        return linkedMapOf(
            "ok" to false,
            "reason" to "手机操作助手还没准备好，需要用户按提示完成授权",
        )
    }

    companion object {
        private const val SHIZUKU_REQ_CODE = 8702

        @Volatile
        private var instance: BackgroundControl? = null

        fun get(context: Context): BackgroundControl {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: BackgroundControl(context.applicationContext).also { instance = it }
            }
        }
    }
}
