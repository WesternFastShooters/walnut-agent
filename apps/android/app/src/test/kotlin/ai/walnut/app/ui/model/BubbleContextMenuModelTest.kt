package ai.walnut.app.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleContextMenuModelTest {

    private fun task(id: String, done: Boolean = false) = ActiveTaskItem(
        id = id,
        channelId = "everything",
        title = "任务 $id",
        rawStatus = if (done) "done" else "running",
        statusLabel = if (done) "已完成" else "进行中",
        tone = TaskTone.Amber,
        done = done,
    )

    private fun msg(
        id: Long = 1L,
        phoneTaskId: String? = null,
        fromTaskId: String? = null,
        dispatchedTaskId: String? = null,
    ) = ChatMessage.AiPlain(
        id = id,
        channelId = "everything",
        time = "10:00",
        text = "回复",
        phoneTaskId = phoneTaskId,
        fromTaskId = fromTaskId,
        dispatchedTaskId = dispatchedTaskId,
    )

    @Test
    fun dispatchedTask_exists_showsTaskEntry() {
        val entry = resolveAiPlainTaskMenuEntry(
            message = msg(dispatchedTaskId = "t1"),
            activeTasks = listOf(task("t1")),
            phoneFailed = false,
        )
        assertTrue(entry is AiPlainTaskMenuEntry.DispatchedTask)
        assertEquals("t1", (entry as AiPlainTaskMenuEntry.DispatchedTask).task.id)
    }

    @Test
    fun onlyFromTaskId_hidesTaskEntry() {
        val entry = resolveAiPlainTaskMenuEntry(
            message = msg(fromTaskId = "t1"),
            activeTasks = listOf(task("t1")),
            phoneFailed = false,
        )
        assertEquals(AiPlainTaskMenuEntry.None, entry)
    }

    @Test
    fun onlyPhoneTaskId_hidesTaskEntry() {
        val entry = resolveAiPlainTaskMenuEntry(
            message = msg(phoneTaskId = "t1"),
            activeTasks = listOf(task("t1")),
            phoneFailed = false,
        )
        assertEquals(AiPlainTaskMenuEntry.None, entry)
    }

    @Test
    fun dispatchedTask_missingFromActiveTasks_hidesTaskEntry() {
        val entry = resolveAiPlainTaskMenuEntry(
            message = msg(dispatchedTaskId = "t-missing"),
            activeTasks = listOf(task("t1")),
            phoneFailed = false,
        )
        assertEquals(AiPlainTaskMenuEntry.None, entry)
    }

    @Test
    fun failedPhoneCard_withPhoneTaskId_showsRetry() {
        val entry = resolveAiPlainTaskMenuEntry(
            message = msg(phoneTaskId = "t1"),
            activeTasks = emptyList(),
            phoneFailed = true,
        )
        assertEquals(AiPlainTaskMenuEntry.RetryPhoneTask, entry)
    }
}
