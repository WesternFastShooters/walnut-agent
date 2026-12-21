package ai.walnut.app.phone

import ai.walnut.app.phone.core.PhoneSecurityAudit
import ai.walnut.app.phone.core.SessionCircuitBreaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PhoneSecurityAuditTest {
    @Before
    fun setUp() {
        PhoneSecurityAudit.clear()
    }

    @Test
    fun circuitBreakerTripsOnWindowedRefusalsAndWriteBudget() {
        var now = 1_000_000L
        val cb = SessionCircuitBreaker(maxWriteActions = 3, maxConsecutiveRefusals = 2, refusalWindowMs = 60_000L, clock = { now })
        assertNull(cb.checkBeforeWrite())

        cb.recordSafetyRefusal()
        assertNull(cb.checkBeforeWrite())

        // 新语义（P1-3）：放行一次写操作不再清零拒绝计数，拒绝与放行交替也会熔断
        cb.recordWriteAllowed()
        cb.recordSafetyRefusal()
        assertNotNull(cb.checkBeforeWrite())

        // 窗口外的拒绝自动过期
        now += 61_000L
        assertNull(cb.checkBeforeWrite())
        cb.recordSafetyRefusal()
        cb.recordSafetyRefusal()
        assertNotNull(cb.checkBeforeWrite())

        // Handoff continuation resets counters
        cb.resetAfterUserHandoff()
        assertNull(cb.checkBeforeWrite())

        cb.recordWriteAllowed()
        cb.recordWriteAllowed()
        assertNull(cb.checkBeforeWrite())
        cb.recordWriteAllowed()
        assertNotNull(cb.checkBeforeWrite())
    }

    @Test
    fun auditTrailRedactsSecretsAndBoundsRingBuffer() {
        PhoneSecurityAudit.record(
            taskId = "t1",
            tool = "type",
            packageName = "com.chat",
            decision = "CONFIRM_ALLOW",
            category = "send",
            detail = "发送 验证码: 482910 和 密码=Abc12345",
        )
        PhoneSecurityAudit.record(
            taskId = "t2",
            tool = "tap",
            packageName = "com.shop",
            decision = "FORBID_HANDOFF",
            category = "MONEY_ORDER",
            detail = "提交订单",
        )

        val t1Events = PhoneSecurityAudit.recent(taskId = "t1")
        assertEquals(1, t1Events.size)
        val detail = t1Events.single().detail
        assertFalseContains(detail, "482910")
        assertFalseContains(detail, "Abc12345")
        assertTrue(detail.contains("***"))

        // Verify bounded buffer (max 200)
        repeat(250) { idx ->
            PhoneSecurityAudit.record("bulk", "tap", "pkg", "ALLOW", "BENIGN", "step-$idx")
        }
        val all = PhoneSecurityAudit.recent(limit = 200)
        assertEquals(200, all.size)
        assertEquals("step-249", all.last().detail)
    }

    private fun assertFalseContains(haystack: String, needle: String) {
        assertTrue("Expected '$haystack' NOT to contain '$needle'", !haystack.contains(needle))
    }
}
