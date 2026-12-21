package ai.walnut.app.ui.model

import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.i18n.WalnutStrings
import ai.walnut.app.phone.ConfirmRequest
import ai.walnut.app.phone.Decision
import ai.walnut.app.phone.HandoffResult
import ai.walnut.app.phone.WalnutBubbleGate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** P0-1：气泡卡片的「允许/拒绝」「好了，继续」走进程内 [WalnutBubbleGate]，绝不经 Node/HTTP。 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneConfirmInProcessTest {
    @Test
    fun confirmAndResumeResolveInProcessWithoutHttp() = runTest {
        val apiMethodNames = WalnutApiClient::class.java.declaredMethods.map { it.name }
        assertFalse("confirmPhone" in apiMethodNames)
        assertFalse("resumePhone" in apiMethodNames)

        val gate = WalnutBubbleGate()
        val api = WalnutApiClient(baseUrl = "http://127.0.0.1:1", tokenProvider = { "t" })
        val state = WalnutUiState(
            scope = backgroundScope,
            api = api,
            mainDispatcher = StandardTestDispatcher(testScheduler),
            phoneGate = { gate },
        )
        state.currentStrings = WalnutStrings.ZH_HANS
        val executor = Executors.newSingleThreadExecutor()
        try {
            val f = executor.submit<Decision> {
                gate.confirm(ConfirmRequest(sentence = "将在 微信 执行发送操作", target = "发送", taskId = "t1", timeoutMs = 5_000L))
            }
            var prompt = gate.currentPendingConfirmation("t1")
            val deadline = System.currentTimeMillis() + 2_000L
            while (prompt == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(5L)
                prompt = gate.currentPendingConfirmation("t1")
            }
            // 错的 promptId 不会批准
            state.confirmPhonePrompt("t1", "cfm-wrong", allow = true)
            assertFalse(f.isDone)
            state.confirmPhonePrompt("t1", prompt!!.promptId, allow = true)
            assertEquals(Decision.ALLOW, f.get(2, TimeUnit.SECONDS))

            val h = executor.submit<HandoffResult> {
                gate.activeTaskId = "t1"
                gate.handoff("请亲手完成支付", 5_000L)
            }
            val d2 = System.currentTimeMillis() + 2_000L
            while (gate.currentHandoffReason("t1") == null && System.currentTimeMillis() < d2) Thread.sleep(5L)
            state.resumePhoneHandoff("t1", "好了")
            assertEquals(HandoffResult.CONTINUE, h.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }
}
