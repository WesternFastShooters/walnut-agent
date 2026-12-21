package ai.walnut.app.ui.chat

import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.components.WalnutTextField
import ai.walnut.app.ui.model.ActiveTaskItem
import ai.walnut.app.ui.theme.LocalWalnutColors
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun optionBadgeLabel(index: Int): String =
    if (index in 0..25) ('A' + index).toString() else "${index + 1}"

internal fun resolveDecisionAnswer(
    options: List<String>,
    selectedIndex: Int?,
    customText: String,
): String {
    val trimmedCustom = customText.trim()
    if (trimmedCustom.isNotEmpty()) return trimmedCustom
    return selectedIndex?.let { options.getOrNull(it) }?.trim().orEmpty()
}

internal fun resolveDecisionQuestionBody(
    task: ActiveTaskItem,
    fallback: String,
): String {
    val q = task.questionText?.trim().orEmpty()
    if (q.isNotEmpty()) return q
    val report = task.latestReport.trim()
    if (report.isNotEmpty()) return report
    return fallback
}

/**
 * Main-chat composer dock card for pending decisions (`needs_input`).
 *
 * Inspired by dsh-go's `QuestionCard` + `ChatCard(tone = ask)` anatomy:
 * - Subtle accent hairline border on card surface (light/dark theme aware)
 * - Full-width vertical option rows with A/B/C badges & clear selected state
 * - Inline custom answer input that clears option selection when typed
 * - Explicit Confirm & Send button with disabled & in-flight guards
 * - Multi-item pager + non-blocking collapse ("Later") pill
 */
@Composable
fun TaskDecisionDockCard(
    tasks: List<ActiveTaskItem>,
    onSubmit: (taskId: String, answer: String, onSuccess: () -> Unit, onFailure: () -> Unit) -> Unit,
    onOpenDetail: (ActiveTaskItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tasks.isEmpty()) return

    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current

    var activeTaskId by remember { mutableStateOf(tasks.first().id) }
    var collapsed by remember { mutableStateOf(false) }
    var seenTaskIds by remember { mutableStateOf(tasks.map { it.id }.toSet()) }
    val selectedOptionByTask = remember { mutableStateMapOf<String, Int?>() }
    val customTextByTask = remember { mutableStateMapOf<String, String>() }
    var submittingTaskId by remember { mutableStateOf<String?>(null) }

    val taskIds = tasks.map { it.id }
    LaunchedEffect(taskIds) {
        val currentIdSet = taskIds.toSet()
        // Auto-expand when a brand-new decision arrives while collapsed.
        if (currentIdSet.any { it !in seenTaskIds }) {
            collapsed = false
        }
        seenTaskIds = currentIdSet

        if (activeTaskId !in currentIdSet) {
            activeTaskId = tasks.first().id
        }
        // Clean up drafts for resolved tasks.
        selectedOptionByTask.keys.toList().forEach { id ->
            if (id !in currentIdSet) selectedOptionByTask.remove(id)
        }
        customTextByTask.keys.toList().forEach { id ->
            if (id !in currentIdSet) customTextByTask.remove(id)
        }
        if (submittingTaskId != null && submittingTaskId !in currentIdSet) {
            submittingTaskId = null
        }
    }

    val activeIndex = tasks.indexOfFirst { it.id == activeTaskId }.coerceAtLeast(0)
    val currentTask = tasks[activeIndex]
    val taskId = currentTask.id
    val selectedIndex = selectedOptionByTask[taskId]
    val customText = customTextByTask[taskId].orEmpty()
    val isSubmitting = submittingTaskId == taskId
    val finalAnswer = resolveDecisionAnswer(
        options = currentTask.questionOptions,
        selectedIndex = selectedIndex,
        customText = customText,
    )
    val canSubmit = finalAnswer.isNotBlank() && !isSubmitting

    fun triggerSubmit() {
        if (!canSubmit) return
        val answerToSend = finalAnswer
        val targetId = taskId
        submittingTaskId = targetId
        onSubmit(
            targetId,
            answerToSend,
            {
                selectedOptionByTask.remove(targetId)
                customTextByTask.remove(targetId)
                if (submittingTaskId == targetId) {
                    submittingTaskId = null
                }
            },
            {
                if (submittingTaskId == targetId) {
                    submittingTaskId = null
                }
            },
        )
    }

    val borderAccent = c.accent.primary.copy(alpha = if (c.isDark) 0.48f else 0.42f)

    if (collapsed) {
        val collapsedLabel = if (tasks.size > 1) {
            s.chatDecisionTitleMultiple(tasks.size)
        } else if (currentTask.title.isNotBlank()) {
            "${s.chatDecisionTitle} · ${currentTask.title}"
        } else {
            s.chatDecisionTitle
        }
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(c.surfaceCard)
                .border(1.dp, borderAccent, RoundedCornerShape(14.dp))
                .clickable { collapsed = false }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(c.accent.primary),
                )
                Text(
                    text = collapsedLabel,
                    color = c.textPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = s.chatDecisionExpand,
                color = c.accent.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 10.dp),
            )
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.surfaceCard)
            .border(1.1.dp, borderAccent, RoundedCornerShape(18.dp))
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // Header row: status dot + title + optional pager + collapse ("Later")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onOpenDetail(currentTask) }
                    .padding(vertical = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(c.accent.primary),
                )
                Text(
                    text = s.chatDecisionTitle,
                    color = c.accent.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                if (currentTask.title.isNotBlank()) {
                    Text(
                        text = "· ${currentTask.title}",
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(start = 6.dp),
            ) {
                if (tasks.size > 1) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(c.surfaceInner)
                            .border(0.8.dp, c.hairlineStrong, RoundedCornerShape(8.dp))
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .clickable(enabled = !isSubmitting) {
                                    val prev = (activeIndex - 1 + tasks.size) % tasks.size
                                    activeTaskId = tasks[prev].id
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.ChevronLeft, tint = c.textSecondary, size = 12.dp)
                        }
                        Text(
                            text = "${activeIndex + 1}/${tasks.size}",
                            color = c.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .clickable(enabled = !isSubmitting) {
                                    val next = (activeIndex + 1) % tasks.size
                                    activeTaskId = tasks[next].id
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.ChevronRight, tint = c.textSecondary, size = 12.dp)
                        }
                    }
                }
                Text(
                    text = s.chatDecisionLater,
                    color = c.textMuted,
                    fontSize = 11.5.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { collapsed = true }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }

        // Question text
        val questionBody = resolveDecisionQuestionBody(currentTask, s.chatDecisionFallbackPrompt)
        Text(
            text = questionBody,
            color = c.textPrimary,
            fontSize = 13.5.sp,
            lineHeight = 19.5.sp,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpenDetail(currentTask) },
        )

        // Vertical selectable options list (A / B / C ...)
        if (currentTask.questionOptions.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                currentTask.questionOptions.forEachIndexed { idx, opt ->
                    DecisionOptionRow(
                        badge = optionBadgeLabel(idx),
                        label = opt,
                        selected = selectedIndex == idx,
                        enabled = !isSubmitting,
                        onClick = {
                            if (selectedIndex == idx) {
                                selectedOptionByTask[taskId] = null
                            } else {
                                selectedOptionByTask[taskId] = idx
                                customTextByTask[taskId] = ""
                            }
                        },
                    )
                }
            }
        }

        // Inline custom input (typing overrides/clears option selection)
        val customBorderColor by animateColorAsState(
            targetValue = if (customText.isNotBlank()) c.accent.primary.copy(alpha = 0.65f) else c.hairlineStrong,
            animationSpec = tween(160),
            label = "decision_input_border",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.surfaceInner)
                .border(1.dp, customBorderColor, RoundedCornerShape(12.dp))
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WalnutTextField(
                value = customText,
                onValueChange = { next ->
                    if (!isSubmitting) {
                        customTextByTask[taskId] = next
                        if (next.isNotBlank()) {
                            selectedOptionByTask[taskId] = null
                        }
                    }
                },
                placeholder = if (currentTask.questionOptions.isEmpty()) {
                    s.chatDecisionEmptyOptionsPlaceholder
                } else {
                    s.chatDecisionCustomPlaceholder
                },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { triggerSubmit() }),
                modifier = Modifier.weight(1f),
            )
            if (customText.isNotEmpty() && !isSubmitting) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable { customTextByTask[taskId] = "" },
                    contentAlignment = Alignment.Center,
                ) {
                    WalnutIcon(IconKind.Close, tint = c.textMuted, size = 12.dp)
                }
            }
        }

        // Confirm & Send button
        val buttonBg by animateColorAsState(
            targetValue = if (canSubmit) c.accent.primary else c.surfaceElevated,
            animationSpec = tween(160),
            label = "decision_submit_bg",
        )
        val buttonFg by animateColorAsState(
            targetValue = if (canSubmit) Color.White else c.textMuted,
            animationSpec = tween(160),
            label = "decision_submit_fg",
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .alpha(if (isSubmitting) 0.72f else 1f)
                .background(buttonBg)
                .clickable(enabled = canSubmit) { triggerSubmit() }
                .padding(vertical = 9.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (isSubmitting) s.chatDecisionSending else s.chatDecisionConfirm,
                color = buttonFg,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun DecisionOptionRow(
    badge: String,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val bgColor by animateColorAsState(
        targetValue = if (selected) {
            c.accent.primary.copy(alpha = if (c.isDark) 0.18f else 0.12f)
        } else {
            c.surfaceInner
        },
        animationSpec = tween(150),
        label = "option_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            c.accent.primary.copy(alpha = 0.75f)
        } else {
            c.hairlineStrong
        },
        animationSpec = tween(150),
        label = "option_border",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .alpha(if (enabled) 1f else 0.6f)
            .background(bgColor)
            .border(if (selected) 1.2.dp else 0.9.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) c.accent.primary else c.surfaceElevated),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                WalnutIcon(
                    kind = IconKind.Check,
                    tint = Color.White,
                    size = 11.dp,
                    strokeWidth = 2.2.dp,
                )
            } else {
                Text(
                    text = badge,
                    color = c.textSecondary,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Text(
            text = label,
            color = c.textPrimary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
    }
}
