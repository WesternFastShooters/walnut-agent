package ai.walnut.app.sandbox

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest

/** Bundled Alpine rootfs archive descriptor. */
class RuntimeBundle(
    val version: String,
    val sha256: String,
    val maxBytes: Long,
    val maxEntries: Int,
    val open: () -> InputStream,
) {
    companion object {
        fun bundled(context: Context): RuntimeBundle = RuntimeBundle(
            version = BundledRuntime.VERSION,
            sha256 = BundledRuntime.SHA256,
            maxBytes = BundledRuntime.FILE_BYTES + BundledRuntime.FILE_BYTES / 4 + (64L shl 20),
            maxEntries = BundledRuntime.ENTRIES + 1000,
        ) { context.assets.open(BundledRuntime.ASSET) }
    }
}

internal val InstallStep.label: String
    get() = when (this) {
        InstallStep.Check -> "Checking sandbox environment"
        InstallStep.Extract -> "Extracting Alpine Linux rootfs"
        InstallStep.Configure -> "Configuring sandbox runtime"
        InstallStep.Done -> "Completed"
    }

/**
 * Installs or upgrades the bundled Alpine 3.22.7 rootfs completely offline:
 * Check -> Extract (streaming XZ + SHA-256 verification + atomic swap) -> Configure -> Done.
 * Preserves existing per-task `/work` directories and `/root` home across upgrades.
 */
class RootfsInstaller(
    private val dirs: SandboxDirs,
    private val state: SandboxState,
    private val bundle: RuntimeBundle,
    private val abis: () -> List<String> = { Build.SUPPORTED_ABIS.toList() },
    private val freeBytes: () -> Long = { dirs.root.parentFile?.usableSpace ?: 0L },
    private val selfTest: suspend () -> Pair<Int, String> = { runSelfTest(dirs) },
    private val procReadable: (String) -> Boolean = ::hostCanRead,
    private val prepareDev: (File) -> Unit = { ProotDevices.prepareRootfsDev(it, dirs.gate) },
    private val dnsServers: () -> List<String> = { emptyList() },
) {
    private val fresh get() = File(dirs.root, "rootfs.new")
    private val old get() = File(dirs.root, "rootfs.old")

    suspend fun install(onProgress: (InstallStep, Int) -> Unit = { _, _ -> }) = dirs.tree.exclusive {
        withContext(Dispatchers.IO) {
            val upToDate = state.installedVersion == bundle.version
            if (state.completedStep() == InstallStep.Done && state.status.value is SandboxStatus.Ready && upToDate) {
                onProgress(InstallStep.Done, 100)
                return@withContext
            }
            var step = state.completedStep()?.let { done -> STEPS.getOrNull(STEPS.indexOf(done) + 1) } ?: InstallStep.Check
            if (state.completedStep() == InstallStep.Done && !upToDate) step = InstallStep.Check
            try {
                for (s in STEPS.drop(STEPS.indexOf(step))) {
                    onProgress(s, PERCENT.getValue(s))
                    state.installing(s.label, PERCENT.getValue(s))
                    run(s)
                    state.markStep(s, bundle.version)
                }
            } catch (e: CancellationException) {
                state.markBroken("Sandbox preparation was interrupted")
                throw e
            } catch (e: Exception) {
                state.markBroken(e.message ?: e.javaClass.simpleName)
                throw e
            } finally {
                state.cleared()
            }
        }
    }

    suspend fun reset() = dirs.exclusiveWrite {
        state.resetting()
        try {
            deleteReachable(dirs.root)
            deleteReachable(dirs.tmp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.markBroken("Failed to reset sandbox: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            state.cleared()
        }
    }

    suspend fun clearWorkspaces() = dirs.exclusiveWrite { deleteReachable(dirs.workspaces) }

    private suspend fun run(s: InstallStep) {
        when (s) {
            InstallStep.Check -> check()
            InstallStep.Extract -> extractAndSwap()
            InstallStep.Configure -> configure()
            InstallStep.Done -> deleteReachable(old)
        }
    }

    private fun extractAndSwap() {
        RootfsExtractor.deleteTree(fresh)
        deleteReachable(old)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            DigestInputStream(BufferedInputStream(bundle.open(), 1 shl 16), digest).use { raw ->
                val keepOpen = object : FilterInputStream(raw) {
                    override fun close() = Unit
                }
                RootfsExtractor.extractTar(
                    XZInputStream(keepOpen),
                    fresh,
                    maxBytes = bundle.maxBytes,
                    maxEntries = bundle.maxEntries,
                )
                val buf = ByteArray(1 shl 16)
                while (raw.read(buf) >= 0) Unit
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != bundle.sha256) throw IOException("Rootfs archive SHA-256 checksum mismatch")
        } catch (e: Exception) {
            RootfsExtractor.deleteTree(fresh)
            throw IOException("Failed to unpack bundled Alpine rootfs: ${e.message}", e)
        }
        if (Files.exists(dirs.rootfs.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            dirs.ensureHome()
            Files.move(dirs.rootfs.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        Files.move(fresh.toPath(), dirs.rootfs.toPath(), StandardCopyOption.ATOMIC_MOVE)
        deleteReachable(old)
    }

    private suspend fun check() {
        if ("arm64-v8a" !in abis()) throw IOException("Sandbox requires an arm64-v8a device")
        cleanupStaleArtifacts()
        val free = freeBytes()
        val need = 2 * bundle.maxBytes
        if (free < need) {
            throw IOException("Insufficient storage for sandbox: need ${need shr 20} MB, have ${free / (1 shl 20)} MB")
        }
        val (code, out) = selfTest()
        val lines = out.lines().map { it.trim() }
        if (code != 0 || lines.firstOrNull() != "mikarun ok") {
            val detail = lines.lastOrNull { it.isNotEmpty() } ?: "exit code $code"
            throw IOException("Sandbox launcher self-test failed: $detail")
        }
        state.recordIsolation(
            lines.firstOrNull { it.startsWith("seccomp unavailable") }?.removePrefix("seccomp unavailable:")?.trim(),
        )
    }

    /** 清理上次中断遗留的非激活态临时解压/切换目录，避免低空间真机反复误报 Insufficient storage。 */
    private fun cleanupStaleArtifacts() {
        runCatching { RootfsExtractor.deleteTree(fresh) }
            .onFailure { runCatching { Log.w(TAG, "Failed to clean stale ${fresh.name}: ${it.message}") } }
        runCatching { deleteReachable(old) }
            .onFailure { runCatching { Log.w(TAG, "Failed to clean stale ${old.name}: ${it.message}") } }
        val staleExtras = dirs.root.listFiles { f ->
            f.name.startsWith("rootfs.") && f.name != fresh.name && f.name != old.name
        }.orEmpty()
        for (extra in staleExtras) {
            runCatching { RootfsExtractor.deleteTree(extra) }
                .onFailure { runCatching { Log.w(TAG, "Failed to clean stale ${extra.name}: ${it.message}") } }
        }
    }

    private fun configure() {
        writeInRootfs("etc/hosts", "127.0.0.1 localhost\n::1 localhost\n")
        writeInRootfs("etc/resolv.conf", dnsServers().ifEmpty { FALLBACK_DNS }.joinToString("") { "nameserver $it\n" })
        runCatching { dirs.gate.mkdirs(dirs.rootfs, "work") }
        runCatching { dirs.gate.mkdirs(dirs.rootfs, "opt/walnut/mcp-cache") }
        prepareDev(dirs.rootfs)
        writeProcStandIns()
    }

    private fun writeInRootfs(rel: String, text: String) {
        try {
            dirs.gate.replace(dirs.rootfs, rel, text.toByteArray(Charsets.UTF_8), mode = 420 /* 0644 */)
        } catch (e: SandboxError) {
            throw IOException("$rel cannot be written in rootfs (${e.code})")
        }
    }

    private fun deleteReachable(dir: File) {
        val parent = dir.parentFile ?: return
        dirs.gate.deleteTree(parent, dir.name)
    }

    private fun writeProcStandIns() {
        RootfsExtractor.deleteTree(dirs.procStandIns)
        dirs.procStandIns.mkdirs()
        for ((name, content) in procStandInContents()) {
            if (!procReadable("/proc/$name")) File(dirs.procStandIns, name).writeText(content)
        }
    }

    companion object {
        private const val TAG = "RootfsInstaller"
        private val STEPS = InstallStep.entries.toList()
        private val PERCENT = mapOf(
            InstallStep.Check to 0,
            InstallStep.Extract to 5,
            InstallStep.Configure to 90,
            InstallStep.Done to 100,
        )

        fun create(context: Context): RootfsInstaller {
            val app = context.applicationContext
            val dirs = SandboxDirs(app)
            return RootfsInstaller(
                dirs = dirs,
                state = SandboxState.get(app),
                bundle = RuntimeBundle.bundled(app),
                dnsServers = { AndroidSandbox.dns(app) },
            )
        }

        private fun hostCanRead(path: String): Boolean =
            runCatching { File(path).inputStream().use { it.read() }; true }.getOrDefault(false)

        private suspend fun runSelfTest(dirs: SandboxDirs): Pair<Int, String> {
            val o = AndroidSandbox.launch(listOf(dirs.lib("libmikarun.so").path, "--self-test"), emptyMap(), 15_000)
            return o.exitCode to String(o.output, Charsets.UTF_8)
        }

        private fun procStandInContents(): Map<String, String> {
            val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val bootSec = System.currentTimeMillis() / 1000
            return linkedMapOf(
                "stat" to buildString {
                    append("cpu  0 0 0 0 0 0 0 0 0 0\n")
                    for (i in 0 until cpus) append("cpu$i 0 0 0 0 0 0 0 0 0 0\n")
                    append("intr 0\nctxt 0\nbtime $bootSec\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n")
                },
                "loadavg" to "0.00 0.00 0.00 1/1 1\n",
                "uptime" to "1.00 1.00\n",
                "version" to "Linux version ${System.getProperty("os.version") ?: "0"} (walnut@sandbox) #1 SMP PREEMPT\n",
                "vmstat" to "nr_free_pages 0\nnr_inactive_anon 0\nnr_active_anon 0\nnr_inactive_file 0\nnr_active_file 0\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n",
            )
        }
    }
}
