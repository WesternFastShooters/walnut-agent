package ai.pieto.app.ui.settings

import ai.pieto.app.ambient.AmbientModelManager
import ai.pieto.app.ambient.KnownVoiceprint
import ai.pieto.app.ambient.ModelDownloadState
import ai.pieto.app.ambient.PendingVoiceprint
import ai.pieto.app.ambient.VoiceEnrollmentDialog
import ai.pieto.app.ambient.VoiceprintAudioPlayer
import ai.pieto.app.ambient.VoiceprintPlaybackState
import ai.pieto.app.ambient.VoiceprintStore
import ai.pieto.app.i18n.LocalPietoStrings
import ai.pieto.app.settings.PietoAmbientAudioService
import ai.pieto.app.settings.PietoAppLinkStore
import ai.pieto.app.ui.components.HairlineDivider
import ai.pieto.app.ui.components.PietoTextField
import ai.pieto.app.ui.components.SectionLabel
import ai.pieto.app.ui.components.SubpageTopBar
import ai.pieto.app.ui.components.TonalGroupCard
import ai.pieto.app.ui.model.PietoUiState
import ai.pieto.app.ui.theme.LocalPietoColors
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class PendingManualEnroll(
    val name: String,
    val note: String,
)

@Composable
internal fun VoiceprintManagementPage(state: PietoUiState) {
    val s = LocalPietoStrings.current
    Column(modifier = Modifier.fillMaxSize()) {
        SubpageTopBar(title = s.voiceprintManageTitle, onBack = { state.popSubpage() })
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
        ) {
            VoiceprintManagementSection(state = state)
        }
    }
}

@Composable
internal fun VoiceprintManagementSection(
    state: PietoUiState,
    sharedModelManager: AmbientModelManager? = null,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val modelManager = sharedModelManager ?: remember(context) { AmbientModelManager(context) }
    val store = remember(modelManager) { modelManager.voiceprintStore }
    val modelDownloadState by modelManager.downloadState.collectAsState()
    val storeRevision by VoiceprintStore.revision.collectAsState()
    val audioPlayer = remember { VoiceprintAudioPlayer() }
    val playbackState by audioPlayer.playbackState.collectAsState()

    var hasUserVoiceprint by remember { mutableStateOf(false) }
    var hasUserSample by remember { mutableStateOf(false) }
    var knownList by remember { mutableStateOf<List<KnownVoiceprint>>(emptyList()) }
    var pendingList by remember { mutableStateOf<List<PendingVoiceprint>>(emptyList()) }

    // Dialog states
    var showEnrollUserDialog by remember { mutableStateOf(false) }
    var showAddKnownMetaDialog by remember { mutableStateOf(false) }
    var pendingManualEnroll by remember { mutableStateOf<PendingManualEnroll?>(null) }
    var editingKnown by remember { mutableStateOf<KnownVoiceprint?>(null) }
    var deletingKnown by remember { mutableStateOf<KnownVoiceprint?>(null) }
    var claimingPending by remember { mutableStateOf<PendingVoiceprint?>(null) }

    // Pending action after mic permission granted
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun refreshStore() {
        scope.launch {
            val snap = withContext(Dispatchers.IO) {
                QuadSnapshot(
                    hasUser = store.hasUserVoiceprint(),
                    hasUserAudio = store.hasUserSampleAudio(),
                    known = store.listKnown(),
                    pending = store.listPending(),
                )
            }
            hasUserVoiceprint = snap.hasUser
            hasUserSample = snap.hasUserAudio
            knownList = snap.known
            pendingList = snap.pending
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted || PietoAppLinkStore.hasAudioPermission(context)) {
            pendingMicAction?.invoke()
        } else {
            state.showToast(s.listenToastMicDenied)
        }
        pendingMicAction = null
    }

    fun requireMicAndModel(action: () -> Unit) {
        if (modelDownloadState !is ModelDownloadState.Ready) {
            state.showToast(s.voiceprintModelNotReadyHint)
            return
        }
        if (PietoAppLinkStore.hasAudioPermission(context)) {
            action()
        } else {
            pendingMicAction = action
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(Unit) {
        if (modelManager.hasBundledModels() &&
            (!modelManager.isVadModelReady() || !modelManager.isSpeakerModelReady() || !modelManager.isAsrModelReady())
        ) {
            modelManager.ensureBundledModelsReady()
        }
    }

    LaunchedEffect(storeRevision) {
        refreshStore()
    }

    DisposableEffect(audioPlayer) {
        onDispose { audioPlayer.release() }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
            // 离线语音模型准备/下载进度提示（就绪前清晰展示 loading + 进度条，不让用户干点「录入」吃闭门羹）
            when (val dl = modelDownloadState) {
                is ModelDownloadState.Downloading -> {
                    val label = if (dl.currentFile.startsWith("正在")) {
                        "${dl.currentFile}（${dl.percent}%）"
                    } else {
                        s.ambientModelPreparing(dl.currentFile, dl.percent)
                    }
                    TonalGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 1.8.dp,
                                    color = c.accent.primary,
                                    trackColor = c.accent.primary.copy(alpha = 0.2f),
                                )
                                Text(
                                    text = label,
                                    color = c.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (dl.percent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = c.accent.primary,
                                trackColor = c.background,
                            )
                        }
                    }
                }
                is ModelDownloadState.Error -> {
                    TonalGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = dl.message,
                                color = c.textSecondary,
                                fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f),
                            )
                            VoiceprintPillButton(
                                text = "重试",
                                accent = true,
                                onClick = {
                                    scope.launch {
                                        if (modelManager.hasBundledModels()) {
                                            modelManager.ensureBundledModelsReady()
                                        } else {
                                            modelManager.downloadDefaultModels(allowMetered = false)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                is ModelDownloadState.NotDownloaded, is ModelDownloadState.Ready -> Unit
            }

            // 1. 我的声纹
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.voiceprintSectionMe)
                TonalGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = s.voiceprintMeLabel,
                                    color = c.textPrimary,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (hasUserVoiceprint) s.voiceprintMeRecorded else s.voiceprintMeNotRecorded,
                                    color = c.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            if (hasUserSample) {
                                val isActiveMe = playbackState.activeId == "__me__"
                                VoiceprintPillButton(
                                    text = if (isActiveMe) "■ ${s.voiceprintStopSample}" else "▶ ${s.voiceprintPlaySample}",
                                    accent = isActiveMe,
                                    onClick = { audioPlayer.toggle("__me__", store.userSampleFile) },
                                )
                            }
                            val preparingPct = (modelDownloadState as? ModelDownloadState.Downloading)?.percent
                            VoiceprintPillButton(
                                text = when {
                                    preparingPct != null -> "准备中 $preparingPct%"
                                    hasUserVoiceprint -> s.voiceprintRerecordAction
                                    else -> s.voiceprintRecordAction
                                },
                                accent = !hasUserVoiceprint && preparingPct == null,
                                onClick = {
                                    audioPlayer.stop()
                                    requireMicAndModel { showEnrollUserDialog = true }
                                },
                            )
                        }
                        VoiceprintInlinePlayer(
                            visible = playbackState.activeId == "__me__",
                            playbackState = playbackState,
                            onTogglePlayPause = { audioPlayer.togglePlayPause() },
                            onSeekTo = { audioPlayer.seekTo(it) },
                            onStop = { audioPlayer.stop() },
                        )
                    }
                }
            }

            // 2. 已认识的人
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionLabel(s.voiceprintSectionKnown)
                    Text(
                        text = s.voiceprintAddKnown,
                        color = c.accent.primary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                audioPlayer.stop()
                                requireMicAndModel { showAddKnownMetaDialog = true }
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                TonalGroupCard {
                    if (knownList.isEmpty()) {
                        Text(
                            text = s.voiceprintKnownEmpty,
                            color = c.textMuted,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    } else {
                        knownList.forEachIndexed { idx, item ->
                            if (idx > 0) HairlineDivider()
                            KnownVoiceprintRow(
                                item = item,
                                isActive = playbackState.activeId == item.id,
                                playbackState = playbackState,
                                onTogglePlay = {
                                    audioPlayer.toggle(item.id, store.knownSampleFile(item.id))
                                },
                                onTogglePlayPause = { audioPlayer.togglePlayPause() },
                                onSeekTo = { audioPlayer.seekTo(it) },
                                onStop = { audioPlayer.stop() },
                                onEdit = {
                                    audioPlayer.stop()
                                    editingKnown = item
                                },
                                onDelete = {
                                    audioPlayer.stop()
                                    deletingKnown = item
                                },
                            )
                        }
                    }
                }
            }

            // 3. 最近听到 · 待认领（24小时内）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionLabel(s.voiceprintSectionPending)
                TonalGroupCard {
                    if (pendingList.isEmpty()) {
                        Text(
                            text = s.voiceprintPendingEmpty,
                            color = c.textMuted,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    } else {
                        pendingList.forEachIndexed { idx, item ->
                            if (idx > 0) HairlineDivider()
                            PendingVoiceprintRow(
                                item = item,
                                isActive = playbackState.activeId == item.id,
                                playbackState = playbackState,
                                onTogglePlay = {
                                    audioPlayer.toggle(item.id, store.pendingSampleFile(item.id))
                                },
                                onTogglePlayPause = { audioPlayer.togglePlayPause() },
                                onSeekTo = { audioPlayer.seekTo(it) },
                                onStop = { audioPlayer.stop() },
                                onClaim = {
                                    audioPlayer.stop()
                                    claimingPending = item
                                },
                                onIgnore = {
                                    audioPlayer.stop()
                                    scope.launch {
                                        withContext(Dispatchers.IO) { store.deletePending(item.id) }
                                        refreshStore()
                                    }
                                },
                            )
                        }
                    }
                }
            }
    }

    // 录入本人声纹弹窗
    if (showEnrollUserDialog) {
        VoiceEnrollmentDialog(
            modelManager = modelManager,
            onCompleted = {
                showEnrollUserDialog = false
                PietoAmbientAudioService.notifyVoiceprintUpdated(context)
                state.showToast(s.toastVoiceprintSaved)
                refreshStore()
            },
            onDismiss = { showEnrollUserDialog = false },
        )
    }

    // 手动添加熟人：第 1 步（填写姓名与备注）
    if (showAddKnownMetaDialog) {
        VoiceprintNameNoteDialog(
            title = s.voiceprintAddKnownDialogTitle,
            initialName = "",
            initialNote = "",
            confirmLabel = s.voiceprintNextRecord,
            onConfirm = { name, note ->
                showAddKnownMetaDialog = false
                pendingManualEnroll = PendingManualEnroll(name = name, note = note)
            },
            onDismiss = { showAddKnownMetaDialog = false },
        )
    }

    // 手动添加熟人：第 2 步（录制声纹）
    val manualTarget = pendingManualEnroll
    if (manualTarget != null) {
        VoiceEnrollmentDialog(
            modelManager = modelManager,
            targetPersonName = manualTarget.name,
            onResult = { emb, pcm ->
                store.addKnown(
                    name = manualTarget.name,
                    note = manualTarget.note,
                    embedding = emb,
                    samplePcm = pcm,
                    sampleRate = 16_000,
                )
            },
            onCompleted = {
                pendingManualEnroll = null
                PietoAmbientAudioService.notifyVoiceprintUpdated(context)
                state.showToast(s.voiceprintToastSaved)
                refreshStore()
            },
            onDismiss = { pendingManualEnroll = null },
        )
    }

    // 编辑熟人姓名/备注
    val editingTarget = editingKnown
    if (editingTarget != null) {
        VoiceprintNameNoteDialog(
            title = s.voiceprintEditDialogTitle,
            initialName = editingTarget.name,
            initialNote = editingTarget.note,
            confirmLabel = s.voiceprintSaveAction,
            onConfirm = { name, note ->
                editingKnown = null
                scope.launch {
                    withContext(Dispatchers.IO) {
                        store.updateKnown(editingTarget.id, name = name, note = note)
                    }
                    PietoAmbientAudioService.notifyVoiceprintUpdated(context)
                    state.showToast(s.voiceprintToastSaved)
                    refreshStore()
                }
            },
            onDismiss = { editingKnown = null },
        )
    }

    // 删除熟人二次确认
    val deletingTarget = deletingKnown
    if (deletingTarget != null) {
        AlertDialog(
            onDismissRequest = { deletingKnown = null },
            containerColor = c.surfaceCard,
            titleContentColor = c.textPrimary,
            textContentColor = c.textSecondary,
            title = { Text(s.voiceprintDeleteConfirmTitle) },
            text = { Text(s.voiceprintDeleteConfirmBody(deletingTarget.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingKnown = null
                        scope.launch {
                            withContext(Dispatchers.IO) { store.deleteKnown(deletingTarget.id) }
                            PietoAmbientAudioService.notifyVoiceprintUpdated(context)
                            state.showToast(s.voiceprintToastDeleted)
                            refreshStore()
                        }
                    },
                ) {
                    Text(s.delete, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingKnown = null }) {
                    Text(s.cancel, color = c.textSecondary)
                }
            },
        )
    }

    // 待认领声音 -> 命名入库
    val claimingTarget = claimingPending
    if (claimingTarget != null) {
        VoiceprintNameNoteDialog(
            title = s.voiceprintClaimDialogTitle,
            initialName = "",
            initialNote = "",
            confirmLabel = s.voiceprintSaveAction,
            onConfirm = { name, note ->
                claimingPending = null
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        store.claimPending(claimingTarget.id, name = name, note = note)
                    }
                    if (saved != null) {
                        PietoAmbientAudioService.notifyVoiceprintUpdated(context)
                        state.showToast(s.voiceprintToastClaimed(saved.name))
                        refreshStore()
                    }
                }
            },
            onDismiss = { claimingPending = null },
        )
    }
}

private data class QuadSnapshot(
    val hasUser: Boolean,
    val hasUserAudio: Boolean,
    val known: List<KnownVoiceprint>,
    val pending: List<PendingVoiceprint>,
)

@Composable
private fun KnownVoiceprintRow(
    item: KnownVoiceprint,
    isActive: Boolean,
    playbackState: VoiceprintPlaybackState,
    onTogglePlay: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onStop: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.name,
                    color = c.textPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.note.isNotBlank()) {
                    Text(
                        text = item.note,
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (item.hasSampleAudio) {
                VoiceprintPillButton(
                    text = if (isActive) "■ ${s.voiceprintStopSample}" else "▶ ${s.voiceprintPlaySample}",
                    accent = isActive,
                    onClick = onTogglePlay,
                )
            }
        }
        VoiceprintInlinePlayer(
            visible = isActive,
            playbackState = playbackState,
            onTogglePlayPause = onTogglePlayPause,
            onSeekTo = onSeekTo,
            onStop = onStop,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = s.voiceprintEditAction,
                color = c.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onEdit() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Text(
                text = s.delete,
                color = c.danger,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onDelete() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun PendingVoiceprintRow(
    item: PendingVoiceprint,
    isActive: Boolean,
    playbackState: VoiceprintPlaybackState,
    onTogglePlay: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onStop: () -> Unit,
    onClaim: () -> Unit,
    onIgnore: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    val timeLabel = remember(item.lastSeenMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(item.lastSeenMs))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "${s.voiceprintPendingSpeaker(item.clusterLabel)} · $timeLabel",
                    color = c.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (item.sampleText.isNotBlank()) {
                    Text(
                        text = "“${item.sampleText}”",
                        color = c.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (item.hasSampleAudio) {
                VoiceprintPillButton(
                    text = if (isActive) "■ ${s.voiceprintStopSample}" else "▶ ${s.voiceprintPlaySample}",
                    accent = isActive,
                    onClick = onTogglePlay,
                )
            }
        }
        VoiceprintInlinePlayer(
            visible = isActive,
            playbackState = playbackState,
            onTogglePlayPause = onTogglePlayPause,
            onSeekTo = onSeekTo,
            onStop = onStop,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = s.voiceprintIgnoreAction,
                color = c.textMuted,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onIgnore() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            VoiceprintPillButton(
                text = s.voiceprintClaimAction,
                accent = true,
                onClick = onClaim,
            )
        }
    }
}

@Composable
private fun VoiceprintInlinePlayer(
    visible: Boolean,
    playbackState: VoiceprintPlaybackState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onStop: () -> Unit,
) {
    val c = LocalPietoColors.current
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        var draggingProgress by remember(playbackState.activeId) { mutableStateOf<Float?>(null) }
        val durationMs = playbackState.durationMs.coerceAtLeast(0)
        val sliderValue = draggingProgress ?: playbackState.progress
        val displayPositionMs = if (draggingProgress != null) {
            (draggingProgress!! * durationMs).roundToInt().coerceIn(0, durationMs)
        } else {
            playbackState.positionMs.coerceIn(0, durationMs.coerceAtLeast(playbackState.positionMs))
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(c.background)
                .border(1.dp, c.accent.primary.copy(alpha = 0.28f), RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(c.accent.primary.copy(alpha = 0.16f))
                    .clickable { onTogglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (playbackState.isPlaying) "❚❚" else "▶",
                    color = c.accent.primary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Slider(
                value = sliderValue,
                onValueChange = { next -> draggingProgress = next.coerceIn(0f, 1f) },
                onValueChangeFinished = {
                    val target = draggingProgress
                    draggingProgress = null
                    if (target != null && durationMs > 0) {
                        onSeekTo((target * durationMs).roundToInt())
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp),
                colors = SliderDefaults.colors(
                    thumbColor = c.accent.primary,
                    activeTrackColor = c.accent.primary,
                    inactiveTrackColor = c.hairlineStrong,
                ),
            )
            Text(
                text = formatPlaybackTimePair(displayPositionMs, durationMs),
                color = c.textSecondary,
                fontSize = 11.sp,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Text(
                text = "✕",
                color = c.textMuted,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onStop() }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

private fun formatPlaybackTimePair(positionMs: Int, durationMs: Int): String {
    val totalSec = if (durationMs > 0) ((durationMs + 500) / 1000).coerceAtLeast(1) else 0
    val currentSec = (positionMs / 1000).coerceIn(0, totalSec.coerceAtLeast(0))
    return "${formatSeconds(currentSec)} / ${formatSeconds(totalSec)}"
}

private fun formatSeconds(sec: Int): String {
    val m = sec / 60
    val s = sec % 60
    return "%d:%02d".format(Locale.US, m, s)
}

@Composable
private fun VoiceprintPillButton(
    text: String,
    accent: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalPietoColors.current
    Text(
        text = text,
        color = if (accent) c.accent.primary else c.textSecondary,
        fontSize = 12.sp,
        fontWeight = if (accent) FontWeight.Medium else FontWeight.Normal,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (accent) c.accent.primary.copy(alpha = 0.14f) else c.background)
            .border(
                1.dp,
                if (accent) c.accent.primary.copy(alpha = 0.35f) else c.hairline,
                RoundedCornerShape(8.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@Composable
private fun VoiceprintNameNoteDialog(
    title: String,
    initialName: String,
    initialNote: String,
    confirmLabel: String,
    onConfirm: (name: String, note: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current
    var name by remember { mutableStateOf(initialName) }
    var note by remember { mutableStateOf(initialNote) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surfaceCard,
        titleContentColor = c.textPrimary,
        textContentColor = c.textSecondary,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(s.voiceprintNameLabel, color = c.textSecondary, fontSize = 12.sp)
                PietoTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = s.voiceprintNamePlaceholder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.inputPill)
                        .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
                Spacer(Modifier.height(2.dp))
                Text(s.voiceprintNoteLabel, color = c.textSecondary, fontSize = 12.sp)
                PietoTextField(
                    value = note,
                    onValueChange = { note = it },
                    placeholder = s.voiceprintNotePlaceholder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.inputPill)
                        .border(1.dp, c.hairlineStrong, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.trim().isNotEmpty(),
                onClick = { onConfirm(name.trim(), note.trim()) },
            ) {
                Text(
                    text = confirmLabel,
                    color = if (name.trim().isNotEmpty()) c.accent.primary else c.textMuted,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(s.cancel, color = c.textSecondary)
            }
        },
    )
}
