package ai.walnut.app.phone

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Every screen-driving phone action runs here, one at a time, in a single serial queue. Each call
 * has its own execution [budgetMs] that excludes time spent waiting for the user ([Scope.userWait]:
 * confirmations, handoffs), plus an overall [maxTotalMs] cap and an optional [queueTimeoutMs] cap
 * for waiting behind an already-running screen call. A call that overruns is interrupted; if its
 * thread doesn't come back, the worker thread is abandoned and replaced so the queue never wedges
 * behind a stuck driver.
 */
class SerialWorker internal constructor(
    private val name: String,
    private val clock: () -> Long,
    private val awaitFinished: (CountDownLatch) -> Boolean,
) {
    constructor(name: String) : this(name, ::now, { it.await(1000, TimeUnit.MILLISECONDS) })

    class Scope internal constructor(private val clock: () -> Long = ::now) {
        internal val waited = AtomicLong()
        @Volatile internal var waitingSince = NO_WAIT
        private var waitDepth = 0

        /** Runs [block] (which waits for the user) without charging it to the call's own budget. */
        fun <T> userWait(block: () -> T): T {
            if (waitDepth > 0) {
                waitDepth++
                return try {
                    block()
                } finally {
                    waitDepth--
                }
            }
            val start = clock()
            waitDepth = 1
            waitingSince = start
            try {
                return block()
            } finally {
                waited.addAndGet((clock() - start).coerceAtLeast(0L))
                waitingSince = NO_WAIT
                waitDepth = 0
            }
        }

        internal fun charged(startedAt: Long, at: Long): Long {
            val since = waitingSince
            val activeWait = if (since != NO_WAIT) (at - since).coerceAtLeast(0L) else 0L
            return at - startedAt - waited.get() - activeWait
        }
    }

    sealed interface Outcome<out T> {
        class Done<T>(val value: T) : Outcome<T>
        class Failed(val error: Throwable) : Outcome<Nothing>

        /** Ran past its budget/cap, or waited too long in the queue ([queued]: never got to start). */
        class TimedOut(val queued: Boolean) : Outcome<Nothing>

        /** Interrupted by [interruptCurrent] / [retire] (stop). */
        object Interrupted : Outcome<Nothing>
    }

    private enum class AdmissionState { QUEUED, RUNNING, CANCELLED }

    private val generation = AtomicLong()
    @Volatile private var executor: ExecutorService = newExecutor()
    private val current = AtomicReference<Thread?>(null)
    private val retirementLock = Any()
    private var currentOwner: Any? = null
    private val ownerBodies = HashMap<Any, Int>()
    private val drainWaiters = HashMap<Any, MutableList<() -> Unit>>()
    private var retirementEpoch = 0L

    private fun newExecutor(): ExecutorService {
        val gen = generation.incrementAndGet()
        return Executors.newSingleThreadExecutor { r -> Thread(r, "$name-$gen").apply { isDaemon = true } }
    }

    /**
     * Runs [job] on the worker; blocks the caller until it finishes or overruns.
     *
     * - [budgetMs]: max active execution time excluding [Scope.userWait] intervals.
     * - [maxTotalMs]: overall wall-clock cap from submission (including user waits).
     * - [queueTimeoutMs]: max wall-clock time allowed to wait in the queue before starting
     *   (defaults to [maxTotalMs]). If exceeded before the job starts, it is cancelled cleanly and
     *   [Outcome.TimedOut] with `queued = true` is returned.
     * - [callerDeadlineReached]: reads an existing admission fact when caller interruption is
     *   observed. It must be nonblocking: later expiry cannot rewrite the captured outcome.
     */
    fun <T> run(
        budgetMs: Long,
        maxTotalMs: Long,
        owner: Any? = null,
        queueTimeoutMs: Long = maxTotalMs,
        callerDeadlineReached: () -> Boolean = { false },
        job: (Scope) -> T,
    ): Outcome<T> {
        fun callerInterruption(queued: Boolean = false): Outcome<Nothing> =
            if (callerDeadlineReached()) Outcome.TimedOut(queued = queued) else Outcome.Interrupted

        val admittedEpoch = synchronized(retirementLock) { retirementEpoch }
        val scope = Scope(clock)
        val submitted = clock()
        var admission = AdmissionState.QUEUED // Protected by retirementLock, including the body claim.
        var startedAt = 0L // Zero is a valid clock value; admission is the execution state.
        val finished = CountDownLatch(1)
        val exec = executor
        val future: Future<T> = try {
            exec.submit(Callable {
                val startTime = clock() // May block in a test/clock provider; never inside the admission lock.
                val self = Thread.currentThread()
                var registered = false
                try {
                    synchronized(retirementLock) {
                        if (admission != AdmissionState.QUEUED || admittedEpoch != retirementEpoch || self.isInterrupted) {
                            admission = AdmissionState.CANCELLED
                            throw InterruptedException()
                        }
                        admission = AdmissionState.RUNNING
                        startedAt = startTime
                        current.set(self)
                        currentOwner = owner
                        if (owner != null) {
                            ownerBodies[owner] = (ownerBodies[owner] ?: 0) + 1
                            registered = true
                        }
                    }
                    val prevScope = activeScope.get()
                    activeScope.set(scope)
                    try {
                        job(scope)
                    } finally {
                        if (prevScope != null) activeScope.set(prevScope) else activeScope.remove()
                    }
                } finally {
                    val drained = synchronized(retirementLock) {
                        if (current.compareAndSet(self, null)) currentOwner = null
                        Thread.interrupted() // don't leak an interrupt into the next job
                        finished.countDown()
                        if (registered && owner != null) {
                            val remaining = checkNotNull(ownerBodies[owner]) - 1
                            if (remaining == 0) {
                                ownerBodies.remove(owner)
                                drainWaiters.remove(owner)?.toList().orEmpty()
                            } else {
                                ownerBodies[owner] = remaining
                                emptyList()
                            }
                        } else {
                            emptyList()
                        }
                    }
                    // Lifecycle observers may release device resources; never call them under the worker lock.
                    drained.forEach { runCatching(it) }
                }
            })
        } catch (e: RejectedExecutionException) {
            return Outcome.Failed(e)
        }

        val queueCap = minOf(queueTimeoutMs, maxTotalMs)
        while (true) {
            try {
                val value = future.get(POLL_MS, TimeUnit.MILLISECONDS)
                // Device code may consume interruption. Retirement and delivery share this
                // commit point; a drained old body must not publish a successful old value.
                return synchronized(retirementLock) {
                    if (admittedEpoch != retirementEpoch) Outcome.Interrupted else Outcome.Done(value)
                }
            } catch (_: TimeoutException) {
                val t = clock()
                val state = synchronized(retirementLock) { admission to startedAt }
                if (state.first != AdmissionState.RUNNING) {
                    if (t - submitted > queueCap) {
                        val cancelledBeforeStart = synchronized(retirementLock) {
                            if (admission != AdmissionState.QUEUED) false
                            else {
                                admission = AdmissionState.CANCELLED
                                true
                            }
                        }
                        if (cancelledBeforeStart) {
                            val interrupted = if (Thread.currentThread().isInterrupted) callerInterruption(queued = true) else null
                            future.cancel(false)
                            return interrupted ?: Outcome.TimedOut(queued = true)
                        }
                    }
                    continue
                }
                if (scope.charged(state.second, t) > budgetMs || t - submitted > maxTotalMs) {
                    future.cancel(true)
                    val interrupted = abandonIfStuck(exec, finished) { callerInterruption() }
                    return interrupted ?: if (Thread.currentThread().isInterrupted) callerInterruption() else Outcome.TimedOut(queued = false)
                }
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                return if (cause is InterruptedException) Outcome.Interrupted else Outcome.Failed(cause)
            } catch (_: CancellationException) {
                // A retired executor removes queued Futures without running their Callables.
                // This is an unexecuted call, not a user stop of a running operation.
                return if (synchronized(retirementLock) { admission != AdmissionState.RUNNING }) {
                    Outcome.TimedOut(queued = true)
                } else {
                    Outcome.Interrupted
                }
            } catch (_: InterruptedException) {
                val interrupted = callerInterruption()
                future.cancel(true)
                Thread.currentThread().interrupt()
                return interrupted
            }
        }
    }

    /** Retires already-admitted calls; later calls can continue using the same worker. */
    fun retire() = synchronized(retirementLock) {
        retirementEpoch++
        interruptCurrent()
    }

    /** Interrupts the job that is running now, if any (the stop button). Gates treat it as STOP. */
    fun interruptCurrent(owner: Any? = null) = synchronized(retirementLock) {
        if (owner == null || currentOwner == owner) {
            current.get()?.interrupt()
        }
    }

    /** A cancelled Future may be done while its body still owns device work. */
    fun afterDrained(owner: Any, action: () -> Unit) {
        val ready = synchronized(retirementLock) {
            if ((ownerBodies[owner] ?: 0) == 0) true
            else {
                drainWaiters.getOrPut(owner) { mutableListOf() }.add(action)
                false
            }
        }
        if (ready) action()
    }

    fun shutdown() {
        shutdown(executor)
    }

    private fun shutdown(exec: ExecutorService) {
        // run() submits Futures. Complete only those shutdownNow actually removed;
        // a running job still follows the existing interruption and budget rules.
        for (task in exec.shutdownNow()) {
            (task as? Future<*>)?.cancel(false)
        }
    }

    /** Cancellation completes the Future before its body exits; wait for this job's own finally. */
    private fun abandonIfStuck(
        exec: ExecutorService,
        finished: CountDownLatch,
        callerInterruption: () -> Outcome<Nothing>,
    ): Outcome<Nothing>? {
        if (finished.count == 0L) return null
        val interrupted = try {
            if (awaitFinished(finished)) return null
            null
        } catch (_: InterruptedException) {
            // Capture the caller's cause before restoring its flag or waiting for retirement.
            val outcome = callerInterruption()
            Thread.currentThread().interrupt()
            outcome
        }
        synchronized(retirementLock) {
            // The job can finish as its grace period expires. Its successor may reuse the same
            // thread, so only this completion signal can authorize retiring the executor.
            if (finished.count != 0L && executor === exec) {
                current.set(null)
                currentOwner = null
                executor = newExecutor()
                shutdown(exec)
            }
        }
        return interrupted
    }

    companion object {
        private const val POLL_MS = 50L
        private const val NO_WAIT = Long.MIN_VALUE
        private val activeScope = ThreadLocal<Scope?>()

        /** Returns the active [Scope] if called on a [SerialWorker] execution thread, else null. */
        fun currentScope(): Scope? = activeScope.get()

        /**
         * Runs [block] without charging its duration against the current [SerialWorker] job's
         * [budgetMs]. If called outside a [SerialWorker] thread, invokes [block] directly.
         */
        fun <T> runUserWait(block: () -> T): T {
            val scope = activeScope.get()
            return if (scope != null) scope.userWait(block) else block()
        }

        internal fun now(): Long = System.nanoTime() / 1_000_000
    }
}
