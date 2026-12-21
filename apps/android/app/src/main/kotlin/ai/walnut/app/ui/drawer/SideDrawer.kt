package ai.walnut.app.ui.drawer

import ai.walnut.app.i18n.LocalWalnutStrings
import ai.walnut.app.ui.components.HairlineDivider
import ai.walnut.app.ui.components.IconKind
import ai.walnut.app.ui.components.WalnutIcon
import ai.walnut.app.ui.components.WalnutLogoIcon
import ai.walnut.app.ui.components.WalnutTextField
import ai.walnut.app.ui.model.ChannelItem
import ai.walnut.app.ui.model.MessageSearchHit
import ai.walnut.app.ui.model.WalnutUiState
import ai.walnut.app.ui.model.Subpage
import ai.walnut.app.ui.theme.LocalWalnutColors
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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

@Composable
fun WalnutSideDrawer(state: WalnutUiState) {
    val c = LocalWalnutColors.current
    val s = LocalWalnutStrings.current
    val focusManager = LocalFocusManager.current
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    var showNewChannelBox by remember { mutableStateOf(false) }
    var newChannelName by remember { mutableStateOf("") }
    var newChannelDesc by remember { mutableStateOf("") }

    fun dismissKeyboard() {
        focusManager.clearFocus(force = true)
        softwareKeyboardController?.hide()
    }

    LaunchedEffect(state.drawerOpen) {
        dismissKeyboard()
    }

    val canSwipeCloseDrawer = state.drawerOpen && !showNewChannelBox

    val swipeCloseModifier = if (canSwipeCloseDrawer) {
        Modifier.pointerInput(Unit) {
            val triggerDistancePx = with(density) { 48.dp.toPx() }
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dx = change.position.x - down.position.x
                    val dy = change.position.y - down.position.y
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) break
                    if (dx > touchSlop) break
                    if (dx <= -triggerDistancePx && abs(dx) > abs(dy) * 1.4f) {
                        event.changes.forEach { it.consume() }
                        dismissKeyboard()
                        state.drawerOpen = false
                        if (change.pressed) {
                            while (true) {
                                val drain = awaitPointerEvent(PointerEventPass.Initial)
                                drain.changes.forEach { it.consume() }
                                if (drain.changes.none { it.pressed }) break
                            }
                        }
                        break
                    }
                    if (!change.pressed) break
                }
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(swipeCloseModifier),
    ) {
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
                    ) {
                        dismissKeyboard()
                        state.drawerOpen = false
                    },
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
                        onClick = { dismissKeyboard() },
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
                        WalnutLogoIcon(size = 40.dp, cornerRadius = 11.dp)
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
                            .clickable {
                                dismissKeyboard()
                                state.drawerOpen = false
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        WalnutIcon(IconKind.Close, tint = c.textSecondary, size = 14.dp)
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
                            WalnutIcon(IconKind.Search, tint = c.textMuted, size = 15.dp)
                            WalnutTextField(
                                value = state.drawerSearchQuery,
                                onValueChange = { state.updateDrawerSearchQuery(it) },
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
                                        .clickable { state.updateDrawerSearchQuery("") },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    WalnutIcon(IconKind.Close, tint = c.textPrimary, size = 9.dp)
                                }
                            }
                        }

                        if (state.drawerSearchQuery.isNotEmpty()) {
                            Text(
                                text = s.cancel,
                                color = c.textSecondary,
                                fontSize = 12.5.sp,
                                modifier = Modifier.clickable {
                                    dismissKeyboard()
                                    state.updateDrawerSearchQuery("")
                                },
                            )
                        }
                    }

                    val query = state.drawerSearchQuery.trim()
                    if (query.isNotEmpty()) {
                        // Conditionally render backend search results (hides Channel tree)
                        val hits = state.drawerSearchHits
                        if (state.drawerSearchLoading && hits.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(s.drawerSearchLoading, color = c.textMuted, fontSize = 12.sp)
                            }
                        } else if (hits.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(s.drawerSearchEmpty(query), color = c.textMuted, fontSize = 12.sp)
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = if (state.drawerSearchLoading) s.drawerSearchLoading else s.drawerSearchHits(hits.size),
                                    color = c.textMuted,
                                    fontSize = 11.5.sp,
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(hits, key = { it.id }) { hit ->
                                        SearchResultRow(
                                            hit = hit,
                                            query = query,
                                            onClick = {
                                                dismissKeyboard()
                                                state.jumpToMessage(hit.id, hit.channelId)
                                            },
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
                                        onClick = {
                                            dismissKeyboard()
                                            state.selectChannel(rootChannel.id)
                                        },
                                    )
                                    Spacer(Modifier.height(4.dp))
                                }
                            }

                            itemsIndexed(childChannels, key = { _, ch -> ch.id }) { idx, ch ->
                                SubChannelRow(
                                    channel = ch,
                                    selected = state.activeChannelId == ch.id,
                                    isLast = idx == childChannels.lastIndex,
                                    onClick = {
                                        dismissKeyboard()
                                        state.selectChannel(ch.id)
                                    },
                                )
                            }

                            item(key = "new_channel_action") {
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 24.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable {
                                            dismissKeyboard()
                                            showNewChannelBox = true
                                        }
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    WalnutIcon(IconKind.Plus, tint = c.textSecondary, size = 16.dp)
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

                // Footer: Settings
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                dismissKeyboard()
                                state.openSubpage(Subpage.Settings)
                            }
                            .padding(end = 10.dp, top = 2.dp, bottom = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(c.inputPill),
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.Settings, tint = c.textPrimary, size = 18.dp)
                        }
                        Text(s.drawerSettings, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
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
                        dismissKeyboard()
                        showNewChannelBox = false
                        newChannelName = ""
                        newChannelDesc = ""
                    }
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                val dialogBg = if (c.isDark) Color(0xFF181A1F) else c.surfaceCard
                val dialogBorder = if (c.isDark) Color(0xFF2A2D36) else c.hairlineStrong
                val fieldBg = if (c.isDark) Color(0xFF101216) else c.surfaceInner
                val fieldBorder = if (c.isDark) Color(0xFF2B2E38) else c.hairlineStrong
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(dialogBg)
                        .border(1.dp, dialogBorder, RoundedCornerShape(22.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { dismissKeyboard() },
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
                            text = s.drawerNewChannelTitle,
                            color = c.textPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    dismissKeyboard()
                                    showNewChannelBox = false
                                    newChannelName = ""
                                    newChannelDesc = ""
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            WalnutIcon(IconKind.Close, tint = c.textSecondary, size = 13.dp)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(s.drawerChannelTemplateLabel, color = c.textMuted, fontSize = 11.5.sp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for ((tplName, tplDesc) in s.drawerChannelTemplates) {
                                val selected = newChannelName == tplName && newChannelDesc == tplDesc
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (selected) c.accent.primary.copy(alpha = 0.22f) else fieldBg)
                                        .border(
                                            1.dp,
                                            if (selected) c.accent.primary else fieldBorder,
                                            CircleShape,
                                        )
                                        .clickable {
                                            newChannelName = tplName
                                            newChannelDesc = tplDesc
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = tplName,
                                        color = if (selected) c.accent.primary else c.textSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(s.drawerChannelNameLabel, color = c.textMuted, fontSize = 11.5.sp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(fieldBg)
                                .border(1.dp, fieldBorder, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            WalnutTextField(
                                value = newChannelName,
                                onValueChange = { newChannelName = it },
                                placeholder = s.drawerChannelNamePlaceholder,
                                fontSize = 13.5.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(s.drawerChannelDescLabel, color = c.textMuted, fontSize = 11.5.sp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(fieldBg)
                                .border(1.dp, fieldBorder, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            WalnutTextField(
                                value = newChannelDesc,
                                onValueChange = { newChannelDesc = it },
                                placeholder = s.drawerChannelDescPlaceholder,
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
                                    dismissKeyboard()
                                    showNewChannelBox = false
                                    newChannelName = ""
                                    newChannelDesc = ""
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(s.cancel, color = c.textSecondary, fontSize = 13.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.accent.primary)
                                .clickable {
                                    if (newChannelName.isNotBlank()) {
                                        dismissKeyboard()
                                        state.addChannel(newChannelName, newChannelDesc)
                                        newChannelName = ""
                                        newChannelDesc = ""
                                        showNewChannelBox = false
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(s.drawerCreateAndEnter, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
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
    val c = LocalWalnutColors.current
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
        WalnutIcon(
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
    val c = LocalWalnutColors.current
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
            WalnutIcon(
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
    hit: MessageSearchHit,
    query: String,
    onClick: () -> Unit,
) {
    val c = LocalWalnutColors.current
    val preview = hit.text
    val terms = remember(query) {
        query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }
    val hitIdx = terms
        .map { preview.indexOf(it, ignoreCase = true) }
        .filter { it >= 0 }
        .minOrNull() ?: -1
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
            var bestIdx = -1
            var bestLen = 0
            for (term in terms) {
                val idx = snippet.indexOf(term, cursor, ignoreCase = true)
                if (idx >= 0 && (bestIdx < 0 || idx < bestIdx || (idx == bestIdx && term.length > bestLen))) {
                    bestIdx = idx
                    bestLen = term.length
                }
            }
            if (bestIdx < 0 || bestLen <= 0) {
                append(snippet.substring(cursor))
                break
            }
            if (bestIdx > cursor) append(snippet.substring(cursor, bestIdx))
            val highlightStyle = if (c.isDark) {
                SpanStyle(color = Color(0xFFC7E0FF), background = Color(0x525B8ABF), fontWeight = FontWeight.Medium)
            } else {
                SpanStyle(color = c.accent.primary, background = c.accent.primary.copy(alpha = 0.18f), fontWeight = FontWeight.Medium)
            }
            withStyle(highlightStyle) {
                append(snippet.substring(bestIdx, bestIdx + bestLen))
            }
            cursor = bestIdx + bestLen
        }
    }

    val cardBg = if (c.isDark) Color(0xFF16181D) else c.surfaceCard
    val cardBorder = if (c.isDark) Color(0xFF23262F) else c.hairlineStrong
    val badgeBg = if (c.isDark) Color(0xFF23262F) else c.surfaceInner
    val badgeText = if (c.isDark) Color(0xFFA8B4C6) else c.textSecondary
    val snippetColor = if (c.isDark) Color(0xFFDFE3EB) else c.textPrimary

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg)
            .border(1.dp, cardBorder, RoundedCornerShape(14.dp))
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
                    .background(badgeBg)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = hit.channelName,
                    color = badgeText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Text(hit.time, color = c.textMuted, fontSize = 11.sp)
        }
        Text(
            text = annotated,
            color = snippetColor,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
