package ai.walnut.app.sandbox

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs

/** Raw process outcome; [timedOut] tracks Kotlin-side fallback timeout. */
internal class ProcOutcome(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: ByteArray,
    val droppedBytes: Long,
    val timedOut: Boolean,
    val durationMs: Long,
) {
    val output: ByteArray
        get() = when {
            stdout.isEmpty() -> stderr
            stderr.isEmpty() -> stdout
            else -> stdout + byteArrayOf('\n'.code.toByte()) + stderr
        }
}

/** Builds `libmikarun.so` + `libproot.so` command lines and isolated environment maps. */
object ProcRunner {
    const val OUTPUT_LIMIT = 1 shl 20
    const val PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val NO_PROXY =
        "localhost,127.0.0.1,::1,127.0.0.0/8,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,100.64.0.0/10," +
            "fc00::/7,fe80::/10,.localhost,.local,.lan,.home.arpa,.internal"

    private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val RESERVED_ENV = setOf(
        "PROOT_LOADER", "PROOT_TMP_DIR", "HOME", "PATH", "LANG", "TMPDIR", "TZ",
        "WALNUT_WORKSPACE", "TERM", "HISTFILE",
        "http_proxy", "https_proxy", "all_proxy", "no_proxy",
        "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY",
    )

    fun isAllowedEnvName(name: String): Boolean = ENV_NAME.matches(name) && name !in RESERVED_ENV

    fun argv(
        dirs: SandboxDirs,
        workspaceWorkDir: File,
        cwd: String,
        timeoutSec: Int,
        network: Boolean,
        standIns: List<String>,
        command: List<String>,
        devices: List<String> = ProotDevices.bindArgs(),
        pty: Boolean = false,
        ptyCols: Int = 80,
        ptyRows: Int = 24,
        ptySizePath: File? = null,
        maxFileMb: Long = SANDBOX_WORKSPACE_MAX_BYTES shr 20,
    ): List<String> = buildList {
        add(dirs.lib("libmikarun.so").path)
        if (timeoutSec > 0) addAll(listOf("--timeout", timeoutSec.toString()))
        addAll(listOf("--net", if (network) "on" else "off"))
        addAll(listOf("--max-file-mb", maxFileMb.toString()))
        if (pty) addAll(listOf("--pty", "--pty-cols", ptyCols.toString(), "--pty-rows", ptyRows.toString()))
        if (pty && ptySizePath != null) addAll(listOf("--pty-size", ptySizePath.path))
        add("--")
        add(dirs.lib("libproot.so").path)
        addAll(listOf("--kill-on-exit", "--link2symlink", "-0", "-r", dirs.rootfs.path))
        addAll(devices)
        addAll(listOf("-b", "/proc", "-b", "/sys"))
        for (s in standIns) addAll(listOf("-b", "${File(dirs.procStandIns, s).path}:/proc/$s"))
        if (Files.isDirectory(dirs.home.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            addAll(listOf("-b", "${dirs.home.path}:${SandboxPaths.HOME}"))
        }
        addAll(
            listOf(
                "-b", "${workspaceWorkDir.path}:${SandboxPaths.WORKSPACE}",
                "-b", "${dirs.mcpCache.path}:${SandboxPaths.MCP_CACHE}",
                "-w", if (cwd.isEmpty()) SandboxPaths.WORKSPACE else "${SandboxPaths.WORKSPACE}/$cwd",
            ),
        )
        addAll(command)
    }

    fun env(
        dirs: SandboxDirs,
        workspaceKey: String,
        proxy: String = "",
        pty: Boolean = false,
        extra: Map<String, String> = emptyMap(),
        bypassLocal: Boolean = true,
    ): Map<String, String> = buildMap {
        put("PROOT_LOADER", dirs.lib("libproot_loader.so").path)
        put("PROOT_TMP_DIR", dirs.tmp.path)
        put("HOME", SandboxPaths.HOME)
        put("PATH", PATH)
        put("LANG", "C.UTF-8")
        put("TMPDIR", "/tmp")
        put("TZ", timezone())
        put("WALNUT_WORKSPACE", workspaceKey)
        if (pty) {
            put("TERM", "xterm-256color")
            put("HISTFILE", "/dev/null")
        }
        if (proxy.isNotBlank()) {
            for (name in listOf("http_proxy", "https_proxy", "all_proxy")) {
                put(name, proxy)
                put(name.uppercase(), proxy)
            }
            val noProxyValue = if (bypassLocal) NO_PROXY else ""
            put("no_proxy", noProxyValue)
            put("NO_PROXY", noProxyValue)
        }
        extra.forEach { (name, value) ->
            require(isAllowedEnvName(name)) { "Invalid environment variable name: $name" }
            require(!value.contains('\u0000')) { "Environment values cannot contain NUL" }
            put(name, value)
        }
    }

    internal fun timezone(zone: () -> ZoneId = ZoneId::systemDefault): String {
        val z = runCatching(zone).getOrNull() ?: return "UTC"
        val fixed = z as? ZoneOffset ?: z.id.takeIf { it.startsWith("GMT") || it.startsWith("UT") }?.let { z.normalized() as? ZoneOffset }
        val s = fixed?.totalSeconds ?: return z.id
        if (s == 0) return "UTC"
        if (s % 3600 == 0 && s / 3600 in -12..14) return "Etc/GMT" + (if (s > 0) "-" else "+") + abs(s / 3600)
        val a = abs(s)
        val hm = String.format(Locale.ROOT, "%02d%02d", a / 3600, a / 60 % 60)
        val posix = String.format(Locale.ROOT, "%02d:%02d", a / 3600, a / 60 % 60) +
            (if (a % 60 != 0) String.format(Locale.ROOT, ":%02d", a % 60) else "")
        return if (s > 0) "<+$hm>-$posix" else "<-$hm>$posix"
    }

    internal fun collect(input: InputStream, limit: Int = OUTPUT_LIMIT): Pair<ByteArray, Long> =
        OutputCollector(limit).apply { drain(input) }.snapshot()
}
