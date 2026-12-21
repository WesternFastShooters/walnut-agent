package ai.walnut.app.sandbox

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

enum class InstallStep { Check, Extract, Configure, Done }

/**
 * Persistent installation state for the on-device Alpine Linux sandbox.
 * Progress lives in `files/sandbox/state.json` (wiped on reset); user settings live in
 * `files/sandbox-settings.json` (preserved across resets).
 */
class SandboxState internal constructor(
    private val dirs: SandboxDirs,
    private val settingsFile: File,
    private val abis: () -> List<String>,
) {
    constructor(context: Context) : this(
        dirs = SandboxDirs(context),
        settingsFile = File(context.filesDir, "sandbox-settings.json"),
        abis = { Build.SUPPORTED_ABIS.toList() },
    )

    private val recordFile get() = File(dirs.root, "state.json")
    internal val pendingPackageRestore get() = File(dirs.root, "apk-restore")
    private var installing: SandboxStatus.Installing? = null
    private val _status = MutableStateFlow(read())
    val status: StateFlow<SandboxStatus> = _status.asStateFlow()

    /** Default offline security posture (per-call `allowNetwork` can opt in when permitted). */
    var networkAllowed: Boolean
        get() = settings().optBoolean("networkAllowed", false)
        set(value) {
            putSetting("networkAllowed", value)
            refresh()
        }

    val isolationIssue: String?
        get() = record().optString("isolationIssue", "").ifEmpty { null }

    val installedVersion: String?
        get() = record().optString("version", "").ifEmpty { null }

    @Synchronized
    fun completedStep(): InstallStep? =
        record().optString("completedStep", "").ifEmpty { null }?.let { n ->
            InstallStep.entries.firstOrNull { it.name == n }
        }

    @Synchronized
    fun markStep(s: InstallStep) = markStep(s, null)

    @Synchronized
    internal fun markStep(s: InstallStep, version: String?) {
        val r = record()
        r.put("completedStep", s.name)
        r.remove("broken")
        if (s == InstallStep.Done) {
            version?.let { r.put("version", it) }
            r.put("doneAt", System.currentTimeMillis())
            installing = null
        }
        writeJson(recordFile, r)
        refresh()
    }

    @Synchronized
    internal fun installing(step: String, percent: Int) {
        installing = SandboxStatus.Installing(percent, step)
        refresh()
    }

    @Synchronized
    internal fun markBroken(reason: String) {
        installing = null
        val r = record()
        r.put("broken", reason)
        writeJson(recordFile, r)
        refresh()
    }

    @Synchronized
    internal fun recordIsolation(issue: String?) {
        val r = record()
        if (issue == null) r.remove("isolationIssue") else r.put("isolationIssue", issue)
        writeJson(recordFile, r)
    }

    @Synchronized
    internal fun resetting() {
        Files.deleteIfExists(recordFile.toPath())
        installing("Resetting sandbox", 0)
    }

    @Synchronized
    internal fun cleared() {
        installing = null
        refresh()
    }

    @Synchronized
    fun refresh() {
        _status.value = read()
    }

    private fun read(): SandboxStatus {
        if ("arm64-v8a" !in abis()) return SandboxStatus.Unsupported("Sandbox requires an arm64-v8a device")
        installing?.let { return it }
        val r = record()
        val step = r.optString("completedStep", "").ifEmpty { null }
        val broken = r.optString("broken", "").ifEmpty { null }
        // Alpine's /bin/sh is an absolute symlink to /bin/busybox; check NOFOLLOW_LINKS.
        val hasShell = Files.exists(File(dirs.rootfs, "bin/sh").toPath(), LinkOption.NOFOLLOW_LINKS)
        return when {
            step == InstallStep.Done.name && hasShell -> SandboxStatus.Ready(network = networkAllowed)
            step == InstallStep.Done.name -> SandboxStatus.Broken("Sandbox rootfs is incomplete (/bin/sh missing)")
            broken != null -> SandboxStatus.Broken(broken)
            step != null -> SandboxStatus.Broken("Sandbox installation did not finish (last step: $step)")
            else -> SandboxStatus.NotInstalled
        }
    }

    private fun record(): JSONObject = readJson(recordFile)
    private fun settings(): JSONObject = readJson(settingsFile)

    @Synchronized
    private fun putSetting(key: String, value: Any) {
        val s = settings()
        s.put(key, value)
        writeJson(settingsFile, s)
    }

    companion object {
        fun get(context: Context): SandboxState = SandboxOwner.of(context).sandboxState

        private fun readJson(f: File): JSONObject =
            runCatching { JSONObject(f.readText()) }.getOrNull() ?: JSONObject()

        private fun writeJson(f: File, o: JSONObject) {
            f.parentFile?.mkdirs()
            AtomicFiles.write(f, o.toString(), durable = true)
        }
    }
}
