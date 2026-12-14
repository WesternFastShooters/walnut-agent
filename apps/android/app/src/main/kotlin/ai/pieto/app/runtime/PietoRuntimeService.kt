package ai.pieto.app.runtime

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
import ai.pieto.app.phone.PhoneBridgeServer
import ai.pieto.app.sandbox.PietoSandboxEnv
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

object PietoRuntimeController {
    private const val PREFS = "pieto_runtime_config"
    private const val KEY_API_KEY = "deepseek_api_key"
    private const val KEY_MODEL = "pieto_model"

    const val ACTION_START = "ai.pieto.app.runtime.START"
    const val ACTION_RESTART = "ai.pieto.app.runtime.RESTART"

    fun start(context: Context) {
        val intent = Intent(context, PietoRuntimeService::class.java).apply {
            action = ACTION_START
        }
        startServiceCompat(context, intent)
    }

    fun restart(context: Context) {
        val intent = Intent(context, PietoRuntimeService::class.java).apply {
            action = ACTION_RESTART
        }
        startServiceCompat(context, intent)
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

    private fun startServiceCompat(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
}

class PietoRuntimeService : Service() {
    companion object {
        private const val TAG = "PietoRuntime"
        private const val CHANNEL_ID = "pieto_runtime_channel"
        private const val NOTIFICATION_ID = 8787
    }

    private val running = AtomicBoolean(false)
    @Volatile
    private var supervisorThread: Thread? = null
    @Volatile
    private var nodeProcess: Process? = null
    @Volatile
    private var phoneBridgeServer: PhoneBridgeServer? = null
    @Volatile
    private var sandboxEnv: PietoSandboxEnv? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val sb = PietoSandboxEnv.get(applicationContext).also { sandboxEnv = it }
        // Non-blocking background Alpine 3.22.7 rootfs preparation — never delays chat/engine startup.
        sb.startBackgroundPrepare()
        ensurePhoneBridgeStarted()
        ensureNotificationChannel()
        val notif = buildNotification("本地 DSH 引擎运行中")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: PietoRuntimeController.ACTION_START
        if (action == PietoRuntimeController.ACTION_RESTART) {
            Log.i(TAG, "Restarting in-device DSH runtime...")
            stopNodeProcess()
            if (!running.get()) {
                launchSupervisor()
            }
        } else if (running.compareAndSet(false, true)) {
            launchSupervisor()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        stopNodeProcess()
        stopPhoneBridge()
        supervisorThread?.interrupt()
        super.onDestroy()
    }

    private fun ensurePhoneBridgeStarted(): PhoneBridgeServer? {
        val existing = phoneBridgeServer
        if (existing != null && existing.port > 0) return existing
        return runCatching {
            val sb = sandboxEnv ?: PietoSandboxEnv.get(applicationContext).also { sandboxEnv = it }
            val server = PhoneBridgeServer(applicationContext, sandboxEnv = sb)
            server.start()
            phoneBridgeServer = server
            Log.i(TAG, "PhoneBridgeServer started at ${server.baseUrl}")
            server
        }.onFailure { err ->
            Log.e(TAG, "Failed to start PhoneBridgeServer", err)
        }.getOrNull()
    }

    private fun stopPhoneBridge() {
        val server = phoneBridgeServer
        phoneBridgeServer = null
        if (server != null) {
            runCatching { server.stop() }
        }
    }

    private fun launchSupervisor() {
        running.set(true)
        supervisorThread = Thread({
            try {
                val runtimeDir = ensureRuntimeExtracted()
                val dataDir = File(filesDir, "pieto-data").apply { mkdirs() }
                val nodeBin = File(applicationInfo.nativeLibraryDir, "libpieto_node.so")
                if (!nodeBin.exists()) {
                    Log.e(TAG, "Missing embedded Node binary: ${nodeBin.absolutePath}")
                    return@Thread
                }

                while (running.get()) {
                    try {
                        val exitCode = runNodeOnce(nodeBin, runtimeDir, dataDir)
                        Log.w(TAG, "Node runtime exited with code=$exitCode")
                    } catch (e: InterruptedException) {
                        break
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed to run embedded Node runtime", t)
                    }
                    if (!running.get()) break
                    try {
                        Thread.sleep(1500)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Runtime supervisor crashed", t)
            }
        }, "pieto-node-supervisor").apply {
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
        env["PIETO_DATA_DIR"] = dataDir.absolutePath
        env["PIETO_HOST"] = "127.0.0.1"
        env["PIETO_PORT"] = "8787"
        env["PIETO_MODEL"] = PietoRuntimeController.getModel(this)
        if (cacert.exists()) {
            env["SSL_CERT_FILE"] = cacert.absolutePath
            env["NODE_EXTRA_CA_CERTS"] = cacert.absolutePath
        }
        val savedKey = PietoRuntimeController.getApiKey(this)
        if (savedKey.isNotBlank()) {
            env["DEEPSEEK_API_KEY"] = savedKey
        }
        val bridge = ensurePhoneBridgeStarted()
        if (bridge != null && bridge.baseUrl.isNotBlank()) {
            env["PIETO_PHONE_BRIDGE_URL"] = bridge.baseUrl
            env["PIETO_PHONE_BRIDGE_TOKEN"] = bridge.token
        }
        val sb = sandboxEnv ?: PietoSandboxEnv.get(applicationContext).also { sandboxEnv = it }
        sb.workspacesDir.mkdirs()
        env["PIETO_SANDBOX_WORKSPACES_DIR"] = sb.workspacesDir.absolutePath

        Log.i(TAG, "Starting in-device Node: ${nodeBin.absolutePath} ${entry.absolutePath}")
        val proc = pb.start()
        nodeProcess = proc

        BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                Log.i(TAG, "[node] $line")
            }
        }
        return proc.waitFor()
    }

    private fun stopNodeProcess() {
        val proc = nodeProcess
        nodeProcess = null
        if (proc != null) {
            runCatching { proc.destroy() }
            runCatching { proc.destroyForcibly() }
        }
    }

    private fun ensureRuntimeExtracted(): File {
        val runtimeDir = File(filesDir, "pieto-runtime")
        val stampFile = File(runtimeDir, ".extracted_version")
        val assetVersion = assets.open("pieto-runtime.version").bufferedReader().use { it.readText().trim() }

        if (stampFile.exists() && stampFile.readText().trim() == assetVersion && File(runtimeDir, "src/bin/server.mjs").exists()) {
            Log.i(TAG, "Embedded runtime up to date (version=$assetVersion)")
            return runtimeDir
        }

        Log.i(TAG, "Extracting embedded pieto-runtime (version=$assetVersion)...")
        val tmpDir = File(filesDir, "pieto-runtime-staging")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        val canonicalBase = tmpDir.canonicalPath + File.separator
        val buffer = ByteArray(16 * 1024)
        ZipInputStream(BufferedInputStream(assets.open("pieto-runtime.zip"))).use { zis ->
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
        Log.i(TAG, "Embedded pieto-runtime extracted cleanly to ${runtimeDir.absolutePath}")
        return runtimeDir
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "撇脱本地 Agent 引擎",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持手机本地 DSH 后台服务与 Worker 持续运行"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("撇脱")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }
}
