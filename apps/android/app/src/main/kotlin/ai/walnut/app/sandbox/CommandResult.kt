package ai.walnut.app.sandbox

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Result of a single Linux sandbox command execution.
 * [stdout] and [stderr] are captured separately (each bounded by [ProcRunner.OUTPUT_LIMIT]);
 * [output] is their merged view, [droppedBytes] counts truncated bytes beyond the cap,
 * [killedBySystem] marks SIGKILL (typically OOM), and [network] records whether networking was enabled.
 */
data class CommandResult(
    val exitCode: Int,
    val timedOut: Boolean,
    val killedBySystem: Boolean,
    val durationMs: Long,
    val stdout: String,
    val stderr: String,
    val output: String = when {
        stdout.isEmpty() -> stderr
        stderr.isEmpty() -> stdout
        else -> "$stdout\n$stderr"
    },
    val droppedBytes: Long = 0L,
    val network: Boolean = false,
)

/** Known error reported from the sandbox layer to callers / HTTP bridge. */
class SandboxError(
    val code: String,
    message: String,
    val recoverable: Boolean = false,
) : Exception(message)

/** Exported file metadata (saved under Download/Walnut). */
data class SharedFile(
    val name: String,
    val size: Long,
    val savedAs: String,
    val uri: String,
    val sha256: String,
)

sealed interface SandboxStatus {
    data class Unsupported(val reason: String) : SandboxStatus
    data object NotInstalled : SandboxStatus
    data class Installing(val percent: Int, val step: String) : SandboxStatus
    data class Ready(val network: Boolean) : SandboxStatus
    data class Broken(val reason: String) : SandboxStatus
}

/** Default per-workspace size cap (4 GiB); also drives RLIMIT_FSIZE in mikarun. */
const val SANDBOX_WORKSPACE_MAX_BYTES = 4L shl 30

/** Bounded output collector: drains a stream to EOF while retaining at most [limit] bytes. */
internal class OutputCollector(private val limit: Int) {
    private val kept = ByteArrayOutputStream(minOf(limit, READ_CHUNK))
    private var dropped = 0L

    fun drain(input: InputStream) {
        val buf = ByteArray(READ_CHUNK)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            synchronized(this) {
                val room = limit - kept.size()
                if (room > 0) kept.write(buf, 0, minOf(n, room))
                if (n > room) dropped += n - maxOf(room, 0)
            }
        }
    }

    @Synchronized
    fun snapshot(): Pair<ByteArray, Long> = kept.toByteArray() to dropped

    private companion object {
        const val READ_CHUNK = 64 * 1024
    }
}
