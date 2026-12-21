package ai.walnut.app.ui.model

/** 长按菜单里与任务相关的入口。 */
sealed interface AiPlainTaskMenuEntry {
    /** 发起任务的气泡：显示「查看任务」，任务未完成时同时显示「停止任务」。 */
    data class DispatchedTask(val task: ActiveTaskItem) : AiPlainTaskMenuEntry

    /** 失败的电话实时卡片：显示「重试」。 */
    data object RetryPhoneTask : AiPlainTaskMenuEntry

    /** 不显示任务相关入口。 */
    data object None : AiPlainTaskMenuEntry
}

/**
 * 计算普通 AI 气泡长按菜单中的任务入口。
 * 只有携带 dispatchedTaskId 且任务仍在 activeTasks 中的气泡才算任务发起气泡。
 * phoneTaskId 只用于失败电话卡片的重试，fromTaskId 不再触发任何任务入口。
 */
fun resolveAiPlainTaskMenuEntry(
    message: ChatMessage.AiPlain,
    activeTasks: List<ActiveTaskItem>,
    phoneFailed: Boolean,
): AiPlainTaskMenuEntry {
    val dispatchedTask = message.dispatchedTaskId?.let { id ->
        activeTasks.firstOrNull { it.id == id }
    }
    if (dispatchedTask != null) return AiPlainTaskMenuEntry.DispatchedTask(dispatchedTask)
    if (phoneFailed && message.phoneTaskId != null) return AiPlainTaskMenuEntry.RetryPhoneTask
    return AiPlainTaskMenuEntry.None
}
