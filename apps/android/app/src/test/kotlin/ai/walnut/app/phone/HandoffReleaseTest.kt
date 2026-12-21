package ai.walnut.app.phone

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HandoffReleaseTest {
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

    private fun newWorker(name: String): SerialWorker {
        val w = SerialWorker(name)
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

    @Test
    fun otherTaskRunsScreenToolsImmediatelyWhileTaskAWaitsInHandoff() {
        val gate = WalnutBubbleGate()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val displayReleased = AtomicBoolean(false)
        val prepareRanOnWorker = AtomicBoolean(false)
        val completeRanOnWorker = AtomicBoolean(false)
        val completeCount = AtomicInteger(0)

        val server = PhoneBridgeServer(
            bubbleGate = gate,
            screenWorker = newWorker("handoff-release-test"),
            defaultBudgetMs = 300L,
            runBudgetMs = 600L,
            maxTotalMs = 10_000L,
            queueTimeoutMs = 200L,
            handoffTimeoutMs = 5_000L,
            handoffPreparer = { taskId ->
                prepareRanOnWorker.set(SerialWorker.currentScope() != null)
                displayReleased.set(true)
                events.add("prepare:$taskId")
            },
            handoffCompleter = { taskId ->
                completeRanOnWorker.set(SerialWorker.currentScope() != null)
                completeCount.incrementAndGet()
                val note = gate.consumeHandoffNote(taskId)
                events.add("complete:$taskId:$note")
                ToolOutput("resumed:$taskId:$note")
            },
            toolExecutor = { taskId, tool, _ ->
                events.add("tool:$taskId:$tool")
                assertTrue("VirtualDisplay must be released before Task B uses screen", displayReleased.get())
                ToolOutput("ok:$taskId:$tool")
            },
        )
        cleanupServers.add(server)
        server.start()

        val pool = newPool(4)
        val taskAFuture = pool.submit(Callable {
            post(
                server,
                "/tool",
                JSONObject()
                    .put("taskId", "task-A")
                    .put("tool", "handoff")
                    .put("args", JSONObject().put("reason", "请输入支付密码")),
            )
        })

        // Wait until Task A is registered in pending handoff
        val deadline = System.currentTimeMillis() + 3_000L
        while (gate.currentHandoffReason("task-A") == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("请输入支付密码", gate.currentHandoffReason("task-A"))
        assertTrue("Phase 1 prepareHandoff must run on screenWorker", prepareRanOnWorker.get())
        assertTrue("VirtualDisplay release hook must run before blocking in handoff", displayReleased.get())
        assertEquals("Phase 3 must not run until user resumes", 0, completeCount.get())

        // While Task A is blocked in handoff, Task B MUST run screen tools immediately without phone_busy
        for (tool in listOf("open", "screen", "tap")) {
            val (codeB, bodyB) = post(
                server,
                "/tool",
                JSONObject().put("taskId", "task-B").put("tool", tool),
            )
            assertEquals(200, codeB)
            assertTrue("Task B $tool should succeed during Task A handoff, got $bodyB", bodyB.getBoolean("ok"))
            assertEquals("ok:task-B:$tool", bodyB.getString("text"))
        }

        // Task A's pending handoff must remain intact and unaffected by Task B's screen calls
        assertEquals("请输入支付密码", gate.currentHandoffReason("task-A"))
        assertFalse("Task A must still be waiting for user resume", taskAFuture.isDone)

        // Resolve Task A's handoff -> Phase 3 completes cleanly
        assertTrue(gate.resolveHandoff("task-A", "密码已输入"))
        val (codeA, bodyA) = taskAFuture.get(5, TimeUnit.SECONDS)
        assertEquals(200, codeA)
        assertTrue("Task A handoff should succeed after CONTINUE, got $bodyA", bodyA.getBoolean("ok"))
        assertEquals("resumed:task-A:密码已输入", bodyA.getString("text"))
        assertTrue("Phase 3 completeHandoff must run on screenWorker", completeRanOnWorker.get())
        assertEquals(1, completeCount.get())
        assertNull(gate.currentHandoffReason("task-A"))
        assertEquals(
            listOf("prepare:task-A", "tool:task-B:open", "tool:task-B:screen", "tool:task-B:tap", "complete:task-A:密码已输入"),
            events,
        )
    }

    @Test
    fun stopEndpointAbortsWaitingHandoffWithoutInterruptingConcurrentScreenTask() {
        val gate = WalnutBubbleGate()
        val completeCalled = AtomicBoolean(false)
        val taskBInConfirm = CountDownLatch(1)

        val server = PhoneBridgeServer(
            bubbleGate = gate,
            screenWorker = newWorker("handoff-stop-test"),
            defaultBudgetMs = 500L,
            runBudgetMs = 1_000L,
            maxTotalMs = 10_000L,
            queueTimeoutMs = 200L,
            handoffTimeoutMs = 5_000L,
            handoffPreparer = { _ -> },
            handoffCompleter = { _ ->
                completeCalled.set(true)
                ToolOutput("should-not-run")
            },
            toolExecutor = { taskId, tool, _ ->
                when (tool) {
                    PhoneToolCatalog.TAP -> {
                        taskBInConfirm.countDown()
                        val d = gate.confirm(
                            ConfirmRequest(
                                sentence = "确认点击",
                                target = "提交",
                                taskId = taskId,
                                timeoutMs = 5_000L,
                            ),
                        )
                        ToolOutput("tap:${d.name}", isError = d != Decision.ALLOW)
                    }
                    else -> ToolOutput("ok:$tool")
                }
            },
        )
        cleanupServers.add(server)
        server.start()

        val pool = newPool(4)
        val taskAFuture = pool.submit(Callable {
            post(
                server,
                "/tool",
                JSONObject()
                    .put("taskId", "task-A")
                    .put("tool", "handoff")
                    .put("args", JSONObject().put("reason", "请完成人脸识别")),
            )
        })

        val deadlineA = System.currentTimeMillis() + 3_000L
        while (gate.currentHandoffReason("task-A") == null && System.currentTimeMillis() < deadlineA) {
            Thread.sleep(10)
        }
        assertNotNull(gate.currentHandoffReason("task-A"))

        // Start Task B on screenWorker while Task A is waiting in handoff
        val taskBFuture = pool.submit(Callable {
            post(server, "/tool", JSONObject().put("taskId", "task-B").put("tool", "tap"))
        })
        assertTrue(taskBInConfirm.await(5, TimeUnit.SECONDS))
        val deadlineB = System.currentTimeMillis() + 3_000L
        var promptB: PendingConfirmation? = null
        while (promptB == null && System.currentTimeMillis() < deadlineB) {
            promptB = gate.currentPendingConfirmation("task-B")
            Thread.sleep(10)
        }
        assertNotNull(promptB)

        // Stop Task A -> must unblock Task A immediately without touching Task B
        val (stopCode, stopBody) = post(server, "/stop", JSONObject().put("taskId", "task-A").put("reason", "user_stop"))
        assertEquals(200, stopCode)
        assertTrue(stopBody.getBoolean("stopped"))

        val (codeA, bodyA) = taskAFuture.get(5, TimeUnit.SECONDS)
        assertEquals(200, codeA)
        assertFalse("stopped handoff must return ok=false", bodyA.getBoolean("ok"))
        assertFalse("Phase 3 completeHandoff must NOT run on STOP", completeCalled.get())
        assertNull(gate.currentHandoffReason("task-A"))

        // Task B must still be alive in its confirmation prompt and finish cleanly when approved
        assertFalse("stopping Task A must not interrupt Task B", taskBFuture.isDone)
        assertTrue(gate.resolveConfirmation("task-B", promptB!!.promptId, allow = true))
        val (codeB, bodyB) = taskBFuture.get(5, TimeUnit.SECONDS)
        assertEquals(200, codeB)
        assertTrue(bodyB.getBoolean("ok"))
        assertEquals("tap:ALLOW", bodyB.getString("text"))
    }

    @Test
    fun bubbleGateHandoffExplicitTaskIdDoesNotClobberActiveTaskId() {
        val gate = WalnutBubbleGate()
        gate.activeTaskId = "task-B"
        val pool = newPool(2)

        val handoffFuture = pool.submit(Callable {
            gate.handoff(reason = "手动操作", timeoutMs = 5_000L, taskId = "task-A")
        })

        val deadline = System.currentTimeMillis() + 3_000L
        while (gate.currentHandoffReason("task-A") == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("手动操作", gate.currentHandoffReason("task-A"))
        assertNull("must not register under activeTaskId", gate.currentHandoffReason("task-B"))
        assertEquals("activeTaskId must remain untouched", "task-B", gate.activeTaskId)

        assertTrue(gate.resolveHandoff("task-A", "完成"))
        assertEquals(HandoffResult.CONTINUE, handoffFuture.get(5, TimeUnit.SECONDS))
        assertEquals("完成", gate.consumeHandoffNote("task-A"))
        assertEquals("task-B", gate.activeTaskId)
    }
}
