package ai.pieto.app.ui.summary

import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.model.LivingSummaryItem
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.model.SummaryViewMode
import ai.pieto.app.ui.theme.LocalPietoColors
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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

fun previewFromMarkdown(markdown: String): String {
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
    return if (lines.isEmpty()) "空白摘要，点击开始书写…" else lines.joinToString("\n")
}

@Composable
fun SummaryBoardView(state: PietoUiState) {
    val c = LocalPietoColors.current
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

        // Floating '+' FAB (matches steel-blue Pieto accent)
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
            PietoIcon(IconKind.Plus, tint = Color.White, size = 22.dp, strokeWidth = 2.2.dp)
        }
    }
}

@Composable
private fun SummaryGridBody(
    state: PietoUiState,
    visible: List<LivingSummaryItem>,
) {
    val c = LocalPietoColors.current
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
                    SectionHeading(title = "已置顶", count = pinned.size)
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
                    onOpen = { state.expandedSummary = it },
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
                    SectionHeading(title = "全部摘要", count = others.size)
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
                    onOpen = { state.expandedSummary = it },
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
                    SectionHeading(title = "全部摘要", count = 0)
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
                    Text("当前频道暂无摘要，点击右下角 + 新建", color = c.textMuted, fontSize = 13.sp)
                }
            }
        }
    }
}

/**
 * 榴莲日记风格日历视图：上方彩色暗黑月历格子（有摘要的日期带柔和底色与篇数），下方展示所选日期的摘要卡片。
 */
@Composable
private fun SummaryCalendarBody(
    state: PietoUiState,
    visible: List<LivingSummaryItem>,
) {
    val c = LocalPietoColors.current
    val byDay = remember(visible) { visible.groupBy { it.dateDay } }
    val selectedDay = state.selectedCalendarDay
    val daySummaries = byDay[selectedDay].orEmpty()

    // 2026 年 12 月：12月1日为周二（周一排第0列，所以前补1格空位），共31天
    val leadingBlanks = 1
    val totalDays = 31
    val cells: List<Int?> = buildList {
        repeat(leadingBlanks) { add(null) }
        for (d in 1..totalDays) add(d)
        while (size % 7 != 0) add(null)
    }
    val weeks = cells.chunked(7)
    val dayTints = listOf(
        Color(0xFF283E56),
        Color(0xFF254437),
        Color(0xFF473342),
        Color(0xFF493927),
    )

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
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 2.dp),
                ) {
                    Text(
                        text = "2026年12月",
                        color = Color(0xFFE8ECF2),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${visible.size} 篇",
                        color = c.textMuted,
                        fontSize = 12.5.sp,
                    )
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
                    .background(Color(0xFF121418))
                    .border(1.dp, Color(0xFF21242C), RoundedCornerShape(22.dp))
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {

                // Weekday headers
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(w, color = Color(0xFF6B7280), fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }

                // Calendar Day Grid (Durian Diary tile aesthetic in dark OLED)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    weeks.forEach { week ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            week.forEach { day ->
                                if (day == null) {
                                    Spacer(modifier = Modifier.weight(1f).height(48.dp))
                                } else {
                                    val count = byDay[day]?.size ?: 0
                                    val isSelected = day == selectedDay
                                    val isToday = day == 12
                                    val tileBg = when {
                                        count > 0 -> dayTints[day % dayTints.size]
                                        else -> Color(0xFF191B20)
                                    }
                                    val tileBorder = when {
                                        isSelected -> c.accent.light
                                        isToday -> Color(0xFF3A4556)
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
                                            .clickable { state.selectedCalendarDay = day }
                                            .padding(horizontal = 4.dp, vertical = 5.dp),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Text(
                                            text = day.toString(),
                                            style = TextStyle(
                                                color = if (isSelected || count > 0) Color(0xFFF1F3F7) else Color(0xFF7B818E),
                                                fontSize = 12.sp,
                                                lineHeight = 14.sp,
                                                fontWeight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Normal,
                                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                                            ),
                                        )
                                        if (count > 0) {
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                text = "${count}篇",
                                                style = TextStyle(
                                                    color = Color(0xFFD5E3F3),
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(c.accent.light),
                )
                Text(
                    text = "12月${selectedDay}日",
                    color = Color(0xFFE8ECF2),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (daySummaries.isEmpty()) "无记录" else "${daySummaries.size} 篇摘要",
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
                        .background(Color(0xFF14161A))
                        .border(1.dp, Color(0xFF23262F), RoundedCornerShape(18.dp))
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("这一天还没有沉淀摘要，点右下角 + 可手动记录", color = c.textMuted, fontSize = 12.5.sp)
                }
            }
        } else {
            items(daySummaries, key = { "cal_${it.id}" }) { item ->
                SummaryCalendarListCard(
                    item = item,
                    channelName = state.channelNameOf(item.channelId),
                    onClick = { state.expandedSummary = item },
                )
            }
        }
    }
}

@Composable
private fun ScopeChip(channelName: String, dotColor: Color) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(Color(0xFF16181D))
            .border(1.dp, Color(0xFF252830), CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Text("仅显示「$channelName」频道内的摘要", color = Color(0xFFB5BDCB), fontSize = 11.5.sp)
    }
}

@Composable
private fun SummaryCalendarListCard(
    item: LivingSummaryItem,
    channelName: String,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val shape = RoundedCornerShape(18.dp)
    val preview = remember(item.markdown) { previewFromMarkdown(item.markdown) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF14161A))
            .border(1.dp, Color(0xFF23262F), shape)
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
                text = item.title.ifBlank { "无标题摘要" },
                color = Color(0xFFF1F3F7),
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (item.pinned) {
                PietoIcon(IconKind.Pin, tint = c.emerald, size = 14.dp)
            }
        }
        Text(
            text = preview,
            color = Color(0xFF9AA1AE),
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
            Text(channelName, color = Color(0xFF6A717E), fontSize = 11.sp)
            Text(item.updatedLabel, color = Color(0xFF6A717E), fontSize = 11.sp)
        }
    }
}

@Composable
private fun SummaryViewModePill(
    mode: SummaryViewMode,
    onSelect: (SummaryViewMode) -> Unit,
) {
    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(Color(0xFF14161A))
            .border(1.dp, Color(0xFF23262F), CircleShape)
            .padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            modifier = Modifier
                .width(30.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(if (mode == SummaryViewMode.Grid) Color(0xFF272B33) else Color.Transparent)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onSelect(SummaryViewMode.Grid) },
            contentAlignment = Alignment.Center,
        ) {
            PietoIcon(
                kind = IconKind.Grid,
                tint = if (mode == SummaryViewMode.Grid) Color(0xFFF1F3F7) else Color(0xFF7B818E),
                size = 13.dp,
                strokeWidth = 1.8.dp,
            )
        }
        Box(
            modifier = Modifier
                .width(30.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(if (mode == SummaryViewMode.Calendar) Color(0xFF272B33) else Color.Transparent)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onSelect(SummaryViewMode.Calendar) },
            contentAlignment = Alignment.Center,
        ) {
            PietoIcon(
                kind = IconKind.Calendar,
                tint = if (mode == SummaryViewMode.Calendar) Color(0xFFF1F3F7) else Color(0xFF7B818E),
                size = 13.dp,
                strokeWidth = 1.8.dp,
            )
        }
    }
}

@Composable
private fun SectionHeading(title: String, count: Int) {
    val c = LocalPietoColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
    ) {
        Text(title, color = Color(0xFFE8ECF2), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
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
    val c = LocalPietoColors.current
    val shape = RoundedCornerShape(18.dp)
    val shortTime = item.updatedLabel.substringBefore("·").trim()
    val preview = remember(item.markdown) { previewFromMarkdown(item.markdown) }

    Column(
        modifier = modifier
            .height(158.dp)
            .clip(shape)
            .background(Color(0xFF14161A))
            .border(1.dp, Color(0xFF23262F), shape)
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
                    text = item.title.ifBlank { "无标题摘要" },
                    color = Color(0xFFF1F3F7),
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (item.pinned) {
                    Spacer(Modifier.width(6.dp))
                    PietoIcon(IconKind.Pin, tint = c.emerald, size = 14.dp, strokeWidth = 1.9.dp)
                }
            }

            Text(
                text = preview,
                color = Color(0xFF9AA1AE),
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
                    .background(Color(0xFF1E2128)),
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = channelName,
                    color = Color(0xFF6A717E),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = shortTime,
                    color = Color(0xFF6A717E),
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
    onSave: (title: String, markdown: String) -> Unit,
    onPinToggle: () -> Unit,
    onQuote: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPietoColors.current
    var titleText by remember(item.id) { mutableStateOf(item.title) }
    val blocks = remember(item.id) {
        mutableStateListOf<MdBlock>().apply { addAll(parseMarkdownBlocks(item.markdown)) }
    }
    var nextBlockId by remember(item.id) { mutableLongStateOf((blocks.maxOfOrNull { it.id } ?: 1L) + 1L) }

    fun flushSave() {
        onSave(titleText, serializeMarkdownBlocks(blocks))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0C0E))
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
                        flushSave()
                        onDismiss()
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                PietoIcon(IconKind.ChevronLeft, tint = Color(0xFFC8CDD7), size = 16.dp)
                Text("返回", color = Color(0xFFC8CDD7), fontSize = 14.sp)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("已自动保存", color = Color(0xFF6D7482), fontSize = 11.sp)

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF17191E))
                        .border(
                            1.dp,
                            if (item.pinned) c.emerald.copy(alpha = 0.5f) else Color(0xFF242730),
                            CircleShape,
                        )
                        .clickable { onPinToggle() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(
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
                        .background(Color(0xFF1F2733))
                        .border(1.dp, Color(0xFF2F3E52), CircleShape)
                        .clickable {
                            flushSave()
                            onQuote()
                        }
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                ) {
                    PietoIcon(IconKind.Reply, tint = Color(0xFFA8C8EC), size = 13.dp)
                    Text("引用", color = Color(0xFFA8C8EC), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.8.dp)
                .background(Color(0xFF1A1C21)),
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
                PietoTextField(
                    value = titleText,
                    onValueChange = {
                        titleText = it
                        flushSave()
                    },
                    placeholder = "无标题摘要",
                    fontSize = 22.sp,
                    lineHeight = 29.sp,
                    textColor = Color(0xFFF5F7FA),
                    fontWeight = FontWeight.Bold,
                    placeholderColor = Color(0xFF5E6470),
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
                                .background(Color(0xFF181B21))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(channelName, color = Color(0xFF9EB0C7), fontSize = 11.sp)
                        }
                        Text(item.updatedLabel, color = Color(0xFF787F8D), fontSize = 11.sp)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.8.dp)
                            .background(Color(0xFF1A1C21)),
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
                .background(Color(0xFF1A1C21)),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF101216))
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ToolbarChip("H2") {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Heading2, ""))
                    flushSave()
                }
                ToolbarChip("正文") {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Paragraph, ""))
                    flushSave()
                }
                ToolbarChip("• 列表") {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Bullet, ""))
                    flushSave()
                }
                ToolbarChip("☑ 待办") {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Todo, "", checked = false))
                    flushSave()
                }
                ToolbarChip("❝ 结论") {
                    blocks.add(MdBlock(nextBlockId++, MdBlockType.Callout, ""))
                    flushSave()
                }
            }

            Text(
                text = "删除",
                color = Color(0xFFD06A6A),
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onDelete() }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun ToolbarChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1A1D23))
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        Text(label, color = Color(0xFFD8DCE5), fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MarkdownBlockRow(
    block: MdBlock,
    onTextChange: (String) -> Unit,
    onToggleChecked: () -> Unit,
) {
    val c = LocalPietoColors.current
    when (block.type) {
        MdBlockType.Heading2 -> {
            PietoTextField(
                value = block.text,
                onValueChange = onTextChange,
                placeholder = "小标题",
                fontSize = 16.sp,
                lineHeight = 22.sp,
                textColor = Color(0xFFF1F3F7),
                fontWeight = FontWeight.SemiBold,
                placeholderColor = Color(0xFF5E6470),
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
                    .background(Color(0xFF161B23))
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
                PietoTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = "写下拍定的核心结论…",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    textColor = Color(0xFFDAE6F5),
                    placeholderColor = Color(0xFF5E6470),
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
                    color = Color(0xFF788292),
                    fontSize = 15.sp,
                    modifier = Modifier.padding(top = 1.dp),
                )
                PietoTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = "列表要点…",
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    textColor = Color(0xFFD8DCE5),
                    placeholderColor = Color(0xFF5E6470),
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
                            if (block.checked) c.accent.primary else Color(0xFF4D5360),
                            RoundedCornerShape(5.dp),
                        )
                        .clickable { onToggleChecked() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (block.checked) {
                        PietoIcon(IconKind.Check, tint = Color.White, size = 11.dp, strokeWidth = 2.4.dp)
                    }
                }
                PietoTextField(
                    value = block.text,
                    onValueChange = onTextChange,
                    placeholder = "待办事项…",
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    textColor = if (block.checked) Color(0xFF6D7482) else Color(0xFFD8DCE5),
                    textDecoration = if (block.checked) TextDecoration.LineThrough else TextDecoration.None,
                    placeholderColor = Color(0xFF5E6470),
                    singleLine = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        MdBlockType.Paragraph -> {
            PietoTextField(
                value = block.text,
                onValueChange = onTextChange,
                placeholder = "输入正文…",
                fontSize = 14.sp,
                lineHeight = 21.sp,
                textColor = Color(0xFFD8DCE5),
                placeholderColor = Color(0xFF5E6470),
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
