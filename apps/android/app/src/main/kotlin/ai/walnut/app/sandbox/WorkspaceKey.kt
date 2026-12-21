package ai.walnut.app.sandbox

import java.security.MessageDigest

/**
 * Sandbox workspace identifier: isolates per-task (`Task`) or per-project (`Project`) `/work` directories.
 * Safe keys map directly to sanitized directory names; arbitrary/long keys fall back to a deterministic SHA-256 hash.
 */
sealed interface WorkspaceKey {
    val wire: String

    data class Task(val id: String) : WorkspaceKey {
        override val wire: String get() = id
    }

    data class Project(val id: String) : WorkspaceKey {
        init {
            require(isValidProjectId(id)) { "invalid project workspace id: $id" }
        }

        override val wire: String get() = "$PROJECT_PREFIX$id"
    }

    companion object {
        private const val PROJECT_PREFIX = "p:"
        private val PROJECT_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
        private val SAFE_DIR = Regex("^[A-Za-z0-9_-]{1,100}$")

        fun isValidProjectId(id: String): Boolean = PROJECT_ID.matches(id)

        fun parse(raw: String?): WorkspaceKey {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return Task("default")
            if (trimmed.startsWith(PROJECT_PREFIX)) {
                val id = trimmed.removePrefix(PROJECT_PREFIX)
                return if (isValidProjectId(id)) Project(id) else Task(trimmed)
            }
            return Task(trimmed)
        }

        /** Deterministic, path-traversal-proof host directory name under `sandbox/workspaces/`. */
        fun sanitizeDirName(key: WorkspaceKey): String = when (key) {
            is Project -> "p-${key.id}"
            is Task -> {
                if (SAFE_DIR.matches(key.id)) {
                    // Avoid colliding with `p-` or `h-` reserved prefixes.
                    if (key.id.startsWith("p-") || key.id.startsWith("h-")) "t-${key.id}" else key.id
                } else {
                    "h-" + sha256Hex(key.id).take(32)
                }
            }
        }

        private fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
