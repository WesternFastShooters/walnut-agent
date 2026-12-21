package ai.walnut.app.phone

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * P0-1：确认 / 恢复只能在 App 进程内完成。HTTP `/confirm`、`/resume` 即使带正确 token 也一律 403，
 * 进程内确认必须带属于该任务的 promptId。
 */
class ConfirmChannelTest {
    private lateinit var server: PhoneBridgeServer
    private val gate = WalnutBubbleGate.shared
    private val executor = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        server = PhoneBridgeServer()
        server.start()
    }

    @After
    fun tearDown() {
        gate.attentionListener = null
        gate.abortTask(null, "test_cleanup")
        gate.clearAborted("task-http")
        gate.clearAborted("task-a")
        server.stop()
        executor.shutdownNow()
    }

    private fun post(path: String, body: JSONObject): Pair<Int, JSONObject> {
        val conn = (URL("${server.baseUrl}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${server.token}")
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
        return code to JSONObject(text)
    }

    private fun startConfirm(taskId: String): Pair<java.util.concurrent.Future<Decision>, PendingConfirmation> {
        val future = executor.submit<Decision> {
            gate.confirm(ConfirmRequest(sentence = "将在 微信 执行发送操作", target = "发送", taskId = taskId, timeoutMs = 5_000L))
        }
        val deadline = System.currentTimeMillis() + 2_000L
        var prompt: PendingConfirmation? = null
        while (prompt == null && System.currentTimeMillis() < deadline) {
            prompt = gate.currentPendingConfirmation(taskId)
            Thread.sleep(5L)
        }
        return future to prompt!!
    }

    @Test
    fun httpConfirmAndResumeAreForbiddenEvenWithValidToken() {
        val (future, prompt) = startConfirm("task-http")
        val (code, body) = post("/confirm", JSONObject().put("taskId", "task-http").put("promptId", prompt.promptId).put("allow", true))
        assertEquals(403, code)
        assertFalse(body.getBoolean("ok"))
        assertEquals("confirm_channel_forbidden", body.getString("error"))
        // 不带 promptId 的兜底批准也不行
        assertEquals(403, post("/confirm", JSONObject().put("allow", true)).first)
        assertEquals(403, post("/resume", JSONObject().put("taskId", "task-http")).first)
        // 仍在等待用户
        assertFalse(future.isDone)
        assertNotNull(gate.currentPendingConfirmation("task-http"))
        // 进程内拒绝收尾
        assertTrue(gate.resolveConfirmation("task-http", prompt.promptId, allow = false))
        assertEquals(Decision.DENY, future.get(2, TimeUnit.SECONDS))
    }

    @Test
    fun inProcessConfirmRequiresMatchingPromptAndTask() {
        val (future, prompt) = startConfirm("task-a")
        assertFalse("缺 promptId 拒绝", gate.resolveConfirmation("task-a", null, allow = true))
        assertFalse("缺 taskId 拒绝", gate.resolveConfirmation(null, prompt.promptId, allow = true))
        assertFalse("promptId 不属于该任务", gate.resolveConfirmation("task-b", prompt.promptId, allow = true))
        assertFalse("伪造的 promptId", gate.resolveConfirmation("task-a", "cfm-forged", allow = true))
        assertFalse(future.isDone)
        assertTrue(gate.resolveConfirmation("task-a", prompt.promptId, allow = true))
        assertEquals(Decision.ALLOW, future.get(2, TimeUnit.SECONDS))
        assertFalse("单次有效", gate.resolveConfirmation("task-a", prompt.promptId, allow = true))
    }

    @Test
    fun inProcessResumeRequiresTaskId() {
        val f = executor.submit<HandoffResult> {
            gate.activeTaskId = "task-h"
            gate.handoff("请你亲手完成支付", 5_000L)
        }
        val deadline = System.currentTimeMillis() + 2_000L
        while (gate.currentHandoffReason("task-h") == null && System.currentTimeMillis() < deadline) Thread.sleep(5L)
        assertFalse(gate.resolveHandoff(null, ""))
        assertFalse(gate.resolveHandoff("task-other", ""))
        assertTrue(gate.resolveHandoff("task-h", "付好了"))
        assertEquals(HandoffResult.CONTINUE, f.get(2, TimeUnit.SECONDS))
        gate.activeTaskId = ""
    }
}
