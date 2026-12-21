package ai.walnut.app.sandbox

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Rules for exporting a file from `/work` to Android `Download/Walnut/`. */
object ShareRules {
    const val MAX_BYTES = 100L shl 20
    const val EXPORT_DIR_NAME = "Walnut"
    const val NAME_MAX_BYTES = 240

    /**
     * Validates [path] (relative to `/work` or `/work/...`) inside [workspaceRoot],
     * refuses symlinks/directories/escapes/files > 100 MB, and sanitizes the output filename.
     */
    fun check(workspaceRoot: File, path: String, name: String? = null): Pair<File, String> {
        val p = SandboxPaths.normalize(path)?.takeIf(SandboxPaths::isWritable)
            ?: throw SandboxError("path_outside_workspace", "Only files inside /work can be exported.", recoverable = true)
        val rel = SandboxPaths.relativeToWorkspace(p)
        if (rel.isEmpty()) {
            throw SandboxError("not_a_file", "$p is not a regular file.", recoverable = true)
        }
        val f = SandboxPaths.resolveHost(workspaceRoot, rel)
            ?: throw SandboxError("path_outside_workspace", "Only files inside /work can be exported; links escaping /work are refused.", recoverable = true)
        val given = name?.trim()?.takeIf { it.isNotEmpty() } ?: f.name
        if (!plainName(given)) {
            throw SandboxError("invalid_arguments", "name: must be a plain file name without control characters", recoverable = true)
        }
        val saveAs = fitName(given)
        val hp = f.toPath()
        if (!Files.exists(hp, LinkOption.NOFOLLOW_LINKS)) {
            throw SandboxError("file_not_found", "$p does not exist.", recoverable = true)
        }
        if (!Files.isRegularFile(hp, LinkOption.NOFOLLOW_LINKS)) {
            throw SandboxError("not_a_file", "$p is not a regular file.", recoverable = true)
        }
        val size = Files.size(hp)
        if (size > MAX_BYTES) {
            throw SandboxError("file_too_large", "$p is ${size shr 20} MB; at most 100 MB can be exported.", recoverable = true)
        }
        return f to saveAs
    }

    fun plainName(n: String): Boolean = SandboxPaths.plainName(n)

    /** Truncates [name] to at most [maxBytes] UTF-8 bytes (and [maxChars] code points), keeping extension when feasible. */
    fun fitName(name: String, maxBytes: Int = NAME_MAX_BYTES, maxChars: Int = Int.MAX_VALUE): String {
        fun bytes(t: String) = t.toByteArray(Charsets.UTF_8).size
        fun chars(t: String) = t.codePointCount(0, t.length)
        if (bytes(name) <= maxBytes && chars(name) <= maxChars) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0) name.substring(dot) else ""
        val keepExt = ext.isNotEmpty() && bytes(ext) <= 32 && chars(ext) < maxChars
        val base = if (keepExt) name.substring(0, dot) else name
        val roomBytes = maxBytes - if (keepExt) bytes(ext) else 0
        val roomChars = if (maxChars == Int.MAX_VALUE) Int.MAX_VALUE else maxChars - if (keepExt) chars(ext) else 0
        val sb = StringBuilder()
        var used = 0
        var count = 0
        var i = 0
        while (i < base.length && count < roomChars) {
            val cp = base.codePointAt(i)
            val n = bytes(String(Character.toChars(cp)))
            if (used + n > roomBytes) break
            sb.appendCodePoint(cp)
            used += n
            count++
            i += Character.charCount(cp)
        }
        return sb.toString() + if (keepExt) ext else ""
    }

    fun hiddenChar(cp: Int): Boolean = SandboxPaths.hiddenChar(cp)
}
