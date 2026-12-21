package ai.walnut.app.phone

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SerialWorkerTest {
    private val cleanupServers = mutableListOf<PhoneBridgeServer>()
    private val cleanupWorkers = mutableListOf<SerialWorker>()
    private val cleanupPools = mutableListOf<ExecutorService>()

    @After
    fun tearDown() {
        cleanupServers.forEach { runCatching { it.stop() } }
        cleanupServers.clear()
        cleanupWorkers.forEach { runCatching { it.shutdown() } }
        cleanupWorkers.clear()
        cleanupPools.forEach { runCatching { it.shutdownNow() } }
        cleanupPools.clear()
    }

    private fun newWorker(
        name: String = "test-worker",
        clock: (() -> Long)? = null,
        awaitFinished: ((CountDownLatch) -> Boolean)? = null,
    ): SerialWorker {
        val w = if (clock != null || awaitFinished != null) {
            SerialWorker(
                name = name,
                clock = clock ?: SerialWorker::now,
                awaitFinished = awaitFinished ?: { it.await(1000, TimeUnit.MILLISECONDS) },
            )
        } else {
            SerialWorker(name)
        }
        cleanupWorkers.add(w)
        return w
    }

    private fun newPool(n: Int = 4): ExecutorService {
        val pool = Executors.newFixedThreadPool(n)
        cleanupPools.add(pool)
        return pool
    }

    private fun post(server: PhoneBridgeServer, path: String, body: JSONObject): Pair<Int, JSONObject> {
        val conn = (URL("${server.baseUrl}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${server.token}")
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
        return code to JSONObject(text)
    }

    // ---------- SerialWorker core tests ----------

    @Test
    fun serialExecutionOrderAndNoOverlap() {
        val worker = newWorker("serial-order")
        val pool = newPool(4)
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        val f1 = pool.submit<SerialWorker.Outcome<Int>> {
            worker.run(budgetMs = 5_000, maxTotalMs = 5_000) {
                val c = active.incrementAndGet()
                maxConcurrent.accumulateAndGet(c, ::maxOf)
                order.add(1)
                firstEntered.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
                active.decrementAndGet()
                1
            }
        }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        val f2 = pool.submit<SerialWorker.Outcome<Int>> {
            worker.run(budgetMs = 5_000, maxTotalMs = 5_000) {
                val c = active.incrementAndGet()
                maxConcurrent.accumulateAndGet(c, ::maxOf)
                order.add(2)
                active.decrementAndGet()
                2
            }
        }
        // Let f2 enqueue before releasing f1
        Thread.sleep(60)
        releaseFirst.countDown()

        val r1 = f1.get(5, TimeUnit.SECONDS)
        val r2 = f2.get(5, TimeUnit.SECONDS)
        assertTrue(r1 is SerialWorker.Outcome.Done && r1.value == 1)
        assertTrue(r2 is SerialWorker.Outcome.Done && r2.value == 2)
        assertEquals(1, maxConcurrent.get())
        assertEquals(listOf(1, 2), order)
    }

    @Test
    fun userWaitPausesBudgetCharging() {
        val time = AtomicLong(1_000L)
        val worker = newWorker("budget-pause", clock = time::get)
        val pool = newPool(2)
        val enteredWait = CountDownLatch(1)
        val releaseWait = CountDownLatch(1)

        val future = pool.submit<SerialWorker.Outcome<String>> {
            worker.run(budgetMs = 100L, maxTotalMs = 10_000L) { scope ->
                assertSame(scope, SerialWorker.currentScope())
                SerialWorker.runUserWait {
                    enteredWait.countDown()
                    check(releaseWait.await(5, TimeUnit.SECONDS))
                }
                "ok"
            }
        }
        assertTrue(enteredWait.await(5, TimeUnit.SECONDS))

        // Advance clock far past budgetMs (100ms) while inside userWait, still below maxTotalMs (10_000ms)
        time.addAndGet(5_000L)
        Thread.sleep(120) // Allow multiple POLL_MS cycles to observe the advanced clock
        assertFalse("userWait time must not be charged against budgetMs", future.isDone)

        releaseWait.countDown()
        val outcome = future.get(5, TimeUnit.SECONDS)
        assertTrue("expected Done but got $outcome", outcome is SerialWorker.Outcome.Done && outcome.value == "ok")
        assertNull("ThreadLocal scope must not leak to caller thread", SerialWorker.currentScope())
    }

    @Test
    fun activeOverrunInterruptsAndReturnsNonQueuedTimeout() {
        val worker = newWorker("active-overrun")
        val wasInterrupted = AtomicBoolean(false)

        val outcome = worker.run(budgetMs = 120L, maxTotalMs = 5_000L) {
            try {
                Thread.sleep(5_000L)
            } catch (_: InterruptedException) {
                wasInterrupted.set(true)
            }
            "late"
        }

        assertTrue("expected TimedOut(queued=false) but got $outcome", outcome is SerialWorker.Outcome.TimedOut && !outcome.queued)
        assertTrue("overrunning job must be interrupted", wasInterrupted.get())
    }

    @Test
    fun stuckUninterruptibleThreadIsAbandonedAndReplaced() {
        val releaseStuck = CountDownLatch(1)
        val worker = newWorker(
            name = "stuck-abandon",
            awaitFinished = { it.await(80, TimeUnit.MILLISECONDS) },
        )
        try {
            val outcome = worker.run(budgetMs = 80L, maxTotalMs = 5_000L) {
                while (true) {
                    try {
                        if (releaseStuck.await(5, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        // Simulate wedged uninterruptible driver
                    }
                }
                "stuck"
            }
            assertTrue(outcome is SerialWorker.Outcome.TimedOut && !outcome.queued)

            // Worker must have replaced its stuck thread so the next job succeeds immediately
            val next = worker.run(budgetMs = 2_000L, maxTotalMs = 2_000L) { "recovered" }
            assertTrue("expected Done(recovered) but got $next", next is SerialWorker.Outcome.Done && next.value == "recovered")
        } finally {
            releaseStuck.countDown()
        }
    }

    @Test
    fun queueTimeoutFailsFastWhileRunningJobWaitsInUserWait() {
        val worker = newWorker("queue-timeout")
        val pool = newPool(3)
        val inUserWait = CountDownLatch(1)
        val releaseUserWait = CountDownLatch(1)

        val runningJob = pool.submit<SerialWorker.Outcome<String>> {
            worker.run(budgetMs = 500L, maxTotalMs = 10_000L, owner = "task-1") {
                SerialWorker.runUserWait {
                    inUserWait.countDown()
                    check(releaseUserWait.await(5, TimeUnit.SECONDS))
                }
                "first-done"
            }
        }
        assertTrue(inUserWait.await(5, TimeUnit.SECONDS))

        val competingStart = System.nanoTime()
        val competingOutcome = worker.run(
            budgetMs = 500L,
            maxTotalMs = 10_000L,
            queueTimeoutMs = 150L,
            owner = "task-2",
        ) { "should-never-run" }
        val elapsedMs = (System.nanoTime() - competingStart) / 1_000_000

        assertTrue(
            "expected TimedOut(queued=true) but got $competingOutcome",
            competingOutcome is SerialWorker.Outcome.TimedOut && competingOutcome.queued,
        )
        assertTrue("queueTimeoutMs should fail fast (took ${elapsedMs}ms)", elapsedMs < 2_000L)
        assertFalse("first job must remain alive", runningJob.isDone)

        releaseUserWait.countDown()
        val firstOutcome = runningJob.get(5, TimeUnit.SECONDS)
        assertTrue(firstOutcome is SerialWorker.Outcome.Done && firstOutcome.value == "first-done")
    }

    @Test
    fun interruptCurrentMatchesOwnerByValueAndReturnsInterrupted() {
        val worker = newWorker("interrupt-owner")
        val pool = newPool(2)
        val entered = CountDownLatch(1)

        val future = pool.submit<SerialWorker.Outcome<String>> {
            worker.run(budgetMs = 5_000L, maxTotalMs = 5_000L, owner = String("task-stop".toCharArray())) {
                entered.countDown()
                Thread.sleep(5_000L)
                "never"
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Different owner must NOT interrupt
        worker.interruptCurrent("other-task")
        Thread.sleep(80)
        assertFalse(future.isDone)

        // Matching owner (distinct String instance, equal value) MUST interrupt immediately
        worker.interruptCurrent(String("task-stop".toCharArray()))
        val outcome = future.get(5, TimeUnit.SECONDS)
        assertSame(SerialWorker.Outcome.Interrupted, outcome)
    }

    @Test
    fun shutdownCancelsQueuedFuturesWithoutRunningBodies() {
        val worker = newWorker("shutdown-queue")
        val executor = SerialWorker::class.java.getDeclaredField("executor").apply {
            isAccessible = true
        }.get(worker) as ExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = AtomicInteger(0)
        try {
            executor.submit {
                entered.countDown()
                release.await()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = List(2) { executor.submit(Callable { ran.incrementAndGet() }) }
            assertTrue(queued.all { !it.isDone })

            worker.shutdown()
            for (future in queued) {
                assertTrue(future.isDone)
                assertTrue(future.isCancelled)
                try {
                    future.get(0, TimeUnit.MILLISECONDS)
                    fail("removed task must not produce a value")
                } catch (_: CancellationException) {
                }
            }
            assertEquals(0, ran.get())
        } finally {
            release.countDown()
            worker.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    // ---------- PhoneBridgeServer + WalnutBubbleGate integration tests ----------

    private fun startTestBridge(
        gate: WalnutBubbleGate,
        defaultBudgetMs: Long = 200L,
        maxTotalMs: Long = 10_000L,
        queueTimeoutMs: Long = 200L,
        executor: (taskId: String, canonicalTool: String, argsJson: JSONObject) -> ToolOutput,
    ): PhoneBridgeServer {
        val server = PhoneBridgeServer(
            bubbleGate = gate,
            screenWorker = newWorker("bridge-test"),
            defaultBudgetMs = defaultBudgetMs,
            runBudgetMs = defaultBudgetMs * 2,
            maxTotalMs = maxTotalMs,
            queueTimeoutMs = queueTimeoutMs,
            toolExecutor = executor,
        )
        cleanupServers.add(server)
        server.start()
        return server
    }

    @Test
    fun nonScreenToolsRunConcurrentlyWhileScreenToolWaitsForConfirmation() {
        val gate = WalnutBubbleGate()
        val confirmEntered = CountDownLatch(1)
        val server = startTestBridge(gate, defaultBudgetMs = 200L, maxTotalMs = 10_000L, queueTimeoutMs = 200L) { taskId, tool, _ ->
            when (tool) {
                PhoneToolCatalog.TAP -> {
                    confirmEntered.countDown()
                    val decision = gate.confirm(
                        ConfirmRequest(
                            sentence = "确认点击发送",
                            target = "发送",
                            taskId = taskId,
                            timeoutMs = 5_000L,
                        ),
                    )
                    ToolOutput("tap:${decision.name}", isError = decision != Decision.ALLOW)
                }
                PhoneToolCatalog.APPS -> ToolOutput("apps-list-ok")
                PhoneToolCatalog.CLIPBOARD -> ToolOutput("clipboard-ok")
                PhoneToolCatalog.CALENDAR_LIST -> ToolOutput("calendar-ok")
                else -> ToolOutput("unexpected:$tool", isError = true)
            }
        }
        val pool = newPool(4)

        val tapFuture: Future<Pair<Int, JSONObject>> = pool.submit(Callable {
            post(server, "/tool", JSONObject().put("taskId", "screen-task").put("tool", "tap"))
        })
        assertTrue(confirmEntered.await(5, TimeUnit.SECONDS))

        // Wait until the pending confirmation is registered
        val deadline = System.currentTimeMillis() + 3_000L
        var prompt: PendingConfirmation? = null
        while (prompt == null && System.currentTimeMillis() < deadline) {
            prompt = gate.currentPendingConfirmation("screen-task")
            Thread.sleep(10)
        }
        assertNotNull("pending confirmation should be visible", prompt)

        // Sleep past defaultBudgetMs (200ms) while waiting for user confirmation — must NOT time out
        Thread.sleep(300)
        assertFalse("screen tool waiting in confirm must not time out on budgetMs", tapFuture.isDone)

        // Concurrent non-screen tools MUST run immediately without blocking or clobbering activeTaskId
        val (appsCode, appsBody) = post(server, "/tool", JSONObject().put("taskId", "other-task-1").put("tool", "apps"))
        val (clipCode, clipBody) = post(server, "/tool", JSONObject().put("taskId", "other-task-2").put("tool", "clipboard"))
        val (calCode, calBody) = post(server, "/tool", JSONObject().put("taskId", "other-task-3").put("tool", "calendar_list"))

        assertEquals(200, appsCode)
        assertTrue(appsBody.getBoolean("ok"))
        assertEquals("apps-list-ok", appsBody.getString("text"))

        assertEquals(200, clipCode)
        assertTrue(clipBody.getBoolean("ok"))
        assertEquals("clipboard-ok", clipBody.getString("text"))

        assertEquals(200, calCode)
        assertTrue(calBody.getBoolean("ok"))
        assertEquals("calendar-ok", calBody.getString("text"))

        assertEquals("non-screen tools must not clobber screen task's activeTaskId", "screen-task", gate.activeTaskId)

        // Now approve the confirmation and verify the tap finishes cleanly
        assertTrue(gate.resolveConfirmation("screen-task", prompt!!.promptId, allow = true))
        val (tapCode, tapBody) = tapFuture.get(5, TimeUnit.SECONDS)
        assertEquals(200, tapCode)
        assertTrue(tapBody.getBoolean("ok"))
        assertEquals("tap:ALLOW", tapBody.getString("text"))
    }

    @Test
    fun nonScreenToolsRunConcurrentlyWhileScreenToolWaitsForHandoff() {
        val gate = WalnutBubbleGate()
        val server = startTestBridge(gate, defaultBudgetMs = 200L, maxTotalMs = 10_000L, queueTimeoutMs = 200L) { _, tool, _ ->
            when (tool) {
                PhoneToolCatalog.HANDOFF -> {
                    val res = gate.handoff("请手动输入验证码", timeoutMs = 5_000L)
                    ToolOutput("handoff:${res.name}", isError = res != HandoffResult.CONTINUE)
                }
                PhoneToolCatalog.APPS -> ToolOutput("apps-during-handoff")
                else -> ToolOutput("unexpected:$tool", isError = true)
            }
        }
        val pool = newPool(2)

        val handoffFuture = pool.submit(Callable {
            post(server, "/tool", JSONObject().put("taskId", "handoff-task").put("tool", "handoff"))
        })
        val deadline = System.currentTimeMillis() + 3_000L
        while (gate.currentHandoffReason("handoff-task") == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertNotNull(gate.currentHandoffReason("handoff-task"))

        Thread.sleep(300) // Exceeds defaultBudgetMs (200ms) while in handoff
        val (appsCode, appsBody) = post(server, "/tool", JSONObject().put("taskId", "bg-task").put("tool", "apps"))
        assertEquals(200, appsCode)
        assertTrue(appsBody.getBoolean("ok"))
        assertEquals("apps-during-handoff", appsBody.getString("text"))
        assertEquals("handoff-task", gate.activeTaskId)

        assertTrue(gate.resolveHandoff("handoff-task", "已完成"))
        val (hCode, hBody) = handoffFuture.get(5, TimeUnit.SECONDS)
        assertEquals(200, hCode)
        assertTrue(hBody.getBoolean("ok"))
        assertTrue(hBody.getString("text").contains("handoff:CONTINUE"))
    }

    @Test
    fun competingScreenToolFailsFastWithPhoneBusy() {
        val gate = WalnutBubbleGate()
        val server = startTestBridge(gate, defaultBudgetMs = 500L, maxTotalMs = 10_000L, queueTimeoutMs = 180L) { taskId, tool, _ ->
            when (tool) {
                PhoneToolCatalog.TAP -> {
                    val d = gate.confirm(ConfirmRequest(sentence = "确认操作", taskId = taskId, timeoutMs = 5_000L))
                    ToolOutput("tap:${d.name}", isError = d != Decision.ALLOW)
                }
                PhoneToolCatalog.SCREEN -> ToolOutput("screen-ok")
                else -> ToolOutput("other")
            }
        }
        val pool = newPool(2)

        val first = pool.submit(Callable {
            post(server, "/tool", JSONObject().put("taskId", "task-1").put("tool", "tap"))
        })
        val deadline = System.currentTimeMillis() + 3_000L
        var prompt: PendingConfirmation? = null
        while (prompt == null && System.currentTimeMillis() < deadline) {
            prompt = gate.currentPendingConfirmation("task-1")
            Thread.sleep(10)
        }
        assertNotNull(prompt)

        val startNs = System.nanoTime()
        val (code2, body2) = post(server, "/tool", JSONObject().put("taskId", "task-2").put("tool", "screen"))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000

        assertEquals(200, code2)
        assertFalse(body2.getBoolean("ok"))
        assertEquals("phone_busy", body2.getString("error"))
        assertTrue("competing screen call should fail fast (took ${elapsedMs}ms)", elapsedMs < 2_000L)

        // First call is unaffected and completes when approved
        assertTrue(gate.resolveConfirmation("task-1", prompt!!.promptId, allow = true))
        val (_, body1) = first.get(5, TimeUnit.SECONDS)
        assertTrue(body1.getBoolean("ok"))
        assertEquals("tap:ALLOW", body1.getString("text"))
    }

    @Test
    fun stopEndpointInterruptsWaitingScreenToolCleanly() {
        val gate = WalnutBubbleGate()
        val server = startTestBridge(gate, defaultBudgetMs = 5_000L, maxTotalMs = 10_000L, queueTimeoutMs = 1_000L) { taskId, tool, _ ->
            when (tool) {
                PhoneToolCatalog.TAP -> {
                    val d = gate.confirm(ConfirmRequest(sentence = "确认发送", taskId = taskId, timeoutMs = 10_000L))
                    ToolOutput("tap:${d.name}", isError = d != Decision.ALLOW)
                }
                PhoneToolCatalog.SCREEN -> ToolOutput("screen-after-stop")
                else -> ToolOutput("other")
            }
        }
        val pool = newPool(2)

        val waitingCall = pool.submit(Callable {
            post(server, "/tool", JSONObject().put("taskId", "task-stop").put("tool", "tap"))
        })
        val deadline = System.currentTimeMillis() + 3_000L
        while (gate.currentPendingConfirmation("task-stop") == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertNotNull(gate.currentPendingConfirmation("task-stop"))

        val (stopCode, stopBody) = post(server, "/stop", JSONObject().put("taskId", "task-stop").put("reason", "user_stop"))
        assertEquals(200, stopCode)
        assertTrue(stopBody.getBoolean("stopped"))

        val (tapCode, tapBody) = waitingCall.get(5, TimeUnit.SECONDS)
        assertEquals(200, tapCode)
        assertFalse("stopped screen call must return ok=false", tapBody.getBoolean("ok"))
        assertNull("pending confirmation must be cleared after /stop", gate.currentPendingConfirmation("task-stop"))

        // Worker must remain healthy for subsequent screen calls
        val (nextCode, nextBody) = post(server, "/tool", JSONObject().put("taskId", "task-next").put("tool", "screen"))
        assertEquals(200, nextCode)
        assertTrue(nextBody.getBoolean("ok"))
        assertEquals("screen-after-stop", nextBody.getString("text"))
    }
}
