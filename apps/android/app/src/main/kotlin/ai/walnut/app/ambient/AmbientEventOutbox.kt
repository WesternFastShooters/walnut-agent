package ai.walnut.app.ambient

import java.util.ArrayDeque

/**
 * 可靠事件外发缓冲队列（Spec 7.2）：
 * - 有界内存队列：最多保留 [maxItems] 条、超过 [ttlMs] 的旧语音自动丢弃；
 * - 指数退避重试：1s -> 2s -> 4s -> ... 上限 30s；
 * - 引擎恢复时可调用 [drainReady] / [forceRetryNow] 立即补发。
 *
 * 纯 JVM 实现，不依赖 Android API，方便单元测试覆盖。
 */
class AmbientEventOutbox(
    private val maxItems: Int = DEFAULT_MAX_ITEMS,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val DEFAULT_MAX_ITEMS = 50
        const val DEFAULT_TTL_MS = 5 * 60_000L
        const val DEFAULT_BASE_BACKOFF_MS = 1_000L
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L
    }

    data class OutboxItem(
        val id: String,
        val jsonBody: String,
        val createdAtMs: Long,
        val attempts: Int = 0,
    )

    private val lock = Any()
    private val queue = ArrayDeque<OutboxItem>()
    private var consecutiveFailures = 0
    private var nextAttemptAtMs = 0L

    fun enqueue(id: String, jsonBody: String, createdAtMs: Long = clock()): Int {
        synchronized(lock) {
            pruneExpiredLocked(clock())
            while (queue.size >= maxItems) {
                queue.removeFirst()
            }
            queue.addLast(OutboxItem(id = id, jsonBody = jsonBody, createdAtMs = createdAtMs))
            return queue.size
        }
    }

    fun size(): Int = synchronized(lock) {
        pruneExpiredLocked(clock())
        queue.size
    }

    fun nextRetryDelayMs(nowMs: Long = clock()): Long = synchronized(lock) {
        (nextAttemptAtMs - nowMs).coerceAtLeast(0L)
    }

    fun forceRetryNow() {
        synchronized(lock) {
            consecutiveFailures = 0
            nextAttemptAtMs = 0L
        }
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
            consecutiveFailures = 0
            nextAttemptAtMs = 0L
        }
    }

    /**
     * 按先进先出顺序尝试发送所有未过期事件。
     * 遇到发送失败（[sender] 返回 false 或抛异常）即停止本轮并计算下一次退避时间。
     * @return 本轮成功发送的条数。
     */
    fun flush(sender: (OutboxItem) -> Boolean): Int {
        var sent = 0
        while (true) {
            val item = synchronized(lock) {
                val now = clock()
                pruneExpiredLocked(now)
                if (queue.isEmpty() || now < nextAttemptAtMs) null else queue.peekFirst()
            } ?: break

            val ok = try {
                sender(item)
            } catch (_: Throwable) {
                false
            }

            if (ok) {
                synchronized(lock) {
                    if (queue.peekFirst()?.id == item.id) {
                        queue.removeFirst()
                    }
                    consecutiveFailures = 0
                    nextAttemptAtMs = 0L
                }
                sent += 1
            } else {
                synchronized(lock) {
                    if (queue.peekFirst()?.id == item.id) {
                        val head = queue.removeFirst()
                        queue.addFirst(head.copy(attempts = head.attempts + 1))
                    }
                    consecutiveFailures += 1
                    val shift = (consecutiveFailures - 1).coerceAtMost(10)
                    val backoff = (baseBackoffMs shl shift).coerceAtMost(maxBackoffMs)
                    nextAttemptAtMs = clock() + backoff
                }
                break
            }
        }
        return sent
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val cutoff = nowMs - ttlMs
        while (queue.isNotEmpty() && queue.peekFirst()!!.createdAtMs < cutoff) {
            queue.removeFirst()
        }
    }
}
