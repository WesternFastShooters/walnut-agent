package ai.pieto.app.ui.chat

import ai.pieto.app.data.PietoApiClient
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.ui.components.IconKind
import ai.pieto.app.ui.components.PietoIcon
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.model.ActiveTaskItem
import ai.pieto.app.ui.model.ChatMessage
import ai.pieto.app.ui.model.HomeTab
import ai.pieto.app.ui.model.PendingApprovalItem
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.model.TaskTone
import ai.pieto.app.ui.model.previewText
import ai.pieto.app.ui.summary.SummaryBoardView
import ai.pieto.app.ui.summary.SummaryEditorOverlay
import ai.pieto.app.ui.theme.LocalPietoColors
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private const val TIME_DIVIDER_GAP_MS = 10L * 60L * 1000L

@Composable
fun ChatHomeScreen(
    state: PietoUiState,
) {
    val c = LocalPietoColors.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val composer = rememberInlineMediaComposerController()
    val visibleMsgs = state.visibleMessages

    var unreadBelowCount by remember(state.activeChannelId) { mutableIntStateOf(0) }

    val isNearBottom by remember(visibleMsgs.size) {
        derivedStateOf {
            if (visibleMsgs.isEmpty()) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= (visibleMsgs.lastIndex - 1).coerceAtLeast(0)
        }
    }

    LaunchedEffect(isNearBottom) {
        if (isNearBottom && unreadBelowCount > 0) {
            unreadBelowCount = 0
        }
    }

    // Real system photo picker (inserts inline image chip at cursor)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val meta = resolvePickedUriMeta(context, uri, isImage = true)
            val shortLabel = meta.displayName.substringBeforeLast('.').take(10).ifBlank { "图片" }
            composer.insertImage(
                uri = uri.toString(),
                mimeType = meta.mimeType,
                label = shortLabel,
                width = meta.width,
                height = meta.height,
            )
        }
    }

    // Real system camera preview capture (saves to app cache and inserts inline image chip at cursor)
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bmp: Bitmap? ->
        if (bmp != null) {
            coroutineScope.launch {
                val savedUri = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
                        val file = File(dir, "photo_${System.currentTimeMillis()}.jpg")
                        FileOutputStream(file).use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                        }
                        Uri.fromFile(file).toString()
                    }.getOrNull()
                }
                if (savedUri != null) {
                    composer.insertImage(
                        uri = savedUri,
                        mimeType = "image/jpeg",
                        label = "拍照",
                        width = bmp.width,
                        height = bmp.height,
                    )
                }
            }
        }
    }

    // Real system document picker (inserts inline file chip at cursor)
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val meta = resolvePickedUriMeta(context, uri, isImage = false)
            composer.insertFile(
                uri = uri.toString(),
                name = meta.displayName,
                mimeType = meta.mimeType,
                sizeBytes = meta.sizeBytes,
            )
        }
    }

    // Scroll to explicitly requested message (e.g. search jump or clickable quote jump)
    LaunchedEffect(state.scrollToMsgId, state.activeChannelId, state.activeHomeTab) {
        val targetId = state.scrollToMsgId ?: return@LaunchedEffect
        if (state.activeHomeTab != HomeTab.Chat) return@LaunchedEffect
        val idx = visibleMsgs.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
            listState.animateScrollToItem(idx)
        }
        state.scrollToMsgId = null
    }

    // Auto-clear search/quote jump highlight after 1.5s
    LaunchedEffect(state.highlightedMsgId) {
        if (state.highlightedMsgId != null) {
            delay(1500)
            state.highlightedMsgId = null
        }
    }

    // Scroll to bottom when switching channel in Chat tab
    LaunchedEffect(state.activeChannelId) {
        unreadBelowCount = 0
        if (visibleMsgs.isNotEmpty()) {
            listState.scrollToItem(visibleMsgs.lastIndex)
        }
    }

    // Forced smooth scroll to bottom when user sends a message
    LaunchedEffect(state.forceScrollBottomSeq) {
        if (state.forceScrollBottomSeq > 0 && state.activeHomeTab == HomeTab.Chat && visibleMsgs.isNotEmpty()) {
            unreadBelowCount = 0
            listState.animateScrollToItem(visibleMsgs.lastIndex)
        }
    }

    // Smart auto-scroll on incoming SSE messages: scroll if near bottom, else increment floating badge
    LaunchedEffect(state.incomingMsgSeq) {
        if (state.incomingMsgSeq > 0 && state.activeHomeTab == HomeTab.Chat && visibleMsgs.isNotEmpty()) {
            if (isNearBottom) {
                unreadBelowCount = 0
                listState.animateScrollToItem(visibleMsgs.lastIndex)
            } else {
                unreadBelowCount++
            }
        }
    }

    fun triggerSend() {
        if (!composer.canSend) return
        val segs = composer.exportSegments()
        val raw = composer.exportPlainText()
        composer.clear()
        state.plusDrawerOpen = false
        state.sendSegmentsMessage(segments = segs, rawText = raw)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .imePadding(),
    ) {
        // Main Content: switches cleanly between Chat / Todo / Summary
        AnimatedContent(
            targetState = state.activeHomeTab,
            transitionSpec = { fadeIn(tween(170)) togetherWith fadeOut(tween(130)) },
            label = "home_tab",
            modifier = Modifier.fillMaxSize(),
        ) { tab ->
            when (tab) {
                HomeTab.Chat -> {
                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 14.dp,
                                end = 14.dp,
                                top = 114.dp,
                                bottom = if (state.plusDrawerOpen) 220.dp else 120.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            itemsIndexed(visibleMsgs, key = { _, m -> m.id }) { index, msg ->
                                val prev = if (index > 0) visibleMsgs[index - 1] else null
                                val showDivider = shouldShowTimeDivider(prev, msg)

                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (showDivider) {
                                        TimeDividerPill(
                                            label = PietoApiClient.formatTimeDivider(msg.timestampMs),
                                        )
                                    }

                                    val isHighlighted = state.highlightedMsgId == msg.id
                                    val rowBg by animateColorAsState(
                                        targetValue = if (isHighlighted) c.accent.primary.copy(alpha = 0.24f) else Color.Transparent,
                                        animationSpec = tween(450),
                                        label = "msg_highlight",
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(rowBg)
                                            .padding(vertical = 2.dp),
                                    ) {
                                        MessageRow(
                                            msg = msg,
                                            state = state,
                                            onLongPress = {
                                                if (!(msg is ChatMessage.AiPlain && msg.isPending)) {
                                                    state.contextMenuMsg = msg
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // Floating "回到底部" pill when scrolled up or unread incoming messages exist
                        val showScrollPill = (!isNearBottom && visibleMsgs.size > 4) || unreadBelowCount > 0
                        AnimatedVisibility(
                            visible = showScrollPill,
                            enter = fadeIn(tween(160)),
                            exit = fadeOut(tween(140)),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .navigationBarsPadding()
                                .padding(
                                    end = 16.dp,
                                    bottom = if (state.plusDrawerOpen) 196.dp else 94.dp,
                                ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(Color(0xFF1D2028))
                                    .border(1.dp, Color(0xFF323846), CircleShape)
                                    .clickable {
                                        unreadBelowCount = 0
                                        coroutineScope.launch {
                                            if (visibleMsgs.isNotEmpty()) {
                                                listState.animateScrollToItem(visibleMsgs.lastIndex)
                                            }
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (unreadBelowCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(c.accent.primary)
                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            text = if (unreadBelowCount > 99) "99+" else "$unreadBelowCount",
                                            color = Color.White,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                                Text(
                                    text = if (unreadBelowCount > 0) "条新消息 ↓" else "回到底部 ↓",
                                    color = Color(0xFFE5EAF4),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }

                HomeTab.Todo -> TodoBoardView(state = state)

                HomeTab.Summary -> SummaryBoardView(state = state)
            }
        }

        // Top Fade Bar: Left Menu Button (+ subtle sub-channel tag) + Right 3-Icon Pill Group
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to c.background.copy(alpha = 0.98f),
                        0.70f to c.background.copy(alpha = 0.82f),
                        1f to Color.Transparent,
                    ),
                )
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard)
                        .border(1.dp, c.hairlineStrong, CircleShape)
                        .clickable { state.drawerOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Menu, tint = c.textPrimary, size = 18.dp)
                }

                if (state.activeHomeTab == HomeTab.Summary) {
                    Text(
                        text = LocalPietoStrings.current.tabSummary,
                        color = c.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else if (state.activeHomeTab == HomeTab.Todo) {
                    Text(
                        text = LocalPietoStrings.current.tabTodo,
                        color = c.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else if (!state.currentChannel.isRoot) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.surfaceCard)
                            .border(1.dp, c.hairlineStrong, CircleShape)
                            .clickable { state.drawerOpen = true }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(state.currentChannel.iconTint),
                        )
                        Text(
                            text = state.currentChannel.name,
                            color = c.textPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            TopRightModePill(
                activeTab = state.activeHomeTab,
                todoBadge = state.openTaskCount,
                onSelect = {
                    state.activeHomeTab = it
                    state.plusDrawerOpen = false
                },
            )
        }

        // Minimal Bottom Fade Input Area (only shown on Chat tab)
        if (state.activeHomeTab == HomeTab.Chat) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.32f to c.background.copy(alpha = 0.92f),
                            1f to c.background,
                        ),
                    )
                    .navigationBarsPadding()
                    .padding(start = 14.dp, end = 14.dp, top = 22.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Pending General Agent Approval Dock (DSH @deepseek-ai/dsh-user-approval)
                val topApproval = state.visiblePendingApprovals.firstOrNull()
                AnimatedVisibility(
                    visible = topApproval != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (topApproval != null) {
                        AgentApprovalDockCard(
                            approval = topApproval,
                            totalCount = state.visiblePendingApprovals.size,
                            onApprove = { state.respondApproval(topApproval.id, approved = true) },
                            onReject = { state.respondApproval(topApproval.id, approved = false) },
                        )
                    }
                }

                // Reply / Summary Quote Banner
                val quote = state.quoteRef
                AnimatedVisibility(
                    visible = quote != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (quote != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(c.inputPill)
                                .clickable(enabled = quote.messageId != null) {
                                    quote.messageId?.let { state.jumpToMessage(it) }
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                Text("${quote.label} ", color = c.accent.light, fontSize = 12.sp)
                                Text(
                                    text = quote.snippet.take(28),
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .padding(start = 8.dp)
                                    .clickable { state.quoteRef = null },
                            ) {
                                PietoIcon(IconKind.Close, tint = c.textMuted, size = 14.dp)
                            }
                        }
                    }
                }

                // Ultra-Minimal Inline-Media Input Pill
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(c.inputPill)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val plusRotation by animateFloatAsState(
                        targetValue = if (state.plusDrawerOpen) 45f else 0f,
                        animationSpec = tween(200),
                        label = "plus_rot",
                    )
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.surfaceElevated)
                            .clickable { state.plusDrawerOpen = !state.plusDrawerOpen },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(
                            kind = IconKind.Plus,
                            tint = c.textPrimary,
                            size = 16.dp,
                            strokeWidth = 2.dp,
                            modifier = Modifier.rotate(plusRotation),
                        )
                    }

                    InlineMediaComposer(
                        controller = composer,
                        placeholder = LocalPietoStrings.current.chatInputPlaceholder,
                        onSend = { triggerSend() },
                        onFocused = { state.plusDrawerOpen = false },
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 3.dp),
                    )

                    if (composer.canSend) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(c.accent.primary)
                                .clickable { triggerSend() },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(IconKind.SendUp, tint = Color.White, size = 16.dp, strokeWidth = 2.2.dp)
                        }
                    }
                }

                // Expandable Plus Drawer with real PickVisualMedia / Camera / OpenDocument pickers
                AnimatedVisibility(
                    visible = state.plusDrawerOpen,
                    enter = fadeIn(tween(160)) + expandVertically(tween(200)),
                    exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
                ) {
                    PlusDrawerGrid(
                        state = state,
                        onPickCamera = {
                            state.plusDrawerOpen = false
                            runCatching { cameraLauncher.launch(null) }
                                .onFailure { state.showToast("无法打开相机") }
                        },
                        onPickPhoto = {
                            state.plusDrawerOpen = false
                            runCatching {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            }.onFailure { state.showToast("无法打开相册") }
                        },
                        onPickFile = {
                            state.plusDrawerOpen = false
                            runCatching { filePickerLauncher.launch(arrayOf("*/*")) }
                                .onFailure { state.showToast("无法打开文件选择器") }
                        },
                    )
                }
            }
        }

        // Full-Screen Pure-Compose Markdown Block Editor for Living Summary
        val detail = state.expandedSummary
        if (detail != null) {
            SummaryEditorOverlay(
                item = detail,
                channelName = state.channelNameOf(detail.channelId),
                onSave = { title, markdown -> state.updateSummary(detail.id, title, markdown) },
                onPinToggle = { state.toggleSummaryPin(detail.id) },
                onQuote = { state.quoteSummaryToChat(detail) },
                onDelete = { state.deleteSummary(detail.id) },
                onDismiss = { state.expandedSummary = null },
            )
        }

        // Direct Human-to-Worker Todo Task Detail & Reply Sheet
        val taskDetail = state.expandedTask
        if (taskDetail != null) {
            TaskDetailOverlay(
                task = taskDetail,
                channelName = state.channelNameOf(taskDetail.channelId),
                onReply = { reply ->
                    state.replyToTask(taskDetail.id, reply)
                    state.expandedTask = null
                },
                onStop = {
                    state.stopTask(taskDetail.id)
                    state.expandedTask = null
                },
                onDismiss = { state.expandedTask = null },
            )
        }
    }
}

private fun shouldShowTimeDivider(prev: ChatMessage?, current: ChatMessage): Boolean {
    if (current is ChatMessage.AiPlain && current.isPending) return false
    if (current.timestampMs <= 0L) return false
    if (prev == null) return true
    if (prev.timestampMs <= 0L) return false
    if (current.timestampMs - prev.timestampMs >= TIME_DIVIDER_GAP_MS) return true
    return PietoApiClient.isDifferentDay(prev.timestampMs, current.timestampMs)
}

@Composable
private fun TimeDividerPill(label: String) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = c.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Normal,
        )
    }
}

@Composable
private fun TopRightModePill(
    activeTab: HomeTab,
    todoBadge: Int,
    onSelect: (HomeTab) -> Unit,
) {
    val c = LocalPietoColors.current
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(CircleShape)
            .background(c.surfaceCard)
            .border(1.dp, c.hairlineStrong, CircleShape)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ModePillIcon(
            kind = IconKind.ChatBubble,
            selected = activeTab == HomeTab.Chat,
            badgeCount = 0,
            onClick = { onSelect(HomeTab.Chat) },
        )
        ModePillIcon(
            kind = IconKind.Checklist,
            selected = activeTab == HomeTab.Todo,
            badgeCount = todoBadge,
            onClick = { onSelect(HomeTab.Todo) },
        )
        ModePillIcon(
            kind = IconKind.SummaryNote,
            selected = activeTab == HomeTab.Summary,
            badgeCount = 0,
            onClick = { onSelect(HomeTab.Summary) },
        )
    }
}

@Composable
private fun ModePillIcon(
    kind: IconKind,
    selected: Boolean,
    badgeCount: Int,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val bg by animateColorAsState(
        targetValue = if (selected) c.surfaceElevated else Color.Transparent,
        animationSpec = tween(170),
        label = "pill_bg",
    )
    Box(
        modifier = Modifier
            .width(36.dp)
            .height(32.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        PietoIcon(
            kind = kind,
            tint = if (selected) c.textPrimary else c.textMuted,
            size = 16.dp,
            strokeWidth = 1.8.dp,
        )
        if (badgeCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-1).dp, y = 1.dp)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD96D45)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (badgeCount > 9) "9+" else badgeCount.toString(),
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 9.sp,
                        lineHeight = 9.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                )
            }
        }
    }
}

@Composable
private fun TodoBoardView(state: PietoUiState) {
    val c = LocalPietoColors.current
    val attention = state.visibleTasks.filter {
        it.rawStatus == "needs_input" || it.rawStatus == "ready" || it.rawStatus == "failed"
    }
    val running = state.visibleTasks.filter {
        it.rawStatus == "working" || it.rawStatus == "queued"
    }
    val stopped = state.visibleTasks.filter { it.rawStatus == "stopped" }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 110.dp, bottom = 98.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!state.currentChannel.isRoot) {
                item(key = "todo_scope") {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF16181D))
                            .border(1.dp, Color(0xFF252830), CircleShape)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(state.currentChannel.iconTint),
                        )
                        Text("仅显示「${state.currentChannel.name}」频道的后台任务", color = Color(0xFFB5BDCB), fontSize = 11.5.sp)
                    }
                }
            }

            if (attention.isNotEmpty()) {
                item(key = "todo_hdr_attn") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("等你处理", color = Color.White, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Text("${attention.size}", color = c.textMuted, fontSize = 13.sp)
                    }
                }
                items(attention, key = { it.id }) { task ->
                    TodoTaskCard(
                        task = task,
                        channelName = state.channelNameOf(task.channelId),
                        onClick = { state.expandedTask = task },
                    )
                }
            }

            if (running.isNotEmpty()) {
                item(key = "todo_hdr_run") {
                    if (attention.isNotEmpty()) Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("后台执行中", color = Color(0xFFD4D4D8), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${running.size}", color = c.textMuted, fontSize = 13.sp)
                    }
                }
                items(running, key = { it.id }) { task ->
                    TodoTaskCard(
                        task = task,
                        channelName = state.channelNameOf(task.channelId),
                        onClick = { state.expandedTask = task },
                    )
                }
            }

            if (attention.isEmpty() && running.isEmpty()) {
                item(key = "todo_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xFF14161A))
                            .border(1.dp, Color(0xFF23262F), RoundedCornerShape(20.dp))
                            .padding(vertical = 38.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("当前没有待处理的后台任务，在下方可直接派一个", color = c.textMuted, fontSize = 12.5.sp)
                    }
                }
            }

            if (stopped.isNotEmpty()) {
                item(key = "todo_hdr_done") {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("已停止", color = c.textMuted, fontSize = 13.5.sp)
                        Text("${stopped.size}", color = c.textMuted, fontSize = 12.sp)
                    }
                }
                items(stopped, key = { it.id }) { task ->
                    TodoTaskCard(
                        task = task,
                        channelName = state.channelNameOf(task.channelId),
                        onClick = { state.expandedTask = task },
                    )
                }
            }
        }

        // Bottom "添加任务…" pill (dispatches directly to a background Worker)
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.35f to Color.Black.copy(alpha = 0.92f),
                        1f to Color.Black,
                    ),
                )
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(c.inputPill)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PietoTextField(
                    value = state.newTaskText,
                    onValueChange = { state.newTaskText = it },
                    placeholder = "添加后台任务…",
                    fontSize = 14.5.sp,
                    lineHeight = 20.sp,
                    placeholderColor = c.textPlaceholder,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { state.dispatchNewTodoTask() }),
                    modifier = Modifier.weight(1f),
                )
                if (state.newTaskText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(c.accent.primary)
                            .clickable { state.dispatchNewTodoTask() },
                        contentAlignment = Alignment.Center,
                    ) {
                        PietoIcon(IconKind.SendUp, tint = Color.White, size = 15.dp, strokeWidth = 2.2.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoTaskCard(
    task: ActiveTaskItem,
    channelName: String,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val toneColor = when (task.tone) {
        TaskTone.Amber -> c.amber
        TaskTone.Emerald -> c.emerald
        TaskTone.Blue -> c.accent.light
        TaskTone.Rose -> c.redDot
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (task.done) 0.55f else 1f)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF14161A))
            .border(1.dp, Color(0xFF23262F), RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 15.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .border(2.dp, toneColor, CircleShape),
        )

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = task.title,
                    color = Color(0xFFF1F3F7),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (task.done) TextDecoration.LineThrough else TextDecoration.None,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(task.updatedLabel, color = c.textMuted, fontSize = 11.sp)
            }

            val detailLine = task.questionText
                ?: task.latestReport.ifBlank { "来源：$channelName · 点击查看或补充指示" }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = task.statusLabel,
                    color = toneColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text("·", color = c.textMuted, fontSize = 12.sp)
                Text(
                    text = detailLine,
                    color = c.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TaskDetailOverlay(
    task: ActiveTaskItem,
    channelName: String,
    onReply: (String) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPietoColors.current
    var replyText by remember(task.id) { mutableStateOf("") }
    val toneColor = when (task.tone) {
        TaskTone.Amber -> c.amber
        TaskTone.Emerald -> c.emerald
        TaskTone.Blue -> c.accent.light
        TaskTone.Rose -> c.redDot
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.72f))
            .imePadding()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .padding(16.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFF15171C))
                .border(1.dp, Color(0xFF262A34), RoundedCornerShape(24.dp))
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
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(task.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(task.statusLabel, color = toneColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("· $channelName · ${task.updatedLabel}", color = c.textMuted, fontSize = 12.sp)
                    }
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF20232B))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Close, tint = c.textSecondary, size = 12.dp)
                }
            }

            if (task.latestReport.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF101216))
                        .padding(12.dp),
                ) {
                    MarkdownBubbleText(
                        markdown = task.latestReport,
                        textColor = Color(0xFFE4E7EE),
                    )
                }
            }

            if (!task.questionText.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF221C14))
                        .border(1.dp, c.amber.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Worker 正在等你拍板：", color = c.amber, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                    Text(task.questionText, color = Color.White, fontSize = 13.5.sp, lineHeight = 19.sp)
                    if (task.questionOptions.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            task.questionOptions.forEach { opt ->
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(c.accent.primary)
                                        .clickable { onReply(opt) }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(opt, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }
                }
            }

            if (task.rawStatus != "stopped") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF101216))
                        .border(1.dp, Color(0xFF2A2E38), RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PietoTextField(
                        value = replyText,
                        onValueChange = { replyText = it },
                        placeholder = "直接回复此 Worker（不打扰主聊天）",
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (replyText.isNotBlank()) onReply(replyText) }),
                        modifier = Modifier.weight(1f),
                    )
                    if (replyText.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(c.accent.primary)
                                .clickable { onReply(replyText) },
                            contentAlignment = Alignment.Center,
                        ) {
                            PietoIcon(IconKind.SendUp, tint = Color.White, size = 13.dp, strokeWidth = 2.2.dp)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        text = "停止此任务",
                        color = Color(0xFFD06A6A),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onStop() }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PlusDrawerGrid(
    state: PietoUiState,
    onPickCamera: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PlusTile(
            label = "相机",
            icon = IconKind.Camera,
            modifier = Modifier.weight(1f),
            onClick = onPickCamera,
        )
        PlusTile(
            label = "相册",
            icon = IconKind.Album,
            modifier = Modifier.weight(1f),
            onClick = onPickPhoto,
        )
        PlusTile(
            label = "文件",
            icon = IconKind.FileClip,
            modifier = Modifier.weight(1f),
            onClick = onPickFile,
        )
        PlusTile(
            label = if (state.readAloudOn) "朗读已开" else "启用朗读",
            icon = if (state.readAloudOn) IconKind.Volume else IconKind.VolumeOff,
            active = state.readAloudOn,
            modifier = Modifier.weight(1f),
            onClick = { state.toggleReadAloud() },
        )
    }
}

@Composable
private fun PlusTile(
    label: String,
    icon: IconKind,
    active: Boolean = false,
    disabled: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    val bg = if (active) c.emeraldTint else c.surfaceCard
    val tint = when {
        disabled -> c.textMuted
        active -> c.emerald
        else -> c.textPrimary
    }
    val labelColor = when {
        disabled -> c.textMuted
        active -> c.emerald
        else -> c.textPrimary
    }
    Column(
        modifier = modifier
            .alpha(if (disabled) 0.45f else 1f)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(vertical = 15.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PietoIcon(kind = icon, tint = tint, size = 22.dp)
        Text(text = label, color = labelColor, fontSize = 11.5.sp, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(
    msg: ChatMessage,
    state: PietoUiState,
    onLongPress: () -> Unit,
) {
    val c = LocalPietoColors.current
    val replyTarget = msg.replyToMessageId?.let { state.findMessageById(it) }

    when (msg) {
        is ChatMessage.User -> {
            val quoteText = replyTarget?.previewText()?.take(48) ?: msg.quote
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 304.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Brush.verticalGradient(listOf(c.accent.userTop, c.accent.userBottom)))
                        .combinedClickable(onClick = {}, onLongClick = onLongPress)
                        .padding(horizontal = 15.dp, vertical = 11.dp),
                ) {
                    if (!quoteText.isNullOrBlank()) {
                        ClickableQuoteStrip(
                            text = quoteText,
                            isUserBubble = true,
                            clickable = msg.replyToMessageId != null,
                            onClick = { msg.replyToMessageId?.let { state.jumpToMessage(it) } },
                        )
                    }
                    if (msg.segments.isNotEmpty()) {
                        InlineSegmentsBubbleContent(
                            segments = msg.segments,
                            textColor = Color.White,
                        )
                    } else {
                        Text(
                            text = msg.text,
                            color = Color.White,
                            fontSize = 15.sp,
                            lineHeight = 23.sp,
                        )
                    }
                }
            }
        }

        is ChatMessage.AiPlain -> {
            if (msg.isPending) {
                PendingBreathingBubble()
                return
            }

            val quoteText = replyTarget?.previewText()?.take(48) ?: msg.quote
            val hasPhoneCard = msg.cardType == "phone_live" && !msg.phoneTaskId.isNullOrBlank()
            val hasRichBlock = hasPhoneCard ||
                msg.text.contains("```") ||
                msg.text.contains("|---") ||
                msg.text.contains("| ---") ||
                msg.artifacts.isNotEmpty()

            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Column(
                    modifier = Modifier
                        .widthIn(max = if (hasRichBlock) 336.dp else 312.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(c.aiBubble)
                        .combinedClickable(onClick = {}, onLongClick = onLongPress)
                        .padding(horizontal = 15.dp, vertical = 11.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    if (!quoteText.isNullOrBlank()) {
                        ClickableQuoteStrip(
                            text = quoteText,
                            isUserBubble = false,
                            clickable = msg.replyToMessageId != null,
                            onClick = { msg.replyToMessageId?.let { state.jumpToMessage(it) } },
                        )
                    }

                    if (!msg.fromTaskId.isNullOrBlank() && !msg.taskTitle.isNullOrBlank()) {
                        Text(
                            text = "后台交付 · ${msg.taskTitle}",
                            color = c.accent.light,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    if (msg.text.isNotBlank()) {
                        MarkdownBubbleText(
                            markdown = msg.text,
                            textColor = c.textBubble,
                        )
                    }

                    // Delivered file artifacts
                    if (msg.artifacts.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            msg.artifacts.forEach { artifactPath ->
                                val fileName = artifactPath.substringAfterLast('/').ifBlank { artifactPath }
                                FileCardView(
                                    name = fileName,
                                    uri = artifactPath,
                                )
                            }
                        }
                    }

                    // Embedded Live Phone Control Card (pinned inside AI reply bubble, scrolls with chat)
                    if (hasPhoneCard) {
                        val taskId = msg.phoneTaskId!!
                        val phoneState = state.phoneLiveStates[taskId]
                        PhoneLiveBubbleCard(
                            taskId = taskId,
                            liveState = phoneState,
                            api = state.api,
                            onConfirm = { promptId, allow ->
                                state.confirmPhonePrompt(taskId, promptId, allow)
                            },
                            onResume = {
                                state.resumePhoneHandoff(taskId)
                            },
                            onStop = {
                                state.stopPhoneTask(taskId)
                            },
                        )

                        // Inline approval bar if a general DSH approval targets this same phoneTaskId
                        val matchedApproval = state.pendingApprovals.firstOrNull { it.taskId == taskId }
                        if (matchedApproval != null) {
                            AgentApprovalDockCard(
                                approval = matchedApproval,
                                totalCount = 1,
                                onApprove = { state.respondApproval(matchedApproval.id, approved = true) },
                                onReject = { state.respondApproval(matchedApproval.id, approved = false) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentApprovalDockCard(
    approval: PendingApprovalItem,
    totalCount: Int,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val c = LocalPietoColors.current
    val headline = approval.title.ifBlank {
        if (approval.toolName.isNotBlank()) "确认执行 ${approval.toolName}" else "Agent 请求操作确认"
    }
    val detail = listOf(approval.description, approval.reason, approval.argsPreview)
        .firstOrNull { it.isNotBlank() }
        .orEmpty()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF211A10))
            .border(1.1.dp, c.amber.copy(alpha = 0.58f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(c.amber),
                )
                Text(
                    text = headline,
                    color = Color(0xFFFFEDC8),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (approval.toolName.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFF332818))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = approval.toolName,
                            color = c.amber,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
                if (totalCount > 1) {
                    Text(
                        text = "1/$totalCount",
                        color = Color(0xFFCBB894),
                        fontSize = 10.5.sp,
                    )
                }
            }
        }

        if (detail.isNotBlank()) {
            Text(
                text = detail,
                color = Color(0xFFE6D8BE),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.amber)
                    .clickable { onApprove() }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "允许",
                    color = Color(0xFF1A1205),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF2D261F))
                    .border(0.8.dp, Color(0xFF4D4236), RoundedCornerShape(10.dp))
                    .clickable { onReject() }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "拒绝",
                    color = Color(0xFFE5DFD5),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ClickableQuoteStrip(
    text: String,
    isUserBubble: Boolean,
    clickable: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = if (isUserBubble) 0.22f else 0.28f))
            .then(if (clickable) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(12.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = if (isUserBubble) 0.65f else 0.45f)),
        )
        Text(
            text = text,
            color = Color.White.copy(alpha = if (isUserBubble) 0.78f else 0.68f),
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 极简回复占位气泡：柔和三点呼吸动画，无任何思考链噪音。
 */
@Composable
private fun PendingBreathingBubble() {
    val c = LocalPietoColors.current
    val transition = rememberInfiniteTransition(label = "ai_breathing")
    val a1 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "dot1",
    )
    val a2 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650, delayMillis = 180), RepeatMode.Reverse),
        label = "dot2",
    )
    val a3 by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(650, delayMillis = 360), RepeatMode.Reverse),
        label = "dot3",
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(22.dp))
                .background(c.aiBubble)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(a1, a2, a3).forEach { alpha ->
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .alpha(alpha)
                        .clip(CircleShape)
                        .background(Color(0xFFC5CCD9)),
                )
            }
        }
    }
}
