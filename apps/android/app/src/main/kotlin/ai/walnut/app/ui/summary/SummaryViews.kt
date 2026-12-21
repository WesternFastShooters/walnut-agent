package ai.walnut.app.ui.summary

import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.i18n.WalnutStrings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState

import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.components.WalnutTextField
import ai.walnut.app.ui.model.LivingSummaryItem
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.model.SummarySaveState
import ai.walnut.app.ui.model.SummaryViewMode
import ai.walnut.app.ui.theme.LocalWalnutColors
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.YearMonth

enum class MdBlockType {
    Heading2,
    Callout,
    Bullet,
    Todo,
    Paragraph,
}

data class MdBlock(
    val id: Long,
    val type: MdBlockType,
    val text: String,
    val checked: Boolean = false,
)

fun parseMarkdownBlocks(markdown: String): List<MdBlock> {
    var nextId = 1L
    val out = mutableListOf<MdBlock>()
    for (raw in markdown.lines()) {
        val line = raw.trimEnd()
        if (line.isBlank()) continue
        when {
            line.startsWith("## ") -> out.add(MdBlock(nextId++, MdBlockType.Heading2, line.removePrefix("## ")))
            line.startsWith("# ") -> out.add(MdBlock(nextId++, MdBlockType.Heading2, line.removePrefix("# ")))
            line.startsWith("> ") -> out.add(MdBlock(nextId++, MdBlockType.Callout, line.removePrefix("> ")))
            line.startsWith("- [x] ") || line.startsWith("- [X] ") ->
                out.add(MdBlock(nextId++, MdBlockType.Todo, line.drop(6), checked = true))
            line.startsWith("- [ ] ") ->
                out.add(MdBlock(nextId++, MdBlockType.Todo, line.drop(6), checked = false))
            line.startsWith("- ") -> out.add(MdBlock(nextId++, MdBlockType.Bullet, line.removePrefix("- ")))
            line.startsWith("* ") -> out.add(MdBlock(nextId++, MdBlockType.Bullet, line.removePrefix("* ")))
            else -> out.add(MdBlock(nextId++, MdBlockType.Paragraph, line))
        }
    }
    if (out.isEmpty()) {
        out.add(MdBlock(nextId, MdBlockType.Paragraph, ""))
    }
    return out
}

fun serializeMarkdownBlocks(blocks: List<MdBlock>): String =
    blocks.mapNotNull { b ->
        val t = b.text.trimEnd()
        when (b.type) {
            MdBlockType.Heading2 -> if (t.isEmpty()) null else "## $t"
            MdBlockType.Callout -> if (t.isEmpty()) null else "> $t"
            MdBlockType.Bullet -> if (t.isEmpty()) null else "- $t"
            MdBlockType.Todo -> if (t.isEmpty()) null else "- [${if (b.checked) "x" else " "}] $t"
            MdBlockType.Paragraph -> if (t.isEmpty()) null else t
        }
    }.joinToString("\n")

fun previewFromMarkdown(
    markdown: String,
    strings: WalnutStrings = WalnutStrings.ZH_HANS,
): String {
    val lines = parseMarkdownBlocks(markdown)
        .mapNotNull { b ->
            val t = b.text.trim()
            if (t.isEmpty()) return@mapNotNull null
            when (b.type) {
                MdBlockType.Todo -> "${if (b.checked) "☑" else "☐"} $t"
                MdBlockType.Bullet -> "• $t"
                else -> t
            }
        }
        .take(4)
    return if (lines.isEmpty()) strings.summaryBlankHint else lines.joinToString("\n")
}

@Composable
fun SummaryBoardView(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val visible = state.visibleSummaries

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = state.summaryViewMode,
            transitionSpec = { fadeIn(tween(170)) togetherWith fadeOut(tween(130)) },
            label = "summary_view_mode",
            modifier = Modifier.fillMaxSize(),
        ) { mode ->
            when (mode) {
                SummaryViewMode.Grid -> SummaryGridBody(state = state, visible = visible)
                SummaryViewMode.Calendar -> SummaryCalendarBody(state = state, visible = visible)
            }
        }

        // Floating '+' FAB (matches steel-blue Walnut accent)
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 20.dp, bottom = 22.dp)
                .size(50.dp)
                .clip(CircleShape)
                .background(c.accent.primary)
                .clickable { state.createBlankSummary() },
            contentAlignment = Alignment.Center,
        ) {
            WalnutIcon(IconKind.Plus, tint = Color.White, size = 22.dp, strokeWidth = 2.2.dp)
        }
    }
}

@Composable
private fun SummaryGridBody(
    state: WalnutUiState,
    visible: List<LivingSummaryItem>,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val pinned = visible.filter { it.pinned }
    val others = visible.filter { !it.pinned }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 110.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.currentChannel.isRoot) {
            item(key = "scope_banner") {
                ScopeChip(channelName = state.currentChannel.name, dotColor = state.currentChannel.iconTint)
            }
        }

        if (pinned.isNotEmpty()) {
            item(key = "hdr_pinned") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeading(title = s.summaryPinned, count = pinned.size)
                    SummaryViewModePill(
                        mode = state.summaryViewMode,
                        onSelect = { state.summaryViewMode = it },
                    )
                }
            }
            val pinnedRows = pinned.chunked(2)
            itemsIndexed(pinnedRows, key = { idx, _ -> "pin_row_$idx" }) { _, pair ->
                SummaryGridRow(
                    pair = pair,
                    channelNameOf = { state.channelNameOf(it) },
                    onOpen = { state.openSummary(it) },
                )
            }
        }

        if (others.isNotEmpty()) {
            item(key = "hdr_all") {
                if (pinned.isNotEmpty()) Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeading(title = s.summaryAll, count = others.size)
                    if (pinned.isEmpty()) {
                        SummaryViewModePill(
                            mode = state.summaryViewMode,
                            onSelect = { state.summaryViewMode = it },
                        )
                    }
                }
            }
            val otherRows = others.chunked(2)
            itemsIndexed(otherRows, key = { idx, _ -> "all_row_$idx" }) { _, pair ->
                SummaryGridRow(
                    pair = pair,
                    channelNameOf = { state.channelNameOf(it) },
                    onOpen = { state.openSummary(it) },
                )
            }
        }

        if (visible.isEmpty()) {
            item(key = "empty_hdr") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeading(title = s.summaryAll, count = 0)
                    SummaryViewModePill(
                        mode = state.summaryViewMode,
                        onSelect = { state.summaryViewMode = it },
                    )
                }
            }
            item(key = "empty_summaries") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(s.summaryEmptyChannel, color = c.textMuted, fontSize = 13.sp)
                }
            }
        }
    }
}

/**
 * 构建指定年月的日历格子（周一排第 0 列，前后以 null 补齐整周）。
 */
internal fun buildCalendarMonthCells(month: YearMonth): List<LocalDate?> {
    val leadingBlanks = month.atDay(1).dayOfWeek.value - 1
    val totalDays = month.lengthOfMonth()
    return buildList {
        repeat(leadingBlanks) { add(null) }
        for (d in 1..totalDays) add(month.atDay(d))
        while (size % 7 != 0) add(null)
    }
}

/**
 * 榴莲日记风格日历视图：上方彩色暗黑月历格子（有摘要的日期带柔和底色与篇数），下方展示所选日期的摘要卡片。
 */
@Composable
private fun SummaryCalendarBody(
    state: WalnutUiState,
    visible: List<LivingSummaryItem>,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val today = LocalDate.now()
    val todayMonth = YearMonth.from(today)
    val displayedMonth = state.displayedCalendarMonth
    val selectedDate = state.selectedCalendarDate
    val byDate = remember(visible) { visible.groupBy { it.date } }
    val monthCount = remember(visible, displayedMonth) {
        visible.count { YearMonth.from(it.date) == displayedMonth }
    }
    val daySummaries = byDate[selectedDate].orEmpty()
    val weeks = remember(displayedMonth) { buildCalendarMonthCells(displayedMonth).chunked(7) }
    val showTodayJump = displayedMonth != todayMonth || selectedDate != today
    val dayTints = if (c.isDark) {
        listOf(
            Color(0xFF283E56),
            Color(0xFF254437),
            Color(0xFF473342),
            Color(0xFF493927),
        )
    } else {
        listOf(
            Color(0xFFDCEBFF),
            Color(0xFFD7F3E6),
            Color(0xFFF3DFEC),
            Color(0xFFF9EAD6),
        )
    }
    val chevronTint = if (c.isDark) Color(0xFFB5BDCB) else c.textSecondary
    val todayJumpBg = if (c.isDark) Color(0xFF1A1E26) else c.surfaceCard
    val todayJumpBorder = if (c.isDark) Color(0xFF2B3240) else c.hairlineStrong
    val accentFg = if (c.isDark) c.accent.light else c.accent.primary
    val calCardBg = if (c.isDark) Color(0xFF121418) else c.surfaceCard
    val calCardBorder = if (c.isDark) Color(0xFF21242C) else c.hairlineStrong
    val emptyTileBg = if (c.isDark) Color(0xFF191B20) else c.surfaceInner
    val todayTileBorder = if (c.isDark) Color(0xFF3A4556) else c.hairlineStrong
    val activeDayText = if (c.isDark) Color(0xFFF1F3F7) else c.textPrimary
    val mutedDayText = if (c.isDark) Color(0xFF7B818E) else c.textMuted
    val dayCountText = if (c.isDark) Color(0xFFD5E3F3) else c.textSecondary
    val emptyCardBg = if (c.isDark) Color(0xFF14161A) else c.surfaceCard
    val emptyCardBorder = if (c.isDark) Color(0xFF23262F) else c.hairlineStrong

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 110.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.currentChannel.isRoot) {
            item(key = "cal_scope") {
                ScopeChip(channelName = state.currentChannel.name, dotColor = state.currentChannel.iconTint)
            }
        }

        // First Header Row (same vertical anchor as Grid mode so toggle never jumps!)
        item(key = "cal_top_row") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .clickable { state.displayedCalendarMonth = displayedMonth.minusMonths(1) },
                        contentAlignment = Alignment.Center,
                    ) {
                        WalnutIcon(
                            kind = IconKind.ChevronLeft,
                            tint = chevronTint,
                            size = 14.dp,
                            strokeWidth = 1.9.dp,
                        )
                    }
                    Text(
                        text = s.summaryCalendarMonth(displayedMonth.year, displayedMonth.monthValue),
                        color = c.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .clickable { state.displayedCalendarMonth = displayedMonth.plusMonths(1) },
                        contentAlignment = Alignment.Center,
                    ) {
                        WalnutIcon(
                            kind = IconKind.ChevronRight,
                            tint = chevronTint,
                            size = 14.dp,
                            strokeWidth = 1.9.dp,
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = s.summaryCountBadge(monthCount),
                        color = c.textMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                    if (showTodayJump) {
                        Spacer(Modifier.width(2.dp))
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(todayJumpBg)
                                .border(1.dp, todayJumpBorder, CircleShape)
                                .clickable {
                                    state.displayedCalendarMonth = todayMonth
                                    state.selectedCalendarDate = today
                                }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = s.summaryCalendarToday,
                                color = accentFg,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
                SummaryViewModePill(
                    mode = state.summaryViewMode,
                    onSelect = { state.summaryViewMode = it },
                )
            }
        }

        // Top Calendar Card
        item(key = "calendar_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(calCardBg)
                    .border(1.dp, calCardBorder, RoundedCornerShape(22.dp))
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {

                // Weekday headers
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    s.summaryWeekdays.forEach { w ->
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(w, color = c.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                        }
                    }
                }

                // Calendar Day Grid (Durian Diary tile aesthetic)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    weeks.forEach { week ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            week.forEach { cellDate ->
                                if (cellDate == null) {
                                    Spacer(modifier = Modifier.weight(1f).height(48.dp))
                                } else {
                                    val day = cellDate.dayOfMonth
                                    val count = byDate[cellDate]?.size ?: 0
                                    val isSelected = cellDate == selectedDate
                                    val isToday = cellDate == today
                                    val tileBg = when {
                                        count > 0 -> dayTints[day % dayTints.size]
                                        else -> emptyTileBg
                                    }
                                    val tileBorder = when {
                                        isSelected -> accentFg
                                        isToday -> todayTileBorder
                                        else -> Color.Transparent
                                    }
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(tileBg)
                                            .border(
                                                width = if (isSelected) 1.5.dp else 1.dp,
                                                color = tileBorder,
                                                shape = RoundedCornerShape(10.dp),
                                            )
                                            .clickable { state.selectedCalendarDate = cellDate }
                                            .padding(horizontal = 4.dp, vertical = 5.dp),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Text(
                                            text = day.toString(),
                                            style = TextStyle(
                                                color = if (isSelected || count > 0) activeDayText else mutedDayText,
                                                fontSize = 12.sp,
                                                lineHeight = 14.sp,
                                                fontWeight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Normal,
                                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                                            ),
                                        )
                                        if (count > 0) {
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                text = s.summaryDayCountShort(count),
                                                style = TextStyle(
                                                    color = dayCountText,
                                                    fontSize = 9.5.sp,
                                                    lineHeight = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Selected Day Section Header
        item(key = "cal_day_header") {
            val selectedLabel = if (selectedDate.year != today.year) {
                "${selectedDate.year} · ${s.summaryMonthDay(selectedDate.monthValue, selectedDate.dayOfMonth)}"
            } else {
                s.summaryMonthDay(selectedDate.monthValue, selectedDate.dayOfMonth)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentFg),
                )
                Text(
                    text = selectedLabel,
                    color = c.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (daySummaries.isEmpty()) s.summaryNoRecords else s.summaryDayCountLabel(daySummaries.size),
                    color = c.textMuted,
                    fontSize = 12.sp,
                )
            }
        }

        if (daySummaries.isEmpty()) {
            item(key = "cal_day_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(emptyCardBg)
                        .border(1.dp, emptyCardBorder, RoundedCornerShape(18.dp))
                        .padding(horizontal = 16.dp, vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(s.summaryEmptyDayHint, color = c.textMuted, fontSize = 12.5.sp)
                }
            }
        } else {
            items(daySummaries, key = { "cal_${it.id}" }) { item ->
                SummaryCalendarListCard(
                    item = item,
                    channelName = state.channelNameOf(item.channelId),
                    onClick = { state.openSummary(item) },
                )
            }
        }
    }
}

@Composable
private fun ScopeChip(channelName: String, dotColor: Color) {
    val c = LocalWalnutColors.current
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (c.isDark) Color(0xFF16181D) else c.surfaceCard)
            .border(1.dp, if (c.isDark) Color(0xFF252830) else c.hairlineStrong, CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Text(
            LocalWalnutStrings.current.summaryChannelFilterHint(channelName),
            color = if (c.isDark) Color(0xFFB5BDCB) else c.textSecondary,
            fontSize = 11.5.sp,
        )
    }
}

@Composable
private fun SummaryCalendarListCard(
    item: LivingSummaryItem,
    channelName: String,
    onClick: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val shape = RoundedCornerShape(18.dp)
    val preview = remember(item.markdown, s) { previewFromMarkdown(item.markdown, s) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (c.isDark) Color(0xFF14161A) else c.surfaceCard)
            .border(1.dp, if (c.isDark) Color(0xFF23262F) else c.hairlineStrong, shape)
            .clickable { onClick() }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.title.ifBlank { s.summaryUntitled },
                color = c.textPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (item.pinned) {
                WalnutIcon(IconKind.Pin, tint = c.emerald, size = 14.dp)
            }
        }
        Text(
            text = preview,
            color = c.textSecondary,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(channelName, color = c.textMuted, fontSize = 11.sp)
            Text(item.updatedLabel, color = c.textMuted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun SummaryViewModePill(
    mode: SummaryViewMode,
    onSelect: (SummaryViewMode) -> Unit,
) {
    val c = LocalWalnutColors.current
    val pillBg = if (c.isDark) Color(0xFF14161A) else c.surfaceCard
    val pillBorder = if (c.isDark) Color(0xFF23262F) else c.hairlineStrong
    val activeBg = if (c.isDark) Color(0xFF272B33) else c.surfaceElevated
    val activeTint = c.textPrimary
    val inactiveTint = if (c.isDark) Color(0xFF7B818E) else c.textMuted
    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(pillBg)
            .border(1.dp, pillBorder, CircleShape)
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            modifier = Modifier
                .width(30.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(if (mode == SummaryViewMode.Grid) activeBg else Color.Transparent)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onSelect(SummaryViewMode.Grid) },
            contentAlignment = Alignment.Center,
        ) {
            WalnutIcon(
                kind = IconKind.Grid,
                tint = if (mode == SummaryViewMode.Grid) activeTint else inactiveTint,
                size = 13.dp,
                strokeWidth = 1.8.dp,
            )
        }
        Box(
            modifier = Modifier
                .width(30.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(if (mode == SummaryViewMode.Calendar) activeBg else Color.Transparent)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onSelect(SummaryViewMode.Calendar) },
            contentAlignment = Alignment.Center,
        ) {
            WalnutIcon(
                kind = IconKind.Calendar,
                tint = if (mode == SummaryViewMode.Calendar) activeTint else inactiveTint,
                size = 13.dp,
                strokeWidth = 1.8.dp,
            )
        }
    }
}

@Composable
private fun SectionHeading(title: String, count: Int) {
    val c = LocalWalnutColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
    ) {
        Text(title, color = c.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Text("$count", color = c.textMuted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun SummaryGridRow(
    pair: List<LivingSummaryItem>,
    channelNameOf: (String) -> String,
    onOpen: (LivingSummaryItem) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SummaryGridCard(
            item = pair[0],
            channelName = channelNameOf(pair[0].channelId),
            onClick = { onOpen(pair[0]) },
            modifier = Modifier.weight(1f),
        )
        if (pair.size > 1) {
            SummaryGridCard(
                item = pair[1],
                channelName = channelNameOf(pair[1].channelId),
                onClick = { onOpen(pair[1]) },
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun SummaryGridCard(
    item: LivingSummaryItem,
    channelName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val shape = RoundedCornerShape(18.dp)
    val shortTime = item.updatedLabel.substringBefore("·").trim()
    val preview = remember(item.markdown, s) { previewFromMarkdown(item.markdown, s) }

    Column(
        modifier = modifier
            .height(158.dp)
            .clip(shape)
            .background(if (c.isDark) Color(0xFF14161A) else c.surfaceCard)
            .border(1.dp, if (c.isDark) Color(0xFF23262F) else c.hairlineStrong, shape)
            .clickable { onClick() }
            .padding(13.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = item.title.ifBlank { s.summaryUntitled },
                    color = c.textPrimary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (item.pinned) {
                    Spacer(Modifier.width(6.dp))
                    WalnutIcon(IconKind.Pin, tint = c.emerald, size = 14.dp, strokeWidth = 1.9.dp)
                }
            }

            Text(
                text = preview,
                color = c.textSecondary,
                fontSize = 11.5.sp,
                lineHeight = 16.5.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.8.dp)
                    .background(if (c.isDark) Color(0xFF1E2128) else c.hairline),
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = channelName,
                    color = c.textMuted,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = shortTime,
                    color = c.textMuted,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 方案 1：纯 Jetpack Compose 轻量 Markdown 块级编辑器（类 Notion 沉浸式读写）。
 * 底层直接存储标准 Markdown 字符串，打开时拆成 5 种轻量原生块渲染，实时自动保存。
 */
@Composable
fun SummaryEditorOverlay(
    item: LivingSummaryItem,
    channelName: String,
    saveState: SummarySaveState = SummarySaveState.Saved,
    rollbackSeq: Int = 0,
    skipDeleteConfirm: Boolean = false,
    onSkipDeleteConfirm: () -> Unit = {},
    onSave: (title: String, markdown: String) -> Unit,
    onPinToggle: () -> Unit,
    onQuote: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    var titleText by remember(item.id) { mutableStateOf(item.title) }
    val blocks = remember(item.id) {
        mutableStateListOf<MdBlock>().apply { addAll(parseMarkdownBlocks(item.markdown)) }
    }
    var nextBlockId by remember(item.id) { mutableLongStateOf((blocks.maxOfOrNull { it.id } ?: 1L) + 1L) }
    var hasLocalEdits by remember(item.id) { mutableStateOf(false) }
    var showDeleteConfirm by remember(item.id) { mutableStateOf(false) }
    var dontAskAgainChecked by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(rollbackSeq) {
        if (rollbackSeq > 0) {
            titleText = item.title
            blocks.clear()
            blocks.addAll(parseMarkdownBlocks(item.markdown))
            nextBlockId = (blocks.maxOfOrNull { it.id } ?: 1L) + 1L
            hasLocalEdits = false
        }
    }

    fun flushSave() {
        hasLocalEdits = true
        onSave(titleText, serializeMarkdownBlocks(blocks))
    }

    fun flushIfDirty() {
        if (hasLocalEdits) {
            onSave(titleText, serializeMarkdownBlocks(blocks))
            hasLocalEdits = false
        }
    }

    val editorBg = if (c.isDark) Color(0xFF0B0C0E) else c.background
    val editorDivider = if (c.isDark) Color(0xFF1A1C21) else c.hairline
    val backTint = if (c.isDark) Color(0xFFC8CDD7) else c.textSecondary
    val pinBg = if (c.isDark) Color(0xFF17191E) else c.surfaceCard
    val pinBorder = if (c.isDark) Color(0xFF242730) else c.hairlineStrong
    val quoteBg = if (c.isDark) Color(0xFF1F2733) else c.accent.primary.copy(alpha = 0.12f)
    val quoteBorder = if (c.isDark) Color(0xFF2F3E52) else c.accent.primary.copy(alpha = 0.35f)
    val quoteTint = if (c.isDark) Color(0xFFA8C8EC) else c.accent.primary
    val metaChipBg = if (c.isDark) Color(0xFF181B21) else c.surfaceElevated
    val metaChipText = if (c.isDark) Color(0xFF9EB0C7) else c.textSecondary
    val toolbarBg = if (c.isDark) Color(0xFF101216) else c.surfaceCard

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(editorBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .statusBarsPadding()
            .imePadding(),
    ) {
        // Editor Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        flushIfDirty()
                        onDismiss()
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                WalnutIcon(IconKind.ChevronLeft, tint = backTint, size = 16.dp)
                Text(s.back, color = backTint, fontSize = 14.sp)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val statusLabel = when (saveState) {
                    SummarySaveState.Saving -> s.summarySaving
                    SummarySaveState.Saved -> s.summaryAutoSaved
                    SummarySaveState.Failed -> s.summarySaveFailed
                }
                val statusColor = if (saveState == SummarySaveState.Failed) c.amber else c.textMuted
                Text(statusLabel, color = statusColor, fontSize = 11.sp, maxLines = 1)

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(pinBg)
                        .border(
                            1.dp,
                            if (item.pinned) c.emerald.copy(alpha = 0.5f) else pinBorder,
                            CircleShape,
                        )
                        .clickable { onPinToggle() },
                    contentAlignment = Alignment.Center,
                ) {
                    WalnutIcon(
                        kind = IconKind.Pin,
                        tint = if (item.pinned) c.emerald else c.textSecondary,
                        size = 15.dp,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(quoteBg)
                        .border(1.dp, quoteBorder, CircleShape)
                        .clickable {
                            flushIfDirty()
                            onQuote()
                        }
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                ) {
                    WalnutIcon(IconKind.Reply, tint = quoteTint, size = 13.dp)
                    Text(s.quote, color = quoteTint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.8.dp)
                .background(editorDivider),
        )

        // Document Canvas
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Borderless Notion Title
            item(key = "ed_title") {
                WalnutTextField(
                    value = titleText,
                    onValueChange = {
                        titleText = it
                        flushSave()
                    },
                    placeholder = s.summaryUntitled,
                    fontSize = 22.sp,
                    lineHeight = 29.sp,
                    textColor = c.textPrimary,
                    fontWeight = FontWeight.Bold,
                    placeholderColor = c.textPlaceholder,
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Metadata Strip
            item(key = "ed_meta") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(metaChipBg)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(channelName, color = metaChipText, fontSize = 11.sp)
                        }
                        Text(item.updatedLabel, color = c.textMuted, fontSize = 11.sp)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.8.dp)
                            .background(editorDivider),
                    )
                }
            }

            // Markdown Blocks
            itemsIndexed(blocks, key = { _, b -> b.id }) { idx, block ->
                MarkdownBlockRow(
                    block = block,
                    onTextChange = { newText ->
                        blocks[idx] = block.copy(text = newText)
                        flushSave()
                    },
                    onToggleChecked = {
                        blocks[idx] = block.copy(checked = !block.checked)
                        flushSave()
                    },
                )
            }

            item(key = "ed_bottom_pad") {
                Spacer(Modifier.height(48.dp))
            }
        }

        // Bottom Quick Block Insertion Toolbar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.8.dp)
                .background(editorDivider),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(toolbarBg)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ToolbarChip(s.summaryBlockHeading) {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Heading2, ""))
                    flushSave()
                }
                ToolbarChip(s.summaryBlockBody) {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Paragraph, ""))
                    flushSave()
                }
                ToolbarChip(s.summaryBlockList) {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Bullet, ""))
                    flushSave()
                }
                ToolbarChip(s.summaryBlockTodo) {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Todo, "", checked = false))
                    flushSave()
                }
                ToolbarChip(s.summaryBlockConclusion) {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Callout, ""))
                    flushSave()
                }
            }

            Spacer(Modifier.width(8.dp))
            Text(
                text = s.delete,
                color = c.danger,
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        if (skipDeleteConfirm) {
                            onDelete()
                        } else {
                            dontAskAgainChecked = false
                            showDeleteConfirm = true
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = c.surfaceCard,
            titleContentColor = c.textPrimary,
            textContentColor = c.textSecondary,
            title = { Text(s.summaryDeleteConfirmTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(s.summaryDeleteConfirmBody)
                    val checkboxBorder = if (c.isDark) Color(0xFF4D5360) else c.textMuted
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { dontAskAgainChecked = !dontAskAgainChecked }
                            .padding(vertical = 4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (dontAskAgainChecked) c.accent.primary else Color.Transparent)
                                .border(
                                    1.4.dp,
                                    if (dontAskAgainChecked) c.accent.primary else checkboxBorder,
                                    RoundedCornerShape(5.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (dontAskAgainChecked) {
                                WalnutIcon(IconKind.Check, tint = Color.White, size = 11.dp, strokeWidth = 2.4.dp)
                            }
                        }
                        Text(
                            text = s.summaryDeleteDontAskAgain,
                            color = c.textPrimary,
                            fontSize = 13.5.sp,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val shouldSkipNext = dontAskAgainChecked
                        showDeleteConfirm = false
                        if (shouldSkipNext) {
                            onSkipDeleteConfirm()
                        }
                        onDelete()
                    },
                ) {
                    Text(s.delete, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                ) {
                    Text(s.cancel, color = c.textSecondary)
                }
            },
        )
    }
}

@Composable
private fun ToolbarChip(label: String, onClick: () -> Unit) {
    val c = LocalWalnutColors.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (c.isDark) Color(0xFF1A1D23) else c.surfaceInner)
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (c.isDark) Color(0xFFD8DCE5) else c.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun MarkdownBlockRow(
    block: MdBlock,
    onTextChange: (String) -> Unit,
    onToggleChecked: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val bodyColor = if (c.isDark) Color(0xFFD8DCE5) else c.textBubble
    val calloutBg = if (c.isDark) Color(0xFF161B23) else c.surfaceCard
    val calloutText = if (c.isDark) Color(0xFFDAE6F5) else c.textPrimary
    val todoBorder = if (c.isDark) Color(0xFF4D5360) else c.textMuted

    when (block.type) {
        MdBlockType.Heading2 -> {
            WalnutTextField(
                value = block.text,
                onValueChange = onTextChange,
                placeholder = s.summaryHeadingPlaceholder,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                textColor = c.textPrimary,
                fontWeight = FontWeight.SemiBold,
                placeholderColor = c.textPlaceholder,
                singleLine = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
            )
        }

        MdBlockType.Callout -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(calloutBg)
                    .padding(vertical = 10.dp, horizontal = 12.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(22.dp)
                        .clip(CircleShape)
                        .background(c.accent.primary),
                )
                WalnutTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = s.summaryConclusionPlaceholder,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    textColor = calloutText,
                    placeholderColor = c.textPlaceholder,
                    singleLine = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        MdBlockType.Bullet -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "•",
                    color = c.textMuted,
                    fontSize = 15.sp,
                    modifier = Modifier.padding(top = 1.dp),
                )
                WalnutTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = s.summaryListPlaceholder,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    textColor = bodyColor,
                    placeholderColor = c.textPlaceholder,
                    singleLine = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        MdBlockType.Todo -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .size(18.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(if (block.checked) c.accent.primary else Color.Transparent)
                        .border(
                            1.4.dp,
                            if (block.checked) c.accent.primary else todoBorder,
                            RoundedCornerShape(5.dp),
                        )
                        .clickable { onToggleChecked() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (block.checked) {
                        WalnutIcon(IconKind.Check, tint = Color.White, size = 11.dp, strokeWidth = 2.4.dp)
                    }
                }
                WalnutTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = s.summaryTodoPlaceholder,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    textColor = if (block.checked) c.textMuted else bodyColor,
                    textDecoration = if (block.checked) TextDecoration.LineThrough else TextDecoration.None,
                    placeholderColor = c.textPlaceholder,
                    singleLine = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        MdBlockType.Paragraph -> {
            WalnutTextField(
                value = block.text,
                onValueChange = onTextChange,
                placeholder = s.summaryBodyPlaceholder,
                fontSize = 14.sp,
                lineHeight = 21.sp,
                textColor = bodyColor,
                placeholderColor = c.textPlaceholder,
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
