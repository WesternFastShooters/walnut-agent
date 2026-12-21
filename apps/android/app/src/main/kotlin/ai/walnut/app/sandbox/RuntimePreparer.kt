package ai.walnut.app.sandbox

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Non-blocking background preparer for the bundled Alpine 3.22.7 rootfs.
 * Triggered lazily on [ai.walnut.app.runtime.WalnutRuntimeService] startup and on-demand if a Worker
 * invokes sandbox tools before extraction finishes.
 */
object RuntimePreparer {
    private const val TAG = "WalnutSandboxPreparer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var job: Job? = null

    @Volatile
    private var failed = false

    val current: Job? get() = job?.takeIf { it.isActive }

    @Synchronized
    fun ensure(context: Context, retryFailed: Boolean = false): Job? {
        current?.let { return it }
        val app = context.applicationContext
        val state = SandboxState.get(app)
        if (!needsWork(
                status = state.status.value,
                installed = state.installedVersion,
                bundled = BundledRuntime.VERSION,
                skipBroken = failed && !retryFailed,
            )
        ) {
            return null
        }
        val j = scope.launch {
            try {
                RootfsInstaller.create(app).install()
                failed = false
                Log.i(TAG, "Alpine ${BundledRuntime.ALPINE_VERSION} sandbox rootfs ready (${BundledRuntime.VERSION})")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                Log.w(TAG, "Sandbox runtime preparation failed", e)
            }
        }
        job = j
        try {
            WalnutSandboxService.start(app)
        } catch (e: Exception) {
            Log.i(TAG, "Preparing sandbox without separate foreground service: ${e.message}")
        }
        return j
    }

    @Synchronized
    fun stop(context: Context) {
        job?.cancel()
        job = null
        runCatching {
            context.applicationContext.stopService(Intent(context.applicationContext, WalnutSandboxService::class.java))
        }
    }

    internal fun needsWork(
        status: SandboxStatus,
        installed: String?,
        bundled: String,
        skipBroken: Boolean,
    ): Boolean = when (status) {
        is SandboxStatus.Unsupported, is SandboxStatus.Installing -> false
        is SandboxStatus.Ready -> installed != bundled
        SandboxStatus.NotInstalled -> true
        is SandboxStatus.Broken -> !skipBroken
    }
}
