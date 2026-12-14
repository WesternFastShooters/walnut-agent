package ai.pieto.app.sandbox

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal const val MAX_JOBS = 4
internal const val JOB_KEEP_BYTES = 1 shl 20

/** Long-lived sandbox process handle; closing terminates the entire process tree. */
interface SandboxProcess : Closeable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun awaitExit(timeoutMs: Long): Int? = null
}

/** Manages background sandbox jobs for a task with bounded ring-buffered output. */
class SandboxJobs(private val max: Int = MAX_JOBS, private val keepBytes: Int = JOB_KEEP_BYTES) {
    private val jobs = LinkedHashMap<String, Job>()
    private var seq = 0

    @Synchronized fun running(): Int = jobs.values.count { it.running }
    @Synchronized fun full(): Boolean = running() >= max
    @Synchronized fun add(command: String, process: SandboxProcess): Job =
        Job("job${++seq}", command, process, keepBytes).also { jobs[it.id] = it; it.start() }
    @Synchronized fun get(id: String): Job? = jobs[id]
    @Synchronized fun all(): List<Job> = jobs.values.toList()
    fun stopAll() = all().forEach { it.stop() }

    class Job(val id: String, val command: String, private val process: SandboxProcess, private val keepBytes: Int) {
        val startedAt = System.currentTimeMillis()
        private val lock = Object()
        private var kept = ByteArray(8192)
        private var len = 0
        private var base = 0L
        private val open = AtomicInteger(2)
        private val closed = AtomicBoolean(false)
        @Volatile var stopped = false; private set
        @Volatile var exitCode: Int? = null; private set
        @Volatile var endedAt: Long? = null; private set
        val running get() = endedAt == null

        val status get() = when {
            running -> "running"
            stopped -> "stopped"
            else -> "exited"
        }

        val runtimeMs get() = (endedAt ?: System.currentTimeMillis()) - startedAt
        val totalBytes: Long get() = synchronized(lock) { base + len }

        internal fun start() {
            pump(process.stdout, "out")
            pump(process.stderr, "err")
        }

        private fun pump(input: InputStream, tag: String) = thread(isDaemon = true, name = "pieto-job-$id-$tag") {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) append(buf, n)
                }
            } catch (_: Exception) {
            } finally {
                if (open.decrementAndGet() == 0) finish()
            }
        }

        private fun finish() {
            exitCode = runCatching { process.awaitExit(5_000) }.getOrNull()
            endedAt = System.currentTimeMillis()
            close()
            synchronized(lock) { lock.notifyAll() }
        }

        private fun close() {
            if (closed.compareAndSet(false, true)) runCatching { process.close() }
        }

        fun stop() {
            if (!running) return
            stopped = true
            close()
        }

        private fun append(b: ByteArray, n: Int) = synchronized(lock) {
            val need = len + n
            if (need > kept.size) kept = kept.copyOf(maxOf(need, minOf(kept.size * 2, keepBytes + n)))
            System.arraycopy(b, 0, kept, len, n)
            len = need
            if (len > keepBytes) {
                val drop = len - keepBytes
                System.arraycopy(kept, drop, kept, 0, keepBytes)
                len = keepBytes
                base += drop
            }
            lock.notifyAll()
        }

        fun read(offset: Long, limit: Int): Pair<ByteArray, Long> = synchronized(lock) {
            val from = maxOf(offset, base)
            if (from >= base + len) return ByteArray(0) to from
            val start = (from - base).toInt()
            kept.copyOfRange(start, minOf(start + limit, len)) to from
        }

        fun await(offset: Long, timeoutMs: Long) {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (running && base + len <= offset) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) return
                    lock.wait(left)
                }
            }
        }
    }
}
