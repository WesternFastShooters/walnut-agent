package ai.walnut.app.sandbox

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val EXIT_TIMEOUT = 124
private const val EXIT_LAUNCHER_ERROR = 125
private const val EXIT_SIGKILL = 128 + 9
private const val FALLBACK_GRACE_MS = 10_000L
private const val DESTROY_GRACE_MS = 3_000L
private const val READER_GRACE_MS = 2_000L
private const val TIMEOUT_SLACK_MS = 500L
private const val SIZE_CACHE_MS = 60_000L
internal val FALLBACK_DNS = listOf("1.1.1.1", "8.8.8.8")
private const val TAG = "WalnutAndroidSandbox"

/**
 * Dedicated daemon launcher thread for PRoot/mikarun processes.
 * `mikarun` sets `PR_SET_PDEATHSIG` against the thread that forked it; if a pooled worker
 * thread retired while the child was running, the kernel would kill the sandbox prematurely.
 */
private val launcherThread = Executors.newSingleThreadExecutor { r ->
    Thread(r, "walnut-sandbox-launcher").apply { isDaemon = true }
}.asCoroutineDispatcher()

/**
 * Walnut facade over Mika's Alpine 3.22.7 + patched PRoot 5.4.0 + `libmikarun.so` on-device Linux sandbox.
 * Manages isolated per-task `/work` directories, bounded execution with offline-by-default seccomp
 * isolation, gated workspace file operations, and `Download/Walnut/` exports.
 */
class AndroidSandbox internal constructor(
    internal val dirs: SandboxDirs,
    private val currentStatus: () -> SandboxStatus,
    private val dnsServers: () -> List<String>,
    private val exporter: (suspend (GatedFile, String) -> SharedFile)? = null,
    private val startPreparing: () -> Job? = { null },
    private val proxy: () -> String = { "" },
    private val proxyBypassLocal: Boolean = false,
    private val workspaceMax: () -> Long = { SANDBOX_WORKSPACE_MAX_BYTES },
    private val processStarter: (ProcessBuilder) -> Process = ProcessBuilder::start,
) {
    constructor(
        context: Context,
        state: SandboxState = SandboxState.get(context),
        proxy: () -> String = { "" },
    ) : this(
        dirs = SandboxDirs(context),
        currentStatus = { state.status.value },
        dnsServers = { dns(context) },
        exporter = ShareExporter(context)::export,
        startPreparing = { RuntimePreparer.ensure(context, retryFailed = true) },
        proxy = proxy,
        proxyBypassLocal = false,
    )

    val tree: SandboxTree get() = dirs.tree
    val files: WorkspaceFileGate get() = dirs.gate

    private class SizeEntry(val bytes: Long, val at: Long)
    private val sizes = ConcurrentHashMap<String, SizeEntry>()

    fun status(): SandboxStatus = currentStatus()

    fun workspaceMaxBytes(): Long =
        runCatching { workspaceMax() }.getOrDefault(SANDBOX_WORKSPACE_MAX_BYTES).coerceAtLeast(1L)

    private fun maxFileMb(): Long = (workspaceMaxBytes() shr 20).coerceIn(1L, 1_048_576L)

    /** Resolves `<filesDir>/sandbox/workspaces/<sanitizedKey>/work` without mutating disk. */
    fun workspaceDir(workspaceKey: String): File = dirs.workspace(WorkspaceKey.parse(workspaceKey))

    /** Ensures `<filesDir>/sandbox/workspaces/<sanitizedKey>/work` exists and returns it. */
    fun ensureWorkspace(workspaceKey: String): File = workspaceDir(workspaceKey).apply { mkdirs() }

    suspend fun awaitReady(timeoutMs: Long = 120_000L): SandboxStatus {
        val s = status()
        if (s is SandboxStatus.Ready || s is SandboxStatus.Unsupported) return s
        val job = startPreparing() ?: return status()
        withTimeoutOrNull(timeoutMs) { job.join() }
        return status()
    }

    /** Executes a shell command (`/bin/sh -c <command>`) inside the workspace's isolated `/work` sandbox. */
    suspend fun exec(
        workspaceKey: String,
        command: String,
        timeoutMs: Long = 30_000L,
        allowNetwork: Boolean = false,
        cwd: String? = null,
        env: Map<String, String> = emptyMap(),
    ): CommandResult {
        if (command.isBlank()) {
            throw SandboxError("invalid_arguments", "command must not be blank", recoverable = true)
        }
        return runArgv(
            workspaceKey = workspaceKey,
            argv = listOf("/bin/sh", "-c", command),
            timeoutMs = timeoutMs,
            allowNetwork = allowNetwork,
            cwd = cwd,
            env = env,
        )
    }

    /** Executes an explicit [argv] inside the workspace's isolated `/work` sandbox. */
    suspend fun runArgv(
        workspaceKey: String,
        argv: List<String>,
        timeoutMs: Long = 30_000L,
        allowNetwork: Boolean = false,
        cwd: String? = null,
        env: Map<String, String> = emptyMap(),
    ): CommandResult {
        when (val st = awaitReady(maxOf(timeoutMs, 120_000L))) {
            is SandboxStatus.Ready -> Unit
            is SandboxStatus.Unsupported -> throw SandboxError("sandbox_unsupported", st.reason, recoverable = false)
            is SandboxStatus.Broken -> throw SandboxError("sandbox_broken", st.reason, recoverable = true)
            is SandboxStatus.Installing -> throw SandboxError("sandbox_preparing", "Sandbox is still preparing (${st.percent}%: ${st.step})", recoverable = true)
            SandboxStatus.NotInstalled -> throw SandboxError("sandbox_not_installed", "Sandbox is not installed yet", recoverable = true)
        }
        val effectiveNetwork = allowNetwork
        val rel = cwd?.trim()?.takeIf { it.isNotEmpty() && it != "." && it != SandboxPaths.WORKSPACE }?.let { c ->
            val n = SandboxPaths.normalize(c)?.takeIf(SandboxPaths::isWritable)
                ?: throw SandboxError("path_outside_workspace", "cwd must be a directory inside /work.", recoverable = true)
            SandboxPaths.relativeToWorkspace(n)
        }.orEmpty()

        val clampedMs = timeoutMs.coerceIn(1_000L, 120_000L)
        val timeoutSec = ((clampedMs + 999) / 1000).coerceIn(1, 120).toInt()
        val parsedKey = WorkspaceKey.parse(workspaceKey)

        val outcome = tree.shared {
            val ws = withContext(Dispatchers.IO) {
                dirs.workspace(parsedKey).also {
                    dirs.ensureBindSources(it)
                    if (rel.isNotEmpty()) runCatching { files.mkdirs(it, rel) }
                    if (effectiveNetwork) writeResolvConf()
                }
            }
            val cmd = ProcRunner.argv(
                dirs = dirs,
                workspaceWorkDir = ws,
                cwd = rel,
                timeoutSec = timeoutSec,
                network = effectiveNetwork,
                standIns = standIns(),
                command = argv,
                maxFileMb = maxFileMb(),
            )
            val procEnv = ProcRunner.env(
                dirs = dirs,
                workspaceKey = parsedKey.wire,
                proxy = if (effectiveNetwork) proxy() else "",
                extra = env,
                bypassLocal = proxyBypassLocal,
            )
            launch(cmd, procEnv, timeoutSec * 1000L + FALLBACK_GRACE_MS, start = processStarter)
        }

        sizes.remove(WorkspaceKey.sanitizeDirName(parsedKey))
        val stdoutText = String(outcome.stdout, Charsets.UTF_8)
        val stderrText = String(outcome.stderr, Charsets.UTF_8)
        val combinedText = String(outcome.output, Charsets.UTF_8)

        if (outcome.exitCode == EXIT_LAUNCHER_ERROR) {
            val reason = stderrText.ifBlank { combinedText }.trimEnd().lineSequence().lastOrNull().orEmpty()
            if (reason.startsWith("mikarun: network isolation unavailable")) {
                throw SandboxError(
                    "sandbox_network_isolation_unavailable",
                    "The sandbox cannot enforce offline network isolation on this device. ($reason)",
                    recoverable = false,
                )
            }
        }

        val timedOut = outcome.timedOut || launcherTimedOut(outcome.exitCode, outcome.durationMs, timeoutSec)
        return CommandResult(
            exitCode = if (outcome.timedOut) EXIT_TIMEOUT else outcome.exitCode,
            timedOut = timedOut,
            killedBySystem = !timedOut && outcome.exitCode == EXIT_SIGKILL,
            durationMs = outcome.durationMs,
            stdout = stdoutText,
            stderr = stderrText,
            output = combinedText,
            droppedBytes = outcome.droppedBytes,
            network = effectiveNetwork,
        )
    }

    /** Reads a regular file inside `/work` through [WorkspaceFileGate]. */
    suspend fun readFile(workspaceKey: String, relativePath: String, maxBytes: Int = 1 shl 20): ByteArray = tree.shared {
        withContext(Dispatchers.IO) {
            val rel = normalizeRelative(relativePath)
            val ws = ensureWorkspace(workspaceKey)
            files.openRead(ws, rel).use { g ->
                if (g.size > maxBytes) {
                    throw SandboxError("file_too_large", "File exceeds read limit ($maxBytes bytes)", recoverable = true)
                }
                g.read(0L, g.size.toInt())
            }
        }
    }

    /** Writes a regular file inside `/work` through [WorkspaceFileGate]. */
    suspend fun writeFile(workspaceKey: String, relativePath: String, bytes: ByteArray, append: Boolean = false) {
        tree.shared {
            withContext(Dispatchers.IO) {
                val rel = normalizeRelative(relativePath)
                val ws = ensureWorkspace(workspaceKey)
                files.openWrite(ws, rel, append = append).use { g -> g.write(bytes) }
                sizes.remove(WorkspaceKey.sanitizeDirName(WorkspaceKey.parse(workspaceKey)))
            }
        }
    }

    /** Lists direct entries inside `/work[/<relativePath>]`. */
    suspend fun listFiles(workspaceKey: String, relativePath: String = ""): List<String> = tree.shared {
        withContext(Dispatchers.IO) {
            val rel = if (relativePath.isBlank() || relativePath == "." || relativePath == SandboxPaths.WORKSPACE) {
                ""
            } else {
                normalizeRelative(relativePath)
            }
            val ws = ensureWorkspace(workspaceKey)
            files.list(ws, rel).sorted()
        }
    }

    /** Exports `/work/<relativePath>` to `Download/Walnut/<name>` via MediaStore / ShareExporter. */
    suspend fun exportFile(workspaceKey: String, relativePath: String, name: String? = null): SharedFile {
        val export = exporter ?: throw SandboxError("share_unavailable", "Exporting to Downloads is not configured.")
        return tree.shared {
            val ws = withContext(Dispatchers.IO) { ensureWorkspace(workspaceKey) }
            val (hostFile, saveAs) = withContext(Dispatchers.IO) { ShareRules.check(ws, relativePath, name) }
            val rel = withContext(Dispatchers.IO) {
                val base = ws.canonicalFile
                hostFile.canonicalFile.toRelativeString(base).replace(File.separatorChar, '/')
            }
            val opened = withContext(Dispatchers.IO) { files.openRead(ws, rel) }
            opened.use { gated ->
                try {
                    export(gated, saveAs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SandboxError) {
                    throw e
                } catch (e: FileTooLarge) {
                    throw SandboxError("file_too_large", "At most ${ShareRules.MAX_BYTES shr 20} MB can be exported.", recoverable = true)
                } catch (e: Exception) {
                    Log.w(TAG, "export to Download/Walnut failed", e)
                    throw SandboxError("share_failed", "Saving to Download/Walnut failed: ${e.message ?: e.javaClass.simpleName}", recoverable = true)
                }
            }
        }
    }

    suspend fun cleanupWorkspace(workspaceKey: String) {
        val key = WorkspaceKey.parse(workspaceKey)
        dirs.deleteWorkspace(key)
        sizes.remove(WorkspaceKey.sanitizeDirName(key))
    }

    fun freeBytes(): Long = dirs.root.takeIf { it.exists() }?.usableSpace ?: dirs.root.parentFile?.usableSpace ?: 0L

    fun workspaceBytes(workspaceKey: String): Long {
        val key = WorkspaceKey.parse(workspaceKey)
        val cacheKey = WorkspaceKey.sanitizeDirName(key)
        val now = System.currentTimeMillis()
        sizes[cacheKey]?.takeIf { now - it.at < SIZE_CACHE_MS }?.let { return it.bytes }
        val bytes = treeBytes(dirs.workspace(key).toPath())
        sizes[cacheKey] = SizeEntry(bytes, now)
        return bytes
    }

    fun usage(): SandboxUsage = SandboxUsageReader(dirs).read()

    private fun normalizeRelative(path: String): String {
        val normalized = SandboxPaths.normalize(path)?.takeIf(SandboxPaths::isWritable)
            ?: throw SandboxError("path_outside_workspace", "Path must stay inside /work.", recoverable = true)
        return SandboxPaths.relativeToWorkspace(normalized)
    }

    internal fun launcherTimedOut(exitCode: Int, durationMs: Long, timeoutSec: Int): Boolean =
        exitCode == EXIT_TIMEOUT && durationMs >= timeoutSec * 1000L - TIMEOUT_SLACK_MS

    private fun standIns(): List<String> = dirs.procStandIns.list()?.sorted().orEmpty()

    private fun writeResolvConf() {
        val servers = runCatching(dnsServers).getOrNull().orEmpty().ifEmpty { FALLBACK_DNS }
        files.replace(dirs.rootfs, "etc/resolv.conf", servers.joinToString("") { "nameserver $it\n" }.toByteArray())
    }

    internal companion object {
        internal fun dns(context: Context): List<String> {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val lp = cm.getLinkProperties(cm.activeNetwork ?: return emptyList()) ?: return emptyList()
            return lp.dnsServers.mapNotNull { it.hostAddress }
        }

        internal fun treeBytes(root: Path): Long {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0
            var total = 0L
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) total += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
            })
            return total
        }

        internal suspend fun launch(
            cmd: List<String>,
            env: Map<String, String>,
            limitMs: Long,
            start: (ProcessBuilder) -> Process = ProcessBuilder::start,
        ): ProcOutcome {
            val begin = System.nanoTime()
            var started: Process? = null
            try {
                withContext(launcherThread + NonCancellable) {
                    started = start(sandboxProcess(cmd, env, mergeStderr = false))
                }
            } catch (e: CancellationException) {
                started?.let(::abandon)
                throw e
            }
            val p = started!!
            val outCollector = OutputCollector(ProcRunner.OUTPUT_LIMIT)
            val errCollector = OutputCollector(ProcRunner.OUTPUT_LIMIT)
            val outReader = thread(isDaemon = true, name = "walnut-sandbox-stdout") {
                runCatching { p.inputStream.use(outCollector::drain) }
            }
            val errReader = thread(isDaemon = true, name = "walnut-sandbox-stderr") {
                runCatching { p.errorStream.use(errCollector::drain) }
            }
            try {
                currentCoroutineContext().ensureActive()
                p.outputStream.close()
                val finished = runInterruptible(Dispatchers.IO) { p.waitFor(limitMs, TimeUnit.MILLISECONDS) }
                if (!finished) p.destroyForcibly()
                val code = runInterruptible(Dispatchers.IO) { p.waitFor() }
                runInterruptible(Dispatchers.IO) { outReader.join(READER_GRACE_MS) }
                runInterruptible(Dispatchers.IO) { errReader.join(READER_GRACE_MS) }
                if (outReader.isAlive) runCatching { p.inputStream.close() }
                if (errReader.isAlive) runCatching { p.errorStream.close() }
                val (stdoutBytes, outDropped) = outCollector.snapshot()
                val (stderrBytes, errDropped) = errCollector.snapshot()
                return ProcOutcome(
                    exitCode = code,
                    stdout = stdoutBytes,
                    stderr = stderrBytes,
                    droppedBytes = outDropped + errDropped,
                    timedOut = !finished,
                    durationMs = (System.nanoTime() - begin) / 1_000_000,
                )
            } catch (e: CancellationException) {
                abandon(p)
                throw e
            }
        }

        private fun abandon(p: Process) {
            p.destroy()
            thread(isDaemon = true, name = "walnut-sandbox-reaper") {
                if (!p.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS)) p.destroyForcibly()
            }
        }
    }
}

private fun sandboxProcess(cmd: List<String>, env: Map<String, String>, mergeStderr: Boolean): ProcessBuilder =
    ProcessBuilder(cmd).redirectErrorStream(mergeStderr).apply {
        environment().clear()
        environment().putAll(env)
    }
