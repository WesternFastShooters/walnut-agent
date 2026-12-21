package ai.walnut.app.sandbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Host directory layout for Walnut's on-device Linux sandbox:
 * - `files/sandbox/rootfs` — extracted Alpine 3.22.7 rootfs
 * - `files/sandbox/workspaces/<sanitizedKey>/work` — per-task isolated `/work` bind mounts
 * - `files/sandbox/proc` — static `/proc` stand-ins for Android-restricted proc files
 * - `files/sandbox/home` — persistent `/root` outside rootfs (preserved across rootfs upgrades)
 * - `files/sandbox/mcp-cache` — shared package cache
 * - `cache/proot-tmp` — PRoot temporary directory
 * - `nativeLibraryDir` — `libproot.so`, `libproot_loader.so`, `libmikarun.so`
 */
class SandboxDirs internal constructor(
    val root: File,
    val tmp: File,
    val nativeDir: File,
    val gate: WorkspaceFileGate,
    val tree: SandboxTree,
) {
    constructor(context: Context) : this(
        root = File(context.filesDir, "sandbox"),
        tmp = File(context.cacheDir, "proot-tmp"),
        nativeDir = File(context.applicationInfo.nativeLibraryDir),
        gate = AndroidFdSys.gate,
        tree = SandboxOwner.of(context).sandboxTree,
    )

    val rootfs: File get() = File(root, "rootfs")
    val workspaces: File get() = File(root, "workspaces")
    val procStandIns: File get() = File(root, "proc")
    val mcpCache: File get() = File(root, "mcp-cache")
    val home: File get() = File(root, "home")

    /** Host directory for the workspace container: `<filesDir>/sandbox/workspaces/<sanitizedKey>`. */
    fun workspaceContainer(key: WorkspaceKey): File = File(workspaces, WorkspaceKey.sanitizeDirName(key))

    /** Host `/work` directory mounted into PRoot at `/work`: `<filesDir>/sandbox/workspaces/<sanitizedKey>/work`. */
    fun workspace(key: WorkspaceKey): File = File(workspaceContainer(key), "work")

    fun lib(name: String): File = File(nativeDir, name)

    suspend fun <T> exclusiveWrite(block: suspend () -> T): T = tree.exclusive { withContext(Dispatchers.IO) { block() } }

    suspend fun deleteWorkspace(key: WorkspaceKey) = deleteWorkDir(WorkspaceKey.sanitizeDirName(key))

    suspend fun deleteWorkDir(dirName: String) {
        if (withContext(Dispatchers.IO) { !Files.exists(File(workspaces, dirName).toPath(), LinkOption.NOFOLLOW_LINKS) }) return
        exclusiveWrite { gate.deleteTree(workspaces, dirName) }
    }

    /** Creates bind-mount source directories before invoking PRoot so PRoot emits no stderr warnings. */
    fun ensureBindSources(workspaceWorkDir: File) {
        for (d in listOf(workspaceWorkDir, tmp, mcpCache)) d.mkdirs()
        ensureHome()
    }

    internal fun ensureHome() {
        if (Files.isDirectory(home.toPath(), LinkOption.NOFOLLOW_LINKS) || !rootfs.isDirectory) return
        val inRootfs = File(rootfs, "root").toPath()
        try {
            if (Files.isDirectory(inRootfs, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(inRootfs, home.toPath(), StandardCopyOption.ATOMIC_MOVE)
                Files.createDirectory(inRootfs)
            } else {
                Files.createDirectory(home.toPath())
            }
        } catch (_: IOException) {
            // Concurrent move or unavailable; continue with rootfs /root.
        }
    }
}
