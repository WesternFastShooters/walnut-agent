package ai.walnut.app.sandbox

import java.nio.file.Files

data class WorkspaceUsage(
    val dirName: String,
    val bytes: Long,
    val busy: Boolean = false,
)

data class SandboxUsage(
    val runtimeBytes: Long,
    val workspaces: List<WorkspaceUsage>,
) {
    val workspacesTotalBytes: Long get() = workspaces.sumOf { it.bytes }
    val totalBytes: Long get() = runtimeBytes + workspacesTotalBytes
}

/** Computes & cleans disk usage for the Linux sandbox rootfs and per-task workspaces (never follows symlinks). */
class SandboxUsageReader(
    private val dirs: SandboxDirs,
    private val activeWorkspaces: () -> Set<String> = { emptySet() },
) {
    fun read(): SandboxUsage {
        val busy = activeWorkspaces()
        val workspaces = dirs.workspaces.listFiles().orEmpty()
            .filter { !Files.isSymbolicLink(it.toPath()) && it.isDirectory }
            .map { dir ->
                WorkspaceUsage(
                    dirName = dir.name,
                    bytes = AndroidSandbox.treeBytes(dir.toPath()),
                    busy = dir.name in busy,
                )
            }
            .sortedByDescending { it.bytes }
        return SandboxUsage(
            runtimeBytes = AndroidSandbox.treeBytes(dirs.rootfs.toPath()),
            workspaces = workspaces,
        )
    }

    suspend fun clear(dirName: String): Boolean = dirs.exclusiveWrite {
        if (dirName in activeWorkspaces()) return@exclusiveWrite false
        dirs.deleteWorkDir(dirName)
        true
    }

    suspend fun clearAll(): Int = dirs.exclusiveWrite {
        val names = dirs.workspaces.listFiles().orEmpty().map { it.name }
        var skippedBusy = 0
        for (name in names) {
            if (name in activeWorkspaces()) skippedBusy++
            else runCatching { dirs.deleteWorkDir(name) }
        }
        skippedBusy
    }
}
