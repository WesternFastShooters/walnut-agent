package ai.walnut.app.sandbox

import android.content.Context

/**
 * Process-wide owner of shared sandbox state & tree lock so [WalnutRuntimeService],
 * [WalnutSandboxService], [WalnutSandboxEnv], and tests see the exact same [SandboxState] and [SandboxTree].
 */
interface SandboxOwner {
    val sandboxState: SandboxState
    val sandboxTree: SandboxTree

    companion object {
        @Volatile
        private var holder: DefaultSandboxOwner? = null

        fun of(context: Context): SandboxOwner {
            val app = context.applicationContext
            if (app is SandboxOwner) return app
            holder?.let { return it }
            return synchronized(this) {
                holder ?: DefaultSandboxOwner(app).also { holder = it }
            }
        }
    }
}

private class DefaultSandboxOwner(context: Context) : SandboxOwner {
    override val sandboxTree: SandboxTree = SandboxTree()
    override val sandboxState: SandboxState = SandboxState(
        dirs = SandboxDirs(
            root = java.io.File(context.filesDir, "sandbox"),
            tmp = java.io.File(context.cacheDir, "proot-tmp"),
            nativeDir = java.io.File(context.applicationInfo.nativeLibraryDir),
            gate = AndroidFdSys.gate,
            tree = sandboxTree,
        ),
        settingsFile = java.io.File(context.filesDir, "sandbox-settings.json"),
        abis = { android.os.Build.SUPPORTED_ABIS.toList() },
    )
}
