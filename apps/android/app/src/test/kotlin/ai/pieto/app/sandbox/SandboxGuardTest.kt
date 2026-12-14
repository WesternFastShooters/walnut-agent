package ai.pieto.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SandboxGuardTest {
    @Test
    fun warnsAt3AndStopsAt5IdenticalFailures() {
        val guard = SandboxGuard(budgetMs = 60_000L)
        assertNull(guard.recordResult("python3 bad.py", ok = false, durationMs = 100))
        assertNull(guard.recordResult("python3 bad.py", ok = false, durationMs = 100))
        val warn = guard.recordResult("python3 bad.py", ok = false, durationMs = 100)
        assertNotNull(warn)
        assertEquals(GuardSeverity.Warn, warn!!.severity)
        assertEquals(3, warn.repeatCount)
        assertNull(guard.stop)

        val warn4 = guard.recordResult("python3 bad.py", ok = false, durationMs = 100)
        assertEquals(GuardSeverity.Warn, warn4!!.severity)

        val stop5 = guard.recordResult("python3 bad.py", ok = false, durationMs = 100)
        assertNotNull(stop5)
        assertEquals(GuardSeverity.Stop, stop5!!.severity)
        assertEquals(5, stop5.repeatCount)
        assertEquals(stop5, guard.stop)
    }

    @Test
    fun successResetsRepeatCounterAndTracksBudget() {
        val guard = SandboxGuard(budgetMs = 10_000L)
        assertNull(guard.recordResult("cmd1", ok = false, durationMs = 4_000L))
        assertNull(guard.recordResult("cmd1", ok = false, durationMs = 4_000L))
        assertNull(guard.recordResult("cmd2", ok = true, durationMs = 1_000L))
        assertEquals(9_000L, guard.usedMs())
        assertEquals(1_000L, guard.capTimeoutMs(30_000L))
        assertNull(guard.exhausted())

        guard.recordResult("cmd3", ok = true, durationMs = 2_000L)
        val exhausted = guard.exhausted()
        assertNotNull(exhausted)
        assertEquals("sandbox_budget_exhausted", exhausted!!.getString("error"))
    }
}
