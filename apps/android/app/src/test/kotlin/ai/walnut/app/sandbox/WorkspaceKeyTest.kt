package ai.walnut.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceKeyTest {
    @Test
    fun parsesTaskAndProjectKeysCleanly() {
        assertEquals(WorkspaceKey.Task("default"), WorkspaceKey.parse(""))
        assertEquals(WorkspaceKey.Task("default"), WorkspaceKey.parse(null))
        assertEquals(WorkspaceKey.Task("task_123-abc"), WorkspaceKey.parse("task_123-abc"))
        assertEquals(WorkspaceKey.Project("proj_1"), WorkspaceKey.parse("p:proj_1"))
        assertEquals("p-proj_1", WorkspaceKey.sanitizeDirName(WorkspaceKey.parse("p:proj_1")))
        assertEquals("task_123-abc", WorkspaceKey.sanitizeDirName(WorkspaceKey.parse("task_123-abc")))
    }

    @Test
    fun traversalAndReservedPrefixKeysNeverCollideOrEscape() {
        for (raw in listOf("../../etc", "a/b", "中文任务", "a\\b", "x y")) {
            val dir = WorkspaceKey.sanitizeDirName(WorkspaceKey.parse(raw))
            assertTrue("Expected hash prefix for $raw, got $dir", dir.startsWith("h-"))
            assertFalse(dir.contains(".."))
            assertFalse(dir.contains("/"))
        }
        assertEquals("t-p-abc", WorkspaceKey.sanitizeDirName(WorkspaceKey.parse("p-abc")))
        assertEquals("t-h-abc", WorkspaceKey.sanitizeDirName(WorkspaceKey.parse("h-abc")))
    }
}
