package ai.walnut.app.ui.chat

import ai.walnut.app.i18n.WalnutStrings
import ai.walnut.app.ui.model.ActiveTaskItem
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.model.TaskTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskDecisionDockCardTest {

    @Test
    fun optionBadgeLabel_assignsDynamicLettersAndNumericFallback() {
        assertEquals("A", optionBadgeLabel(0))
        assertEquals("B", optionBadgeLabel(1))
        assertEquals("C", optionBadgeLabel(2))
        assertEquals("F", optionBadgeLabel(5))
        assertEquals("Z", optionBadgeLabel(25))
        assertEquals("27", optionBadgeLabel(26))
    }

    @Test
    fun resolveDecisionAnswer_prefersCustomTextOtherwiseSelectedOption() {
        val options = listOf("方案一：直接发", "方案二：先存草稿", "方案三：明早再发")
        assertEquals("", resolveDecisionAnswer(options, selectedIndex = null, customText = "   "))
        assertEquals("方案二：先存草稿", resolveDecisionAnswer(options, selectedIndex = 1, customText = ""))
        assertEquals("改成后天下午发", resolveDecisionAnswer(options, selectedIndex = 1, customText = "  改成后天下午发  "))
        assertEquals("直接输入", resolveDecisionAnswer(emptyList(), selectedIndex = null, customText = "直接输入"))
        assertEquals("", resolveDecisionAnswer(options, selectedIndex = 99, customText = ""))
    }

    @Test
    fun resolveDecisionQuestionBody_fallsBackFromQuestionToReportToDefault() {
        val base = ActiveTaskItem(
            id = "t1",
            channelId = "everything",
            title = "整理周报",
            rawStatus = "needs_input",
            statusLabel = "等你确认",
            tone = TaskTone.Amber,
            latestReport = "已经汇总完本周进度",
            questionText = "要发给全组还是只发给老板？",
        )
        assertEquals("要发给全组还是只发给老板？", resolveDecisionQuestionBody(base, "默认提示"))
        assertEquals("已经汇总完本周进度", resolveDecisionQuestionBody(base.copy(questionText = "  "), "默认提示"))
        assertEquals("默认提示", resolveDecisionQuestionBody(base.copy(questionText = null, latestReport = ""), "默认提示"))
    }

    @Test
    fun visibleNeedsInputTasks_filtersByStatusAndActiveChannel() {
        val dispatcher = StandardTestDispatcher()
        val state = WalnutUiState(scope = TestScope(dispatcher), mainDispatcher = dispatcher)
        state.activeTasks.addAll(
            listOf(
                ActiveTaskItem("t1", "everything", "买菜", "needs_input", "等你确认", TaskTone.Amber),
                ActiveTaskItem("t2", "work", "订会议室", "needs_input", "等你确认", TaskTone.Amber),
                ActiveTaskItem("t3", "work", "查天气", "running", "进行中", TaskTone.Blue),
                ActiveTaskItem("t4", "home", "续费", "ready", "待查看", TaskTone.Emerald),
            ),
        )

        state.activeChannelId = "everything"
        assertEquals(listOf("t1", "t2"), state.visibleNeedsInputTasks.map { it.id })

        state.activeChannelId = "work"
        assertEquals(listOf("t2"), state.visibleNeedsInputTasks.map { it.id })

        state.activeChannelId = "home"
        assertEquals(emptyList<String>(), state.visibleNeedsInputTasks.map { it.id })
    }

    @Test
    fun decisionStrings_containNoTechnicalJargonAcrossLocales() {
        val forbidden = listOf("worker", "task", "needs_input", "agent")
        val locales = listOf(WalnutStrings.ZH_HANS, WalnutStrings.ZH_HANT, WalnutStrings.EN)
        for (s in locales) {
            val values = listOf(
                s.chatDecisionTitle,
                s.chatDecisionTitleMultiple(2),
                s.chatDecisionCustomPlaceholder,
                s.chatDecisionEmptyOptionsPlaceholder,
                s.chatDecisionConfirm,
                s.chatDecisionSending,
                s.chatDecisionLater,
                s.chatDecisionExpand,
                s.chatDecisionDetail,
                s.chatDecisionFallbackPrompt,
            )
            for (v in values) {
                val lower = v.lowercase()
                for (word in forbidden) {
                    assertFalse("Forbidden jargon '$word' found in '$v'", lower.contains(word))
                }
            }
        }
    }
}
