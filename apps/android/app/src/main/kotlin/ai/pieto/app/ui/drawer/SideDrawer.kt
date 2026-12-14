package ai.pieto.app.ui.drawer

import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.ui.components.HairlineDivider
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.PietoLogoIcon
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.model.ChannelItem
import ai.pieto.app.ui.model.ChatMessage
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.model.Subpage
import ai.pieto.app.ui.model.previewText
import ai.pieto.app.ui.model.searchText
import ai.pieto.app.ui.theme.LocalPietoColors
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun PietoSideDrawer(state: PietoUiState) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    var showNewChannelBox by remember { mutableStateOf(false) }
    var newChannelName by remember { mutableStateOf("") }
    var newChannelDesc by remember { mutableStateOf("") }

    Box(modifier = Modifier.fillMaxSize()) {
        // Backdrop
        AnimatedVisibility(
            visible = state.drawerOpen,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(200)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.70f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { state.drawerOpen = false },
            )
        }

        // Slide Panel (306dp)
        AnimatedVisibility(
            visible = state.drawerOpen,
            enter = slideInHorizontally(tween(240)) { -it },
            exit = slideOutHorizontally(tween(220)) { -it },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(306.dp)
                    .background(c.drawerBg)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                // Brand Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        PietoLogoIcon(size = 40.dp, cornerRadius = 11.dp)
                        Text(
                            text = s.appName,
                            color = c.textPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.surfaceCard)
                            .clickable { state.drawerOpen = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(IconKind.Close, tint = c.textSecondary, size = 14.dp)
                    }
                }

                HairlineDivider()

                // Body: Search Bar + Conditional (Search Results OR Claude Duet Channel Tree ONLY)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Search Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(c.inputPill)
                                .border(1.dp, c.hairlineStrong, RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PietoIcon(IconKind.Search, tint = c.textMuted, size = 15.dp)
                            PietoTextField(
                                value = state.drawerSearchQuery,
                                onValueChange = { state.drawerSearchQuery = it },
                                placeholder = s.drawerSearchPlaceholder,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            if (state.drawerSearchQuery.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(c.surfaceElevated)
                                        .clickable { state.drawerSearchQuery = "" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    PietoIcon(IconKind.Close, tint = c.textPrimary, size = 9.dp)
                                }
                            }
                        }

                        if (state.drawerSearchQuery.isNotEmpty()) {
                            Text(
                                text = s.cancel,
                                color = c.textSecondary,
                                fontSize = 12.5.sp,
                                modifier = Modifier.clickable { state.drawerSearchQuery = "" },
                            )
                        }
                    }

                    val query = state.drawerSearchQuery.trim()
                    if (query.isNotEmpty()) {
                        // Conditionally render search results (hides Channel tree)
                        val hits = state.messages.filter {
                            it.searchText().contains(query, ignoreCase = true)
                        }
                        if (hits.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("未找到包含「$query」的聊天记录", color = c.textMuted, fontSize = 12.sp)
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "跨全部频道找到 ${hits.size} 条记录",
                                    color = c.textMuted,
                                    fontSize = 11.5.sp,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(hits, key = { it.id }) { m ->
                                        SearchResultRow(
                                            msg = m,
                                            channelName = state.channelNameOf(m.channelId),
                                            query = query,
                                            onClick = { state.jumpToMessage(m.id) },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        // Default non-search view: Claude Duet style Channel Tree ONLY
                        val rootChannel = state.channels.firstOrNull { it.isRoot }
                        val childChannels = state.channels.filter { !it.isRoot }

                        LazyColumn(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                            if (rootChannel != null) {
                                item(key = rootChannel.id) {
                                    RootChannelRow(
                                        channel = rootChannel,
                                        selected = state.activeChannelId == rootChannel.id,
                                        onClick = { state.selectChannel(rootChannel.id) },
                                    )
                                    Spacer(Modifier.height(4.dp))
                                }
                            }

                            itemsIndexed(childChannels, key = { _, ch -> ch.id }) { idx, ch ->
                                SubChannelRow(
                                    channel = ch,
                                    selected = state.activeChannelId == ch.id,
                                    isLast = idx == childChannels.lastIndex,
                                    onClick = { state.selectChannel(ch.id) },
                                )
                            }

                            item(key = "new_channel_action") {
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 24.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable { showNewChannelBox = true }
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    PietoIcon(IconKind.Plus, tint = c.textSecondary, size = 16.dp)
                                    Text(
                                        text = s.drawerNewChannel,
                                        color = c.textSecondary,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }

                HairlineDivider()

                // Footer: Settings + Update
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { state.openSubpage(Subpage.Settings) }
                            .padding(end = 10.dp, top = 2.dp, bottom = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(c.inputPill),
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(IconKind.Settings, tint = c.textPrimary, size = 18.dp)
                        }
                        Text(s.drawerSettings, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                state.updateAvailable = false
                                state.showToast("当前已是最新版本 v0.1.0")
                            }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                    ) {
                        PietoIcon(IconKind.Refresh, tint = c.textSecondary, size = 16.dp)
                        Text("更新", color = c.textPrimary, fontSize = 15.sp)
                        if (state.updateAvailable) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(c.redDot),
                            )
                        }
                    }
                }
            }
        }

        // Modal dialog for "+ 新建频道"
        AnimatedVisibility(
            visible = showNewChannelBox,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(140)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .imePadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        showNewChannelBox = false
                        newChannelName = ""
                        newChannelDesc = ""
                    }
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xFF181A1F))
                        .border(1.dp, Color(0xFF2A2D36), RoundedCornerShape(22.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "新建子频道",
                            color = Color(0xFFF1F3F7),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    showNewChannelBox = false
                                    newChannelName = ""
                                    newChannelDesc = ""
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(IconKind.Close, tint = c.textSecondary, size = 13.dp)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("频道名称", color = c.textMuted, fontSize = 11.5.sp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF101216))
                                .border(1.dp, Color(0xFF2B2E38), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            PietoTextField(
                                value = newChannelName,
                                onValueChange = { newChannelName = it },
                                placeholder = "例如：买房看房 / 健身饮食",
                                fontSize = 13.5.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("一句话说明（同时告诉 Agent 本频道聚焦范围）", color = c.textMuted, fontSize = 11.5.sp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF101216))
                                .border(1.dp, Color(0xFF2B2E38), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            PietoTextField(
                                value = newChannelDesc,
                                onValueChange = { newChannelDesc = it },
                                placeholder = "例如：只聊房源对比、谈价和合同避坑",
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    showNewChannelBox = false
                                    newChannelName = ""
                                    newChannelDesc = ""
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text("取消", color = c.textSecondary, fontSize = 13.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.accent.primary)
                                .clickable {
                                    if (newChannelName.isNotBlank()) {
                                        state.addChannel(newChannelName, newChannelDesc)
                                        newChannelName = ""
                                        newChannelDesc = ""
                                        showNewChannelBox = false
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text("创建并进入", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RootChannelRow(
    channel: ChannelItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) c.surfaceElevated else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PietoIcon(
            kind = channel.iconKind,
            tint = channel.iconTint,
            size = 19.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = channel.name,
                color = c.textPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = channel.subtitle,
                color = c.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SubChannelRow(
    channel: ChannelItem,
    selected: Boolean,
    isLast: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Continuous curved L-branch connector matching approved prototype
        Canvas(
            modifier = Modifier
                .width(24.dp)
                .fillMaxHeight(),
        ) {
            val x = size.width * 0.42f
            val midY = size.height * 0.50f
            val curveR = 8.dp.toPx()
            val stroke = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
            val lineColor = c.hairlineStrong

            // Vertical trunk
            drawLine(
                color = lineColor,
                start = androidx.compose.ui.geometry.Offset(x, 0f),
                end = androidx.compose.ui.geometry.Offset(x, if (isLast) (midY - curveR).coerceAtLeast(0f) else size.height),
                strokeWidth = stroke.width,
                cap = StrokeCap.Round,
            )
            // Curved horizontal branch into row
            val branch = Path().apply {
                moveTo(x, (midY - curveR).coerceAtLeast(0f))
                quadraticTo(x, midY, (x + curveR).coerceAtMost(size.width), midY)
                lineTo(size.width * 0.92f, midY)
            }
            drawPath(path = branch, color = lineColor, style = stroke)
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 2.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (selected) c.surfaceElevated else Color.Transparent)
                .clickable { onClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PietoIcon(
                kind = channel.iconKind,
                tint = channel.iconTint,
                size = 18.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = channel.name,
                    color = c.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = channel.subtitle,
                    color = c.textMuted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SearchResultRow(
    msg: ChatMessage,
    channelName: String,
    query: String,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val preview = msg.previewText()
    val hitIdx = preview.indexOf(query, ignoreCase = true)
    val snippet = buildString {
        val start = if (hitIdx > 12) hitIdx - 10 else 0
        if (start > 0) append("…")
        val slice = preview.substring(start, (start + 46).coerceAtMost(preview.length))
        append(slice)
        if (start + 46 < preview.length) append("…")
    }
    val annotated = buildAnnotatedString {
        var cursor = 0
        while (cursor < snippet.length) {
            val found = snippet.indexOf(query, cursor, ignoreCase = true)
            if (found < 0) {
                append(snippet.substring(cursor))
                break
            }
            if (found > cursor) append(snippet.substring(cursor, found))
            withStyle(SpanStyle(color = Color(0xFFC7E0FF), background = Color(0x525B8ABF), fontWeight = FontWeight.Medium)) {
                append(snippet.substring(found, found + query.length))
            }
            cursor = found + query.length
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF16181D))
            .border(1.dp, Color(0xFF23262F), RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF23262F))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = channelName,
                    color = Color(0xFFA8B4C6),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Text(msg.time, color = c.textMuted, fontSize = 11.sp)
        }
        Text(
            text = annotated,
            color = Color(0xFFDFE3EB),
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
