package ai.walnut.app.sandbox

import java.io.File
import java.nio.file.Files

/** Canonical in-sandbox paths & traversal checks for Walnut's per-task `/work` isolation. */
object SandboxPaths {
    const val WORKSPACE = "/work"
    const val MCP_CACHE = "/opt/walnut/mcp-cache"
    const val HOME = "/root"

    private const val ILLEGAL_NAME_CHARS = "/\\:*?\"<>|"

    /** Single filename: no separators, `.`, `..`, illegal chars, leading/trailing spaces or dots, or control/format/line-separator characters. */
    fun plainName(n: String): Boolean =
        n.isNotEmpty() &&
            n != "." && n != ".." &&
            !n.first().isWhitespace() && !n.last().isWhitespace() &&
            n.first() != '.' && n.last() != '.' &&
            n.none { it in ILLEGAL_NAME_CHARS } &&
            n.codePoints().noneMatch(::hiddenChar)

    /** ISO control characters, Unicode format (Cf), and U+2028/U+2029. */
    fun hiddenChar(cp: Int): Boolean =
        Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT.toInt() || cp == 0x2028 || cp == 0x2029

    /**
     * Normalizes [path] relative to [cwd] (default `/work`).
     * Returns null if empty, contains NUL, escapes root via `..`, or lands outside `/work`.
     */
    fun normalize(path: String, cwd: String = WORKSPACE): String? {
        if (path.isEmpty() || '\u0000' in path) return null
        val parts = ArrayDeque<String>()
        for (seg in (if (path.startsWith("/")) path else "$cwd/$path").split('/')) when (seg) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull() ?: return null
            else -> parts.addLast(seg)
        }
        val n = "/" + parts.joinToString("/")
        return n.takeIf { under(it, WORKSPACE) }
    }

    /** Workspace `/work` is writable. */
    fun isWritable(normalized: String): Boolean = under(normalized, WORKSPACE)

    /** Strips `/work` prefix to yield a relative path inside the host workspace directory. */
    fun relativeToWorkspace(normalized: String): String =
        normalized.removePrefix(WORKSPACE).trimStart('/')

    /**
     * Resolves [sandboxRel] under [root], checking every path segment against symlink escape
     * and verifying the final canonical path stays inside [root].
     */
    fun resolveHost(root: File, sandboxRel: String): File? {
        val base = root.canonicalFile
        var cur = base
        for (seg in sandboxRel.split('/')) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") return null
            cur = File(cur, seg)
            val p = cur.toPath()
            if (Files.isSymbolicLink(p)) {
                if (!Files.exists(p)) return null
                cur = cur.canonicalFile
                if (!inside(cur, base)) return null
            }
        }
        return cur.canonicalFile.takeIf { inside(it, base) }
    }

    private fun under(p: String, root: String) = p == root || p.startsWith("$root/")
    private fun inside(f: File, base: File) = f == base || f.path.startsWith(base.path + File.separator)
}
