package ai.walnut.app.sandbox

import ai.walnut.app.phone.core.PhoneSecurityAudit
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Process-scoped sandbox environment attached in [ai.walnut.app.runtime.WalnutRuntimeService]
 * alongside [ai.walnut.app.phone.WalnutPhoneEnv] and mounted into [ai.walnut.app.phone.PhoneBridgeServer].
 */
open class WalnutSandboxEnv internal constructor(
    internal val sandbox: AndroidSandbox,
    private val state: SandboxState,
    private val triggerPrepare: (retryFailed: Boolean) -> Unit,
    private val cleanPendingExports: () -> Unit = {},
    internal val networkProxy: SandboxNetworkProxy? = null,
) {
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val workspacesDir: File get() = sandbox.dirs.workspaces
    val secretVault: SandboxSecretVault? get() = networkProxy?.secretVault

    open fun shutdown() {
        networkProxy?.let {
            PrivacyTaintRegistry.unregister(it)
            it.stop()
        }
    }

    /**
     * Starts non-blocking background rootfs extraction & pending-export cleanup.
     * Never blocks Walnut chat or DSH engine startup.
     */
    open fun startBackgroundPrepare() {
        bgScope.launch {
            runCatching { cleanPendingExports() }
            runCatching { triggerPrepare(false) }
                .onFailure { err -> Log.w(TAG, "Background sandbox prepare trigger failed: ${err.message}") }
        }
    }

    open fun status(): JSONObject {
        val st = sandbox.status()
        val usage = runCatching { sandbox.usage() }.getOrNull()
        val stateName = when (st) {
            is SandboxStatus.Ready -> "ready"
            is SandboxStatus.Installing -> "preparing"
            SandboxStatus.NotInstalled -> "not_installed"
            is SandboxStatus.Broken -> "broken"
            is SandboxStatus.Unsupported -> "unsupported"
        }
        return JSONObject().apply {
            put("ok", true)
            put("kind", "android-mika-linux")
            put("state", stateName)
            put("ready", st is SandboxStatus.Ready)
            put("alpineVersion", BundledRuntime.ALPINE_VERSION)
            put("runtimeVersion", BundledRuntime.VERSION)
            put("installedVersion", state.installedVersion ?: JSONObject.NULL)
            put("defaultNetwork", false)
            put("freeBytes", sandbox.freeBytes())
            put("workspacesDir", workspacesDir.absolutePath)
            put("packages", JSONArray(SANDBOX_PACKAGES))
            put("tools", JSONObject().apply {
                put("python3", true)
                put("node", true)
                put("sh", true)
                put("git", true)
                put("jq", true)
                put("curl", true)
            })
            val np = networkProxy
            put("networkProxy", JSONObject().apply {
                put("enabled", np != null)
                put("running", np?.isRunning() == true)
                put("listenUrl", np?.proxyUrl.orEmpty())
                put("blockLocalAndPrivate", np?.policy?.blockLocalAndPrivate ?: true)
                put("limitedReadOnly", np?.policy?.limitedReadOnly ?: false)
                put("privacyTainted", np?.isPrivacyTainted() == true)
            })
            if (usage != null) {
                put("runtimeBytes", usage.runtimeBytes)
                put("workspacesTotalBytes", usage.workspacesTotalBytes)
                put("workspaceCount", usage.workspaces.size)
            }
            when (st) {
                is SandboxStatus.Installing -> {
                    put("percent", st.percent)
                    put("step", st.step)
                }
                is SandboxStatus.Broken -> put("reason", st.reason)
                is SandboxStatus.Unsupported -> put("reason", st.reason)
                else -> Unit
            }
            state.isolationIssue?.let { put("isolationIssue", it) }
        }
    }

    open fun prepare(waitMs: Long = 0L): JSONObject {
        triggerPrepare(true)
        if (waitMs > 0L) {
            runBlocking { sandbox.awaitReady(waitMs.coerceAtMost(180_000L)) }
        }
        return status()
    }

    open fun workspaceInfo(workspaceKey: String): JSONObject {
        val parsed = WorkspaceKey.parse(workspaceKey)
        val dir = sandbox.ensureWorkspace(parsed.wire)
        val sanitized = WorkspaceKey.sanitizeDirName(parsed)
        return JSONObject().apply {
            put("ok", true)
            put("workspaceKey", parsed.wire)
            put("sanitizedKey", sanitized)
            put("hostPath", dir.absolutePath)
            put("sandboxPath", SandboxPaths.WORKSPACE)
            put("bytes", sandbox.workspaceBytes(parsed.wire))
        }
    }

    open fun exec(
        workspaceKey: String,
        command: String,
        timeoutMs: Long = 30_000L,
        allowNetwork: Boolean = false,
        cwd: String? = null,
        env: Map<String, String> = emptyMap(),
    ): JSONObject {
        val result = runBlocking {
            sandbox.exec(
                workspaceKey = workspaceKey,
                command = command,
                timeoutMs = timeoutMs,
                allowNetwork = allowNetwork,
                cwd = cwd,
                env = env,
            )
        }
        return JSONObject().apply {
            put("ok", result.exitCode == 0 && !result.timedOut)
            put("exitCode", result.exitCode)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("output", result.output)
            put("timedOut", result.timedOut)
            put("killedBySystem", result.killedBySystem)
            put("durationMs", result.durationMs)
            put("droppedBytes", result.droppedBytes)
            put("network", result.network)
            put("workspaceKey", WorkspaceKey.parse(workspaceKey).wire)
        }
    }

    open fun exportFile(workspaceKey: String, relativePath: String, name: String? = null): JSONObject {
        val shared = runBlocking { sandbox.exportFile(workspaceKey, relativePath, name) }
        return JSONObject().apply {
            put("ok", true)
            put("name", shared.name)
            put("size", shared.size)
            put("savedAs", shared.savedAs)
            put("uri", shared.uri)
            put("sha256", shared.sha256)
            put("workspaceKey", WorkspaceKey.parse(workspaceKey).wire)
        }
    }

    open fun cleanupWorkspace(workspaceKey: String): JSONObject {
        runBlocking { sandbox.cleanupWorkspace(workspaceKey) }
        return JSONObject().apply {
            put("ok", true)
            put("workspaceKey", WorkspaceKey.parse(workspaceKey).wire)
            put("cleaned", true)
        }
    }

    companion object {
        private const val TAG = "WalnutSandboxEnv"

        @Volatile
        private var instance: WalnutSandboxEnv? = null

        fun get(context: Context): WalnutSandboxEnv {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(appContext: Context): WalnutSandboxEnv {
            val state = SandboxState.get(appContext)
            val netProxy = SandboxNetworkProxy(
                policy = SandboxProxyPolicy(secretVault = SandboxSecretVault.shared),
                onAudit = { decision, host, detail ->
                    PhoneSecurityAudit.record(
                        taskId = "sandbox",
                        tool = "sandbox_proxy",
                        packageName = host,
                        decision = decision,
                        category = "SANDBOX_NETWORK",
                        detail = detail,
                    )
                    if (decision.contains("DENY") || decision.contains("BLOCK")) {
                        Log.w(TAG, "[$decision] host=$host detail=$detail")
                    } else {
                        Log.i(TAG, "[$decision] host=$host detail=$detail")
                    }
                },
            ).also { PrivacyTaintRegistry.register(it) }
            val sandbox = AndroidSandbox(appContext, state, proxy = { netProxy.start() })
            val exporter = ShareExporter(appContext)
            return WalnutSandboxEnv(
                sandbox = sandbox,
                state = state,
                triggerPrepare = { retry -> RuntimePreparer.ensure(appContext, retryFailed = retry) },
                cleanPendingExports = { exporter.cleanPending() },
                networkProxy = netProxy,
            )
        }
    }
}
