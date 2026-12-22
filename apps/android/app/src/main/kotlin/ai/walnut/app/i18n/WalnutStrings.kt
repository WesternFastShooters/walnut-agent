package ai.walnut.app.i18n

import ai.walnut.app.ambient.AmbientRuntimeState
import ai.walnut.app.settings.ThemeMode
import ai.walnut.app.ui.theme.AccentOption
import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 界面实时多语言文案表（支持 简体中文 / 繁體中文 / English），
 * 通过 LocalWalnutStrings 注入，切换语言后整套 UI 立即生效无需重启。
 */
@Immutable
interface WalnutStrings {
    val appName: String
    val tabChat: String
    val tabTodo: String
    val tabSummary: String
    val drawerChannels: String
    val drawerNewChannel: String
    val drawerSearchPlaceholder: String
    val drawerSettings: String
    // Settings Home
    val settingsTitle: String
    val sectionEngine: String
    val engineApiKey: String
    val engineStatusLive: String
    val engineStatusUnconfigured: String
    val engineStatusBooting: String
    val engineStatusOffline: String
    val apiKeyPlaceholder: String
    val cancel: String
    val saveAndRestartEngine: String
    val toastApiKeySaved: String
    val toastApiKeyCleared: String
    val toastApiKeyRequired: String
    val engineAgentUsage: String
    val engineAgentUsageDetail: (String) -> String
    val engineUsageAndBalance: String
    val usageSheetTitle: String
    val usageSectionContext: String
    val usageContextWaiting: String
    val usageContextNearFull: String
    val usageSectionToday: String
    val usageStatInput: String
    val usageStatOutput: String
    val usageStatCacheHit: String
    val usageTodaySummary: (Int, String) -> String
    val usageInputIncludesCache: String
    val usageSectionBalance: String
    val balancePrefix: String
    val balancePaid: (String) -> String
    val balanceGranted: (String) -> String
    val balanceLowTag: String
    val balanceUnavailableTag: String
    val balanceTopUp: String
    val balanceKeyRequired: String
    val balanceInvalidKey: String
    val balanceInvalidKeyShort: String
    val balanceChecking: String
    val balanceCheckFailed: String
    val balanceAlertLabel: String
    val balanceAlertOff: String
    val balanceAlertBelow: (String) -> String
    val balanceBannerRemaining: (String) -> String
    val balanceBannerDepleted: String
    val balanceBannerTopUpHint: String
    val balanceOpenBrowserFailed: String
    val sectionSmartPrivacy: String
    val listenTitle: String
    val crossAppTitle: String
    val sectionEmbodiment: String
    val ambientTitle: String
    val ambientSummaryOff: String
    val sectionGeneral: String
    val remindersTitle: String
    val appearanceTitle: String
    val backupTitle: String
    val backupValueHint: String
    // Listen Capability Page
    val listenSummaryAllOff: String
    val listenSummaryAllOn: (Int) -> String
    val listenSummaryCount: (Int) -> String
    val listenAllowedRatio: (Int, Int) -> String
    val listenEnableAll: String
    val listenDisableAll: String
    val listenSearchPlaceholder: String
    val listenPageIntro: String
    val listenSmsName: String
    val listenSmsTag: String
    val listenSmsTip: String
    val listenAmbientName: String
    val listenAmbientTip: String
    val listenSystemSourcesLabel: String
    val listenThirdPartyAppsLabel: String
    val listenLoadingApps: String
    val listenNoThirdPartyApps: String
    val listenNoMatchingApps: String
    val listenNoticeAccessTitle: String
    val listenNoticeAccessBody: String
    val listenGoGrant: String
    val listenToastAllOn: String
    val listenToastAllOff: String
    val listenToastSmsDenied: String
    val appLinkLoadingApps: String
    val appLinkNoAppsFound: String
    val listenToastMicDenied: String
    // Cross-App Operation Page
    val crossAppToggleTitle: String
    val crossAppToggleDesc: String
    val crossAppSummaryOff: String
    val crossAppSummaryOn: String
    val crossAppSummaryNeedGrant: String
    val crossAppSystemAuthLabel: String
    val crossAppSystemReady: String
    val crossAppNeedAuthTitle: String
    val crossAppNeedAuthBody: String
    val crossAppNeedAuthBtn: String
    val crossAppSafetyTitle: String
    val crossAppSafetyRule1: String
    val crossAppSafetyRule2: String
    val crossAppOpenA11yFailed: String
    // Reminders Page & Notification Channels
    val remindersMasterTitle: String
    val remindersMasterDesc: String
    val remindersNightQuietTitle: String
    val remindersNightQuietDesc: String
    val remindersSummaryOff: String
    val remindersSummaryOn: String
    val remindersSummaryOnQuiet: String
    val notifAttentionTitle: String
    val notifAttentionSubtitle: String
    val notifResultTitle: String
    val notifResultSubtitle: String
    val notifProgressTitle: String
    val notifProgressSubtitle: String
    val toastNotifPermissionDenied: String
    val toastNotifSettingsUnavailable: String
    // Quick Setup Onboarding (6 Steps)
    val onboardTitle: String
    val onboardSubtitle: String
    val onboardStep1Title: String
    val onboardStep1Desc: String
    val onboardStepLocationTitle: String
    val onboardStepLocationDesc: String
    val onboardLocationDenied: String
    val onboardStep2Title: String
    val onboardStep2Desc: String
    val onboardStep3Title: String
    val onboardStep3Desc: String
    val onboardStep4Title: String
    val onboardStep4Desc: String
    val onboardStep5Title: String
    val onboardStep5Desc: String
    val onboardStep5Action: String
    val onboardStep5Repair: String
    val onboardPairPreparing: String
    val onboardPairConfirm: String
    val onboardPairWaiting: String
    val onboardPairPairing: String
    val onboardPairConnecting: String
    val onboardPairManual: String
    val onboardPairCodeHint: String
    val onboardPairPortHint: String
    val onboardPairSubmit: String
    val onboardPairInvalid: String
    val onboardPairFailA11y: String
    val onboardPairFailOld: String
    val onboardPairFailSettings: String
    val onboardPairFailPairing: String
    val onboardPairFailConnect: String
    val onboardPairFailTimeout: String
    val onboardGoEnable: String
    val onboardEnabled: String
    val onboardAutoEffective: String
    val onboardFinishAllReady: String
    val onboardSkipEnter: String
    val phoneReauthHint: String
    // Appearance
    val sectionLanguage: String
    val langFollowSystem: String
    val langZhHans: String
    val langZhHant: String
    val langEnglish: String
    val sectionThemeMode: String
    val themeFollowSystem: String
    val themeDark: String
    val themeLight: String
    val sectionAccent: String
    val accentApricot: String
    val accentTerracotta: String
    val accentMillet: String
    val accentSlateBlue: String
    val toastLangSet: (String) -> String
    val toastThemeSet: (String) -> String
    val toastAccentSet: (String) -> String
    // Backup
    val backupUnencryptedTitle: String
    val backupUnencryptedBody: String
    val sectionActions: String
    val backupExportZip: String
    val backupRestoreZip: String
    val backupExportedCount: (Int) -> String
    val backupExportFailed: String
    val backupRestoredCount: (Int) -> String
    val backupRestoreFailed: String
    val backupConfirmTitle: String
    val backupConfirmBody: (Int) -> String
    val backupReplaceAction: String
    val backupBusyExporting: String
    val backupBusyRestoring: String
    val backupRestartNote: String
    // Chat & Common Actions
    val chatInputPlaceholder: String
    val chatVoiceListening: String
    val chatVoicePreparing: String
    val chatVoiceTranscribing: String
    val chatVoiceTapToStop: String
    val chatVoiceHoldToTalk: String
    val chatVoiceReleaseToSend: String
    val chatVoiceReleaseToCancel: String
    val toastVoiceModelNotReady: String
    val toastVoiceMicUnavailable: String
    val toastVoiceTooShort: String
    val toastVoiceNoSpeech: String
    val todoEmptyHint: String
    val summaryEmptyHint: String
    val copy: String
    val copied: String
    val reply: String
    val quote: String
    val selectText: String
    val selectTextHint: String
    val copyAll: String
    val shareText: String
    val resend: String
    val retry: String
    val viewTask: String
    val delete: String
    val back: String
    val allow: String
    val deny: String
    val preview: String
    val sourceCode: String
    val fullScreen: String
    val justNow: String
    val todayAt: (String) -> String
    val yesterdayAt: (String) -> String
    val monthDayAt: (Int, Int, String) -> String
    val yearMonthDayAt: (Int, Int, Int, String) -> String
    val toastCopiedMessage: String
    val toastRetry: String
    // Channels & Drawer
    val channelRootName: String
    val channelRootSubtitle: String
    val channelFocusedSubtitle: String
    val drawerSearchEmpty: (String) -> String
    val drawerSearchHits: (Int) -> String
    val drawerSearchLoading: String
    val drawerNewChannelTitle: String
    val drawerChannelNameLabel: String
    val drawerChannelNamePlaceholder: String
    val drawerChannelDescLabel: String
    val drawerChannelDescPlaceholder: String
    val drawerChannelTemplateLabel: String
    val drawerChannelTemplates: List<Pair<String, String>>
    val drawerCreateAndEnter: String
    val toastChannelCreated: (String) -> String
    val toastChannelCreateFailed: String
    // Chat Home, Media & Attachments
    val chatNewMessagesDown: (Int) -> String
    val chatBackToBottom: String
    val chatCamera: String
    val chatGallery: String
    val chatFile: String
    val chatPhoto: String
    val chatTakePhoto: String
    val chatImageIndex: (Int) -> String
    val chatImagePreview: String
    val chatImageLoadFailed: String
    val chatImageSave: String
    val chatImageShare: String
    val toastImageSaved: String
    val toastImageSaveFailed: String
    val chatImageCopy: String
    val toastImageCopied: String
    val toastImageCopyFailed: String
    val chatUnnamedFile: String
    val toastOpenCameraFailed: String
    val toastOpenGalleryFailed: String
    val toastOpenFilePickerFailed: String
    val chatBgDelivery: (String) -> String
    val chatApprovalConfirmTool: (String) -> String
    val chatApprovalRequestTitle: String
    val chatDecisionTitle: String
    val chatDecisionTitleMultiple: (Int) -> String
    val chatDecisionCustomPlaceholder: String
    val chatDecisionEmptyOptionsPlaceholder: String
    val chatDecisionConfirm: String
    val chatDecisionSending: String
    val chatDecisionLater: String
    val chatDecisionExpand: String
    val chatDecisionDetail: String
    val chatDecisionFallbackPrompt: String
    val chatPendingWorking: String
    val chatStatusWorking: (String) -> String
    val chatStatusWaiting: (String) -> String
    val chatStatusDone: (String) -> String
    val chatStatusFailed: (String) -> String
    val chatStatusStopped: (String) -> String
    val chatStatusWorkingShort: String
    val chatStatusWaitingShort: String
    val chatStatusDoneShort: String
    val chatStatusFailedShort: String
    val chatStatusStoppedShort: String
    val chatTaskActionStop: String
    val chatTaskActionView: String
    val chatApprovalAllowOnce: String
    val chatApprovalQueueLabel: (Int, Int) -> String
    val chatConnectHelpTitle: String
    val chatConnectSkipHint: String
    val chatConnectSkip: String
    val chatConnectActionFallback: String
    val chatConnectOAuthFallback: String
    val chatConnectResolving: String
    val chatReceiptViewTask: String
    val chatReceiptRetry: String
    val chatReceiptReopen: String
    val chatReceiptConnected: String
    val chatReceiptConnectedAccount: (String) -> String
    val chatReceiptConnectSkipped: String
    val chatReceiptConnectExpired: String
    val chatReceiptConnectFailed: (String) -> String
    val chatReceiptConnectFailedGeneric: String
    val chatReceiptApprovalAllowed: String
    val chatReceiptApprovalDenied: String
    val chatReceiptApprovalTimeout: String
    val chatReceiptReinitiateMessage: (String) -> String
    val chatPendingStop: String
    val chatPendingStopping: String
    val chatReceiptReplyStopped: String
    val chatReceiptResend: String
    val chatReceiptStoppedSubjectFallback: String
    val toastStopReplyFailed: String
    val chatInteractiveView: String
    val chatEmptyRootTitle: String
    val chatEmptyRootSubtitle: String
    val chatEmptySubChannelSubtitle: (String) -> String
    val chatEmptyConfigureKeyBtn: String
    val chatEmptyPrompts: List<String>
    val chatDiagram: String
    val chatMermaidFullscreenTitle: String
    // File Type Labels
    val fileTypePdf: String
    val fileTypeWord: String
    val fileTypeSpreadsheet: String
    val fileTypePresentation: String
    val fileTypePlainText: String
    val fileTypeCode: String
    val fileTypeArchive: String
    val fileTypeAudio: String
    val fileTypeVideo: String
    val fileTypeImage: String
    val fileTypeLocal: String
    // Todo / Background Tasks
    val todoChannelFilterHint: (String) -> String
    val todoNeedsYou: String
    val todoRunningInBg: String
    val todoEmptyDesc: String
    val todoStopped: String
    val todoScheduled: String
    val scheduleStatusActive: String
    val scheduleStatusPaused: String
    val scheduleStatusEnded: String
    val schedulePause: String
    val scheduleResume: String
    val scheduleRunNow: String
    val scheduleDelete: String
    val scheduleNextRun: String
    val scheduleLastRun: String
    val schedulePromptLabel: String
    val toastSchedulePaused: String
    val toastScheduleResumed: String
    val toastScheduleTriggered: String
    val toastScheduleDeleted: String
    val toastScheduleActionFailed: String
    val todoAddPlaceholder: String
    val todoFromChannelHint: (String) -> String
    val todoWorkerWaiting: String
    val todoReplyWorkerPlaceholder: String
    val todoStopTask: String
    val todoMenuReply: String
    val todoRetryTask: String
    val todoResumeTask: String
    val todoDeleteTask: String
    val todoCollapse: String
    val todoLiveScreen: String
    val taskStatusReady: String
    val taskStatusNeedsInput: String
    val taskStatusFailed: String
    val taskStatusStopped: String
    val taskStatusQueued: String
    val taskStatusRunning: String
    val toastTaskDispatched: String
    val toastTaskDispatchFailed: String
    val toastTaskReplied: String
    val toastTaskReplyFailed: (String) -> String
    val toastTaskStopped: String
    val toastTaskStopFailed: String
    val toastTaskDeleted: String
    val toastTaskResumed: String
    val toastTaskResumeFailed: String
    val toastTaskHandback: String
    // Phone Live Control Card
    val phoneControlTitle: String
    val phoneStatusConfirm: String
    val phoneStatusHandoff: String
    val phoneStatusQueued: String
    val phoneStatusRunning: String
    val phoneStatusDone: String
    val phoneStatusStopped: String
    val phoneStatusIncomplete: String
    val phonePrepareAction: (String, String) -> String
    val phoneWaitingScreen: String
    val phoneInspectingScreen: String
    val phoneCollapseSteps: String
    val phoneExpandSteps: (Int) -> String
    val phoneEmergencyStop: String
    val phoneSensitiveConfirmTitle: String
    val phoneAllowOnce: String
    val phoneAllowThisTask: String
    val phoneHandoffNeeded: (String) -> String
    val phoneIWillHandle: String
    val phoneDoneContinue: String
    val phoneLiveScreenTitle: String
    val phoneLiveScreenHeader: String
    val phoneLiveScreenBack: String
    val phoneScreenLive: String
    val phoneScreenFrozen: String
    val phoneTapToZoom: String
    val phoneWaitingFrame: String
    val phoneFinishedInApp: (String) -> String
    val phoneFinishedGeneric: String
    val phoneLastFrameThumb: String
    val phoneCollapseRecords: (Int) -> String
    val phoneExpandRecords: (Int) -> String
    val toastPhoneConfirmAllowed: String
    val toastPhoneConfirmDenied: String
    val toastPhoneConfirmFailed: (String) -> String
    val toastPhoneResumed: String
    val toastPhoneResumeFailed: (String) -> String
    val toastPhoneStopped: String
    val toastPhoneStopFailed: (String) -> String
    val toastApprovalAllowed: String
    val toastApprovalDenied: String
    val toastApprovalFailed: (String) -> String
    // Living Summaries & Calendar
    val summaryBlankHint: String
    val summaryPinned: String
    val summaryAll: String
    val summaryEmptyChannel: String
    val summaryCalendarMonth: (Int, Int) -> String
    val summaryCalendarToday: String
    val summaryCountBadge: (Int) -> String
    val summaryWeekdays: List<String>
    val summaryDayCountShort: (Int) -> String
    val summaryMonthDay: (Int, Int) -> String
    val summaryNoRecords: String
    val summaryDayCountLabel: (Int) -> String
    val summaryEmptyDayHint: String
    val summaryChannelFilterHint: (String) -> String
    val summaryUntitled: String
    val summaryAutoSaved: String
    val summarySaving: String
    val summarySaveFailed: String
    val summaryUpdatedByUser: String
    val summaryUpdatedByAgent: String
    val summaryBlockHeading: String
    val summaryBlockBody: String
    val summaryBlockList: String
    val summaryBlockTodo: String
    val summaryBlockConclusion: String
    val summaryHeadingPlaceholder: String
    val summaryConclusionPlaceholder: String
    val summaryListPlaceholder: String
    val summaryTodoPlaceholder: String
    val summaryBodyPlaceholder: String
    val summaryQuoteLabel: (String) -> String
    val summaryDeleteConfirmTitle: String
    val summaryDeleteConfirmBody: String
    val summaryDeleteDontAskAgain: String
    val toastSummaryCreateFailed: String
    val toastSummaryUpdateFailed: String
    val toastSummaryDeleteFailed: String
    val toastSummaryPinFailed: String
    val toastSummaryDeleted: String
    val toastSummaryPinned: String
    val toastSummaryUnpinned: String
    val toastSummaryQuoted: (String) -> String
    // Engine & Runtime Service & Backup IO
    val engineBootingMessage: String
    val engineReadyToast: (String) -> String
    val engineLabelDeepSeek: String
    val apiKeyMissingBanner: String
    val chatInputPlaceholderMissingKey: String
    val toastBackendDisconnected: String
    val toastSendFailedEngineStarting: String
    val toastSendFailedTimeout: String
    val toastSendFailedServer: (Int, String) -> String
    val toastSendFailedHttp: (Int, String) -> String
    val toastSendFailedAttachment: (String) -> String
    val toastSendFailedGeneric: (String) -> String
    val runtimeServiceNotifText: String
    val runtimeServiceChannelName: String
    val runtimeServiceChannelDesc: String
    val backupCannotReadFile: String
    val backupCannotWriteFile: String
    val backupFileTooLarge: (Long) -> String
    // Ambient Mode Switch
    val ambientModeLabel: String
    val ambientModeOff: String
    val ambientModePassive: String
    val ambientModeActive: String
    val ambientModeSwitched: (String) -> String
    val ambientBucketHint: (Int) -> String
    // Qwen ("Hear What You Hear") and cloud audio consent
    val qwenTitle: String
    val qwenStatusNotConfigured: String
    val qwenStatusConfigured: String
    val qwenIntroNote: String
    val qwenApiKeyLabel: String
    val qwenApiKeyPlaceholder: String
    val qwenApiKeySaved: String
    val qwenApiKeyKeepHint: String
    val qwenRegionLabel: String
    val qwenRegionBeijing: String
    val qwenRegionSingapore: String
    val qwenWorkspaceLabel: String
    val qwenWorkspacePlaceholder: String
    val qwenWorkspaceHint: String
    val qwenModelLabel: String
    val qwenModelHint: String
    val qwenTestConnection: String
    val qwenTesting: String
    val qwenTestSuccess: String
    val qwenTestFailed: (String) -> String
    val qwenTestEngineStarting: String
    val apiKeyClear: String
    val qwenUsageTitle: String
    val qwenUsageConnection: String
    val qwenUsageConnected: String
    val qwenUsageDisconnected: String
    val qwenUsageUploaded: String
    val qwenUsageSeconds: (String) -> String
    val qwenSaved: String
    val qwenNeedKey: String
    val qwenNeedWorkspace: String
    val doubaoTitle: String
    val doubaoIntroNote: String
    val doubaoApiKeyPlaceholder: String
    val doubaoModelHint: String
    val doubaoNeedKey: String
    val realtimeUseThis: String
    val realtimeInUse: String
    val ambientTacticalNeedsDoubao: String
    val ambientTacticalNeedsOnDeviceModel: String
    val ambientTacticalUnavailable: String
    val consentTitle: String
    val consentBody: String
    val consentAgree: String
    val consentDecline: String
    val consentRevoked: String
    val ambientConsentManage: String
    val ambientConsentGranted: String
    val ambientConsentNotGranted: String
    val ambientConsentRevoke: String
    val ambientTacticalNeedsConsent: String
    val ambientTacticalNeedsQwen: String
    val ambientTacticalNeedsModel: String
    val ambientGoConfigure: String
    val ambientGoGrant: String
    val socialConnecting: String
    val socialConnected: String
    val socialReconnecting: String
    val socialDegraded: String
    val ambientModePickerTitle: String
    val ambientEnableFailed: (String) -> String
    val ambientNotifPassiveText: String
    val ambientNotifTacticalText: String
    // Voiceprint Enrollment Dialog
    val voiceEnrollPrompts: List<String>
    val voiceEnrollTitle: (Int, Int) -> String
    val voiceEnrollSubtitle: String
    val voiceEnrollQuote: (String) -> String
    val voiceEnrollSkip: String
    val voiceEnrollStartBtn: String
    val voiceEnrollRecordingBtn: String
    val voiceEnrollTipIdle: String
    val voiceEnrollTipRecording: String
    val voiceEnrollTipRetry: String
    val voiceEnrollTipNext: String
    val voiceEnrollTipMergeFailed: String
    // Cold-Start Offline Retry
    val engineOfflineBanner: String
    val engineRetryingBanner: String
    val engineOfflineMessage: String
    val engineRetryingToast: String
    val engineRetryConnect: String
    // Cross-App Background Virtual Display & Android Shell
    val bgScreenSection: String
    val bgModeOff: String
    val bgModeHelper: String
    val bgModeShizuku: String
    val bgModeRoot: String
    val bgModeAdb: String
    val bgCopyUsbCommand: String
    val toastUsbCommandCopied: String
    val bgShizukuGrant: String
    val bgAdbPair: String
    val bgAdbConnect: String
    val bgReconnect: String
    val bgRefresh: String
    val shellSection: String
    val shellToggleTitle: String
    val shellToggleDesc: String
    val shellConnect: String
    val shellConnectedUid: (Int) -> String
    // Ambient Runtime State & Model Download
    val ambientStateStopped: String
    val ambientStateRunning: String
    val ambientStateWaitingEngine: String
    val ambientStatePausedConflict: String
    val ambientStatePausedPlayback: String
    val ambientStatePausedLowBattery: String
    val ambientStatePausedQuietHours: String
    val ambientStateNeedsUserResume: String
    val ambientStateModelMissing: String
    val ambientStateDegraded: String
    val ambientModelPreparing: (String, Int) -> String
    val ambientModelDownloadWifi: String
    val ambientModelDownloadCellular: String
    val ambientVoiceprintRecorded: String
    val ambientVoiceprintEnroll: String
    val ambientBatteryUnrestricted: String
    val ambientBatteryTitle: String
    val ambientBatteryDesc: String
    val ambientBatteryAction: String
    val ambientBatteryStatusLabel: String
    val ambientBatteryReady: String
    val ambientModelDeleting: String
    val ambientModelDelete: String
    val ambientModelDeleteWithSize: (Long) -> String
    val voiceprintManageTitle: String
    val voiceprintManageSummary: (Boolean, Int, Int) -> String
    val voiceprintSectionMe: String
    val voiceprintMeLabel: String
    val voiceprintMeRecorded: String
    val voiceprintMeNotRecorded: String
    val voiceprintRecordAction: String
    val voiceprintRerecordAction: String
    val voiceprintSectionKnown: String
    val voiceprintAddKnown: String
    val voiceprintKnownEmpty: String
    val voiceprintSectionPending: String
    val voiceprintPendingEmpty: String
    val voiceprintPendingSpeaker: (String) -> String
    val voiceprintPlaySample: String
    val voiceprintStopSample: String
    val voiceprintEditAction: String
    val voiceprintClaimAction: String
    val voiceprintIgnoreAction: String
    val voiceprintNameLabel: String
    val voiceprintNamePlaceholder: String
    val voiceprintNoteLabel: String
    val voiceprintNotePlaceholder: String
    val voiceprintSaveAction: String
    val voiceprintDeleteConfirmTitle: String
    val voiceprintDeleteConfirmBody: (String) -> String
    val voiceprintToastSaved: String
    val voiceprintToastDeleted: String
    val voiceprintToastClaimed: (String) -> String
    val voiceprintAddKnownDialogTitle: String
    val voiceprintEditDialogTitle: String
    val voiceprintClaimDialogTitle: String
    val voiceprintNextRecord: String
    val voiceprintEnrollPersonSubtitle: (String) -> String
    val voiceprintModelNotReadyHint: String
    val toastVoiceprintSaved: String
    // Android Shell Status & Error Mapping
    val shellStatusDisabled: String
    val shellStatusShizukuMissing: String
    val shellStatusShizukuStopped: String
    val shellStatusPermissionRequired: String
    val shellStatusAdbNotPaired: String
    val shellStatusNotConnected: String
    val shellErrorBusy: String
    val shellErrorCancelled: String
    val shellErrorConnectFailed: String
    val shellErrorCleanupFailed: String
    val shellErrorInvalidArgs: String
    val shellErrorTransportLost: String
    val shellErrorIdentityChanged: String
    val shellShizukuNeedInstallOrStart: String
    // File Upload & External Open Toasts
    val toastFileTooLarge: String
    val toastFileShareFailed: String
    val toastFileNoApp: String
    val toastFileOpenFailed: (String) -> String
    val toastFileInvalidPath: String
    val toastFileDownloadFailed: String
    val toastFileNotFound: String
    val unknownError: String

    fun ambientRuntimeStateLabel(state: AmbientRuntimeState): String = when (state) {
        AmbientRuntimeState.Stopped -> ambientStateStopped
        AmbientRuntimeState.Running -> ambientStateRunning
        AmbientRuntimeState.WaitingEngine -> ambientStateWaitingEngine
        AmbientRuntimeState.PausedConflict -> ambientStatePausedConflict
        AmbientRuntimeState.PausedPlayback -> ambientStatePausedPlayback
        AmbientRuntimeState.PausedLowBattery -> ambientStatePausedLowBattery
        AmbientRuntimeState.PausedQuietHours -> ambientStatePausedQuietHours
        AmbientRuntimeState.NeedsUserResume -> ambientStateNeedsUserResume
        AmbientRuntimeState.ModelMissing -> ambientStateModelMissing
        AmbientRuntimeState.Degraded -> ambientStateDegraded
    }

    fun shellStatusLabel(reasonCode: String?): String = when (reasonCode?.trim()) {
        null, "", "notConnected" -> shellStatusNotConnected
        "disabled" -> shellStatusDisabled
        "shizukuMissing" -> shellStatusShizukuMissing
        "shizukuStopped" -> shellStatusShizukuStopped
        "permissionRequired" -> shellStatusPermissionRequired
        "adbNotPaired" -> shellStatusAdbNotPaired
        else -> reasonCode.trim()
    }

    fun shellErrorLabel(errorCode: String?): String = when (errorCode?.trim()) {
        "disabled" -> shellStatusDisabled
        "shizukuMissing" -> shellStatusShizukuMissing
        "shizukuStopped" -> shellStatusShizukuStopped
        "permissionRequired" -> shellStatusPermissionRequired
        "adbNotPaired" -> shellStatusAdbNotPaired
        "notConnected" -> shellStatusNotConnected
        "busy" -> shellErrorBusy
        "cancelled" -> shellErrorCancelled
        "cleanupFailed" -> shellErrorCleanupFailed
        "invalidArguments" -> shellErrorInvalidArgs
        "transportLost" -> shellErrorTransportLost
        "identityChanged" -> shellErrorIdentityChanged
        null, "", "connectFailed" -> shellErrorConnectFailed
        else -> shellErrorConnectFailed
    }

    fun taskStatusLabel(rawStatus: String): String = when (rawStatus) {
        "ready" -> taskStatusReady
        "needs_input" -> taskStatusNeedsInput
        "failed" -> taskStatusFailed
        "stopped" -> taskStatusStopped
        "queued" -> taskStatusQueued
        else -> taskStatusRunning
    }

    fun languageLabel(lang: AppLanguage): String = when (lang) {
        AppLanguage.System -> langFollowSystem
        AppLanguage.SimplifiedChinese -> langZhHans
        AppLanguage.TraditionalChinese -> langZhHant
        AppLanguage.English -> langEnglish
    }

    fun themeModeLabel(mode: ThemeMode): String = when (mode) {
        ThemeMode.System -> themeFollowSystem
        ThemeMode.Dark -> themeDark
        ThemeMode.Light -> themeLight
    }

    fun accentLabel(opt: AccentOption): String = when (opt) {
        AccentOption.Apricot -> accentApricot
        AccentOption.Terracotta -> accentTerracotta
        AccentOption.Millet -> accentMillet
        AccentOption.SlateBlue -> accentSlateBlue
    }

    companion object {
        fun forLanguage(resolved: AppLanguage): WalnutStrings = when (resolved) {
            AppLanguage.TraditionalChinese -> ZH_HANT
            AppLanguage.English -> EN
            else -> ZH_HANS
        }

        fun forContext(context: Context): WalnutStrings =
            forLanguage(AppLanguage.resolved(context))

        val ZH_HANS: WalnutStrings = object : WalnutStrings {
            override val appName = "核桃 AI"
            override val tabChat = "聊天"
            override val tabTodo = "待办"
            override val tabSummary = "摘要"
            override val drawerChannels = "频道"
            override val drawerNewChannel = "新建频道"
            override val drawerSearchPlaceholder = "搜索聊天记录…"
            override val drawerSettings = "设置"
            override val settingsTitle = "设置"
            override val sectionEngine = "模型与引擎"
            override val engineApiKey = "DeepSeek API Key"
            override val engineStatusLive = "正常"
            override val engineStatusUnconfigured = "未配置 API Key"
            override val engineStatusBooting = "启动中…"
            override val engineStatusOffline = "未连接"
            override val apiKeyPlaceholder = "输入 sk-... 官方 DeepSeek API Key"
            override val cancel = "取消"
            override val saveAndRestartEngine = "保存并生效"
            override val toastApiKeySaved = "已保存，正在生效…"
            override val toastApiKeyCleared = "已清空 API Key，请重新配置后再使用"
            override val toastApiKeyRequired = "请先配置 DeepSeek API Key"
            override val engineAgentUsage = "核桃 AI 用量"
            override val engineAgentUsageDetail: (String) -> String = { used ->
                "今天已用 $used Token"
            }
            override val engineUsageAndBalance = "DeepSeek 用量与余额"
            override val usageSheetTitle = "用量与余额"
            override val usageSectionContext = "上下文窗口"
            override val usageContextWaiting = "发起对话后显示当前上下文占用"
            override val usageContextNearFull = "接近上下文上限，系统会自动压缩更早对话"
            override val usageSectionToday = "今日消耗强度"
            override val usageStatInput = "累计输入"
            override val usageStatOutput = "输出"
            override val usageStatCacheHit = "缓存命中"
            override val usageTodaySummary: (Int, String) -> String = { calls, total ->
                "共 $calls 次请求 · 总计 $total Token"
            }
            override val usageInputIncludesCache = "输入含缓存命中"
            override val usageSectionBalance = "DeepSeek 余额"
            override val balancePrefix = "余额 "
            override val balancePaid: (String) -> String = { "充值 $it" }
            override val balanceGranted: (String) -> String = { "赠送 $it" }
            override val balanceLowTag = "余额偏低"
            override val balanceUnavailableTag = "余额不足"
            override val balanceTopUp = "去充值"
            override val balanceKeyRequired = "配置 API Key 后查看余额"
            override val balanceInvalidKey = "API Key 无效，无法查询余额"
            override val balanceInvalidKeyShort = "Key 无效"
            override val balanceChecking = "正在查询余额…"
            override val balanceCheckFailed = "暂时无法获取余额"
            override val balanceAlertLabel = "低余额提醒"
            override val balanceAlertOff = "关闭"
            override val balanceAlertBelow: (String) -> String = { "低于 $it" }
            override val balanceBannerRemaining: (String) -> String = { "余额仅剩 $it" }
            override val balanceBannerDepleted = "DeepSeek 余额不足"
            override val balanceBannerTopUpHint = "充值后可恢复调用"
            override val balanceOpenBrowserFailed = "无法打开浏览器，请前往 platform.deepseek.com 充值"
            override val sectionSmartPrivacy = "智能与隐私"
            override val listenTitle = "事件监听"
            override val crossAppTitle = "操作手机"
            override val sectionEmbodiment = "环境听音"
            override val ambientTitle = "听你所听"
            override val ambientSummaryOff = "已关闭"
            override val sectionGeneral = "通用"
            override val remindersTitle = "消息提醒"
            override val appearanceTitle = "外观与语言"
            override val backupTitle = "数据与备份"
            override val backupValueHint = "导入 / 导出"
            override val listenSummaryAllOff = "已全部关闭"
            override val listenSummaryAllOn: (Int) -> String = { "已全部开启（$it 项）" }
            override val listenSummaryCount: (Int) -> String = { "已开启 $it 项" }
            override val listenAllowedRatio: (Int, Int) -> String = { enabled, total -> "已允许 $enabled / $total" }
            override val listenEnableAll = "一键全部开启"
            override val listenDisableAll = "全部关闭"
            override val listenSearchPlaceholder = "搜索短信或已安装应用"
            override val listenPageIntro = "打开开关后，核桃 AI 会帮你留意账单、取件码、行程变动等重要消息；验证码绝不记录。"
            override val listenSmsName = "短信"
            override val listenSmsTag = "原生"
            override val listenSmsTip = "账单、出票、取件码 · 不记录验证码"
            override val listenAmbientName = "手机周围的声音"
            override val listenAmbientTip = "实时识别周围语音，帮你记事与即时提醒"
            override val listenSystemSourcesLabel = "核心事件源"
            override val listenThirdPartyAppsLabel = "第三方应用通知"
            override val listenLoadingApps = "正在扫描已安装的第三方应用…"
            override val listenNoThirdPartyApps = "暂未检测到已安装的第三方应用"
            override val listenNoMatchingApps = "未找到匹配应用"
            override val listenNoticeAccessTitle = "需要开启系统通知使用权"
            override val listenNoticeAccessBody = "开启后才能接收已开启应用的通知事件，返回后自动生效。"
            override val listenGoGrant = "去开启"
            override val listenToastAllOn = "已一键开启全部监听"
            override val listenToastAllOff = "已关闭全部监听"
            override val listenToastSmsDenied = "未授予短信权限，可在系统应用权限中开启"
            override val appLinkLoadingApps = "正在扫描已安装应用…"
            override val appLinkNoAppsFound = "未找到匹配应用"
            override val listenToastMicDenied = "未授予麦克风权限，可在系统应用权限中开启"
            override val crossAppToggleTitle = "允许操作手机"
            override val crossAppToggleDesc = "开启后可帮你查订单、填草稿、处理日常事务"
            override val crossAppSummaryOff = "已关闭"
            override val crossAppSummaryOn = "已开启"
            override val crossAppSummaryNeedGrant = "待开启权限"
            override val crossAppSystemAuthLabel = "权限状态"
            override val crossAppSystemReady = "已开启"
            override val crossAppNeedAuthTitle = "还差一步：去系统里打开开关"
            override val crossAppNeedAuthBody = "点下面按钮进入手机设置，找到「核桃 AI」把开关打开，切回来就生效。"
            override val crossAppNeedAuthBtn = "去开启"
            override val crossAppSafetyTitle = "安全底线（不可关闭）"
            override val crossAppSafetyRule1 = "· 支付宝、银行与密码界面永不触碰。"
            override val crossAppSafetyRule2 = "· 发消息给真人、付款、删数据前必须你点头确认。"
            override val crossAppOpenA11yFailed = "无法打开系统无障碍设置"
            override val remindersMasterTitle = "允许发送系统通知"
            override val remindersMasterDesc = "有重要账单、行程变动、任务结果或需要确认时，在手机通知栏及时提醒你。"
            override val remindersNightQuietTitle = "夜间免打扰"
            override val remindersNightQuietDesc = "23:00 – 07:00 暂不推送提醒，次日早间汇总。"
            override val remindersSummaryOff = "已关闭"
            override val remindersSummaryOn = "已开启"
            override val remindersSummaryOnQuiet = "已开启 · 夜间免打扰"
            override val notifAttentionTitle = "需要你处理"
            override val notifAttentionSubtitle = "需要你接管、确认、回答时"
            override val notifResultTitle = "任务结果"
            override val notifResultSubtitle = "任务做完时"
            override val notifProgressTitle = "任务进度"
            override val notifProgressSubtitle = "任务进行中，一直显示在通知栏"
            override val toastNotifPermissionDenied = "未授予通知权限，可在系统设置中开启"
            override val toastNotifSettingsUnavailable = "无法打开系统通知设置"
            override val onboardTitle = "快速启用"
            override val onboardSubtitle = "开启以下 6 项即进入满血状态；原生基础能力安装即默认可用，任一项也可先跳过。"
            override val onboardStepLocationTitle = "允许使用位置信息"
            override val onboardStepLocationDesc = "查天气、找附近地点等需要位置的提问会用到，只在你提问时读取。"
            override val onboardLocationDenied = "未授予定位权限，可在系统设置中开启"
            override val onboardStep1Title = "允许发送通知"
            override val onboardStep1Desc = "有重要提醒或需确认时，在系统通知栏通知你。"
            override val onboardStep2Title = "开启短信监听"
            override val onboardStep2Desc = "读取收到的短信内容，验证码绝不记录。"
            override val onboardStep3Title = "开启系统通知监听能力"
            override val onboardStep3Desc = "读取允许列表内的应用通知，验证码绝不记录。"
            override val onboardStep4Title = "开启跨应用操作"
            override val onboardStep4Desc = "允许后台操作其他应用；发消息与付款仍需你确认。"
            override val onboardStep5Title = "开启后台手机操作（配对一次）"
            override val onboardStep5Desc = "让你刷别的 App 时，核桃 AI 也能自己在后台操作手机。点下面按钮后，跟着提示点一下系统弹窗就行。配对一次就好，需要先连上一个 Wi-Fi（不用能上网）。"
            override val onboardStep5Action = "开始配对"
            override val onboardStep5Repair = "重新配对"
            override val onboardPairPreparing = "正在打开设置…"
            override val onboardPairConfirm = "请在系统弹窗上点确认"
            override val onboardPairWaiting = "正在打开无线调试和配对窗口，请按提示点确认…"
            override val onboardPairPairing = "已读到配对码，正在配对…"
            override val onboardPairConnecting = "配对成功，正在启动后台手机操作…"
            override val onboardPairManual = "没自动读到配对码。请打开系统设置里的「使用配对码配对设备」窗口，把上面的 6 位配对码和端口填在下面。"
            override val onboardPairCodeHint = "6 位配对码"
            override val onboardPairPortHint = "端口（IP 后面的数字）"
            override val onboardPairSubmit = "确认配对"
            override val onboardPairInvalid = "配对码或端口格式不对，请重新输入"
            override val onboardPairFailA11y = "请先完成第 5 步「开启跨应用操作」"
            override val onboardPairFailOld = "这台手机系统版本太旧，无法开启后台手机操作"
            override val onboardPairFailSettings = "没能自动打开系统设置，请手动打开「无线调试」后再试"
            override val onboardPairFailPairing = "配对没成功，请再试一次"
            override val onboardPairFailConnect = "配对成功，但后台手机操作没启动起来，请再试一次"
            override val onboardPairFailTimeout = "没读到配对码，请重新开始，或手动填配对码和端口"
            override val onboardGoEnable = "去开启"
            override val onboardEnabled = "已开启"
            override val onboardAutoEffective = "返回后自动生效"
            override val onboardFinishAllReady = "全部就绪，开始使用"
            override val onboardSkipEnter = "暂跳过，进入应用"
            override val phoneReauthHint = "应用更新后系统会关闭无障碍授权，重新开启一次即可。"
            override val sectionLanguage = "语言"
            override val langFollowSystem = "跟随系统"
            override val langZhHans = "简体中文"
            override val langZhHant = "繁體中文"
            override val langEnglish = "English"
            override val sectionThemeMode = "主题外观"
            override val themeFollowSystem = "跟随系统"
            override val themeDark = "深色"
            override val themeLight = "浅色"
            override val sectionAccent = "强调色"
            override val accentApricot = "杏橙"
            override val accentTerracotta = "陶土"
            override val accentMillet = "小米黄"
            override val accentSlateBlue = "灰蓝"
            override val toastLangSet: (String) -> String = { "语言已设为「$it」" }
            override val toastThemeSet: (String) -> String = { "主题外观：$it" }
            override val toastAccentSet: (String) -> String = { "强调色已切换为「$it」" }
            override val backupUnencryptedTitle = "此备份未加密"
            override val backupUnencryptedBody = "导出的 ZIP 包含凭据、聊天与设置，请妥善保管并在导入后删除。"
            override val sectionActions = "操作"
            override val backupExportZip = "导出本地备份（ZIP）"
            override val backupRestoreZip = "从备份文件恢复"
            override val backupExportedCount: (Int) -> String = { "已导出本地备份（共 $it 个文件）" }
            override val backupExportFailed = "导出备份失败"
            override val backupRestoredCount: (Int) -> String = { "已恢复 $it 个文件，正在重新加载数据…" }
            override val backupRestoreFailed = "恢复备份失败"
            override val backupConfirmTitle = "覆盖当前数据？"
            override val backupConfirmBody: (Int) -> String = { "该备份包含 $it 个文件。恢复会替换当前设备上的聊天记录、API Key 与偏好设置，且无法撤销。" }
            override val backupReplaceAction = "覆盖恢复"
            override val backupBusyExporting = "导出中…"
            override val backupBusyRestoring = "恢复中…"
            override val backupRestartNote = "恢复后会自动重新加载本地配置并生效；为保护隐私，导入完成后请删除该 ZIP 备份文件。"
            override val chatInputPlaceholder = "发消息给核桃 AI…"
            override val chatVoiceListening = "正在聆听…"
            override val chatVoicePreparing = "正在准备离线语音模型…"
            override val chatVoiceTranscribing = "正在离线转写…"
            override val chatVoiceTapToStop = "点此完成"
            override val chatVoiceHoldToTalk = "按住说话"
            override val chatVoiceReleaseToSend = "松手发送，上移取消"
            override val chatVoiceReleaseToCancel = "松手取消发送"
            override val toastVoiceModelNotReady = "离线语音模型未就绪，请先在「设置 → 听你所听」中下载"
            override val toastVoiceMicUnavailable = "无法打开麦克风，请检查录音权限或关闭其他占用应用"
            override val toastVoiceTooShort = "说话时间太短，请再试一次"
            override val toastVoiceNoSpeech = "未识别到清晰语音，请再试一次"
            override val todoEmptyHint = "暂无进行中的待办任务"
            override val summaryEmptyHint = "暂无动态摘要卡片"
            override val copy = "复制"
            override val copied = "已复制"
            override val reply = "回复"
            override val quote = "引用"
            override val selectText = "选取文字"
            override val selectTextHint = "长按或拖动可选取部分文字"
            override val copyAll = "复制全部"
            override val shareText = "分享"
            override val resend = "重新发送"
            override val retry = "重试"
            override val viewTask = "查看任务"
            override val delete = "删除"
            override val back = "返回"
            override val allow = "允许"
            override val deny = "拒绝"
            override val preview = "预览"
            override val sourceCode = "源码"
            override val fullScreen = "全屏"
            override val justNow = "刚刚"
            override val todayAt: (String) -> String = { "今天 $it" }
            override val yesterdayAt: (String) -> String = { "昨天 $it" }
            override val monthDayAt: (Int, Int, String) -> String = { m, d, hm -> "${m}月${d}日 $hm" }
            override val yearMonthDayAt: (Int, Int, Int, String) -> String = { y, m, d, hm -> "${y}年${m}月${d}日 $hm" }
            override val toastCopiedMessage = "已复制消息内容"
            override val toastRetry = "请重试"
            override val channelRootName = "主对话"
            override val channelRootSubtitle = "跨频道全局视角 · 默认入口"
            override val channelFocusedSubtitle = "专属聚焦频道"
            override val drawerSearchEmpty: (String) -> String = { "未找到包含「$it」的聊天记录" }
            override val drawerSearchHits: (Int) -> String = { "跨全部频道找到 $it 条记录" }
            override val drawerSearchLoading = "搜索中…"
            override val drawerNewChannelTitle = "新建子频道"
            override val drawerChannelNameLabel = "频道名称"
            override val drawerChannelNamePlaceholder = "例如：买房看房 / 健身饮食"
            override val drawerChannelDescLabel = "一句话说明（同时告诉核桃 AI 本频道聚焦范围）"
            override val drawerChannelDescPlaceholder = "例如：只聊房源对比、谈价和合同避坑"
            override val drawerChannelTemplateLabel = "常用模板（可选）"
            override val drawerChannelTemplates = listOf(
                "工作项目" to "会议纪要、进度推进与待办拆分",
                "学习笔记" to "读书思考、知识点整理与复盘",
                "旅行规划" to "路线灵感、预算与出行清单",
            )
            override val drawerCreateAndEnter = "创建并进入"
            override val toastChannelCreated: (String) -> String = { "已新建频道「$it」" }
            override val toastChannelCreateFailed = "后台未连接，新建频道失败"
            override val chatNewMessagesDown: (Int) -> String = { "$it 条新消息 ↓" }
            override val chatBackToBottom = "回到底部 ↓"
            override val chatCamera = "相机"
            override val chatGallery = "相册"
            override val chatFile = "文件"
            override val chatPhoto = "图片"
            override val chatTakePhoto = "拍照"
            override val chatImageIndex: (Int) -> String = { "图$it" }
            override val chatImagePreview = "图片预览"
            override val chatImageLoadFailed = "无法加载原图（可能已移出本地相册）"
            override val chatImageSave = "保存到相册"
            override val chatImageShare = "分享"
            override val toastImageSaved = "已保存到相册"
            override val toastImageSaveFailed = "保存失败"
            override val chatImageCopy = "复制图片"
            override val toastImageCopied = "已复制，可粘贴到其他 App"
            override val toastImageCopyFailed = "复制失败"
            override val chatUnnamedFile = "未命名文件"
            override val toastOpenCameraFailed = "无法打开相机"
            override val toastOpenGalleryFailed = "无法打开相册"
            override val toastOpenFilePickerFailed = "无法打开文件选择器"
            override val chatBgDelivery: (String) -> String = { "后台交付 · $it" }
            override val chatApprovalConfirmTool: (String) -> String = { "请求确认：$it" }
            override val chatApprovalRequestTitle = "核桃 AI 请求操作确认"
            override val chatDecisionTitle = "等你拍板"
            override val chatDecisionTitleMultiple: (Int) -> String = { "有 $it 件事等你拍板" }
            override val chatDecisionCustomPlaceholder = "或者直接输入你的想法…"
            override val chatDecisionEmptyOptionsPlaceholder = "直接输入你的想法…"
            override val chatDecisionConfirm = "确认发送"
            override val chatDecisionSending = "正在发送…"
            override val chatDecisionLater = "稍后"
            override val chatDecisionExpand = "展开"
            override val chatDecisionDetail = "详情"
            override val chatDecisionFallbackPrompt = "这件事需要你确认下一步做法"
            override val chatPendingWorking = "正在处理，请稍候…"
            override val chatStatusWorking: (String) -> String = { "正在处理 · $it" }
            override val chatStatusWaiting: (String) -> String = { "等待你确认 · $it" }
            override val chatStatusDone: (String) -> String = { "已完成 · $it" }
            override val chatStatusFailed: (String) -> String = { "未完成 · $it" }
            override val chatStatusStopped: (String) -> String = { "已停止 · $it" }
            override val chatStatusWorkingShort = "正在处理…"
            override val chatStatusWaitingShort = "等待你确认"
            override val chatStatusDoneShort = "已完成"
            override val chatStatusFailedShort = "未完成"
            override val chatStatusStoppedShort = "已停止"
            override val chatTaskActionStop = "停止"
            override val chatTaskActionView = "查看"
            override val chatApprovalAllowOnce = "允许一次"
            override val chatApprovalQueueLabel: (Int, Int) -> String = { cur, total -> "第 $cur / $total 个" }
            override val chatConnectHelpTitle = "需要你帮忙"
            override val chatConnectSkipHint = "跳过的话这一步不会完成，之后可以再点开。"
            override val chatConnectSkip = "先不用"
            override val chatConnectActionFallback = "去配置"
            override val chatConnectOAuthFallback = "去连接"
            override val chatConnectResolving = "正在处理…"
            override val chatReceiptViewTask = "查看任务"
            override val chatReceiptRetry = "重试"
            override val chatReceiptReopen = "重新发起"
            override val chatReceiptConnected = "已连上"
            override val chatReceiptConnectedAccount: (String) -> String = { "已连上（$it）" }
            override val chatReceiptConnectSkipped = "已跳过 · 这一步没有执行"
            override val chatReceiptConnectExpired = "已超时，未完成"
            override val chatReceiptConnectFailed: (String) -> String = { "没办成：$it" }
            override val chatReceiptConnectFailedGeneric = "没办成，请稍后再试"
            override val chatReceiptApprovalAllowed = "已允许"
            override val chatReceiptApprovalDenied = "已拒绝"
            override val chatReceiptApprovalTimeout = "已超时，操作已自动取消"
            override val chatReceiptReinitiateMessage: (String) -> String = { "请重新发起：$it" }
            override val chatPendingStop = "停止"
            override val chatPendingStopping = "正在停止…"
            override val chatReceiptReplyStopped = "你已停止本次回复"
            override val chatReceiptResend = "重新发送"
            override val chatReceiptStoppedSubjectFallback = "上一条消息"
            override val toastStopReplyFailed = "停止回复失败，请稍后再试"
            override val chatInteractiveView = "交互视图"
            override val chatEmptyRootTitle = "你好，我是核桃 AI"
            override val chatEmptyRootSubtitle = "直接发消息就行。复杂的事交给我后台去跑，聊出的结论会自动沉淀到摘要。"
            override val chatEmptySubChannelSubtitle: (String) -> String = { "「$it」里还没有消息，这里的对话不会刷进主对话。" }
            override val chatEmptyConfigureKeyBtn = "配置 DeepSeek API Key"
            override val chatEmptyPrompts = listOf(
                "晚饭吃点什么清淡又快手的",
                "明早 8 点提醒我带体检报告",
                "周末带家人去周边逛逛，给 3 个方案",
                "帮我把这段聊天记成待办和重点",
            )
            override val chatDiagram = "图形"
            override val chatMermaidFullscreenTitle = "Mermaid 图表（支持双指缩放拖拽）"
            override val fileTypePdf = "PDF 文档"
            override val fileTypeWord = "Word 文档"
            override val fileTypeSpreadsheet = "表格文件"
            override val fileTypePresentation = "演示文稿"
            override val fileTypePlainText = "纯文本"
            override val fileTypeCode = "代码文件"
            override val fileTypeArchive = "压缩包"
            override val fileTypeAudio = "音频文件"
            override val fileTypeVideo = "视频文件"
            override val fileTypeImage = "图片文件"
            override val fileTypeLocal = "本地文件"
            override val todoChannelFilterHint: (String) -> String = { "仅显示「$it」频道的后台任务" }
            override val todoNeedsYou = "等你处理"
            override val todoRunningInBg = "后台执行中"
            override val todoEmptyDesc = "当前没有待处理的后台任务，在下方可直接派一个"
            override val todoStopped = "已停止"
            override val todoScheduled = "定时提醒"
            override val scheduleStatusActive = "生效中"
            override val scheduleStatusPaused = "已暂停"
            override val scheduleStatusEnded = "已结束"
            override val schedulePause = "暂停"
            override val scheduleResume = "恢复"
            override val scheduleRunNow = "立即运行"
            override val scheduleDelete = "删除"
            override val scheduleNextRun = "下次触发"
            override val scheduleLastRun = "上次触发"
            override val schedulePromptLabel = "执行指令"
            override val toastSchedulePaused = "已暂停该定时提醒"
            override val toastScheduleResumed = "已恢复该定时提醒"
            override val toastScheduleTriggered = "已立即触发该定时提醒"
            override val toastScheduleDeleted = "已删除该定时提醒"
            override val toastScheduleActionFailed = "定时提醒操作失败"
            override val todoAddPlaceholder = "添加后台任务…"
            override val todoFromChannelHint: (String) -> String = { "来源：$it · 点击查看或补充指示" }
            override val todoWorkerWaiting = "后台助手正在等你拍板："
            override val todoReplyWorkerPlaceholder = "直接回复后台助手（不打扰主聊天）"
            override val todoStopTask = "停止此任务"
            override val todoMenuReply = "回复"
            override val todoRetryTask = "重新执行"
            override val todoResumeTask = "恢复任务"
            override val todoDeleteTask = "删除任务"
            override val todoCollapse = "收起"
            override val todoLiveScreen = "实时画面"
            override val taskStatusReady = "待查看"
            override val taskStatusNeedsInput = "等你确认"
            override val taskStatusFailed = "失败"
            override val taskStatusStopped = "已停止"
            override val taskStatusQueued = "排队中"
            override val taskStatusRunning = "进行中"
            override val toastTaskDispatched = "已交给后台助手处理"
            override val toastTaskDispatchFailed = "后台未连接，派发任务失败"
            override val toastTaskReplied = "已通知后台助手继续处理"
            override val toastTaskReplyFailed: (String) -> String = { "回复任务失败：$it" }
            override val toastTaskStopped = "已停止任务"
            override val toastTaskStopFailed = "停止任务失败"
            override val toastTaskDeleted = "已删除任务"
            override val toastTaskResumed = "已恢复任务"
            override val toastTaskResumeFailed = "恢复任务失败"
            override val phoneControlTitle = "手机操控"
            override val phoneStatusConfirm = "待确认"
            override val phoneStatusHandoff = "待接管"
            override val phoneStatusQueued = "排队中"
            override val phoneStatusRunning = "执行中"
            override val phoneStatusDone = "已完成"
            override val phoneStatusStopped = "已中止"
            override val phoneStatusIncomplete = "未完成"
            override val phonePrepareAction: (String, String) -> String = { action, target -> "准备${action}「${target}」" }
            override val phoneWaitingScreen = "等待主屏幕释放中…"
            override val phoneInspectingScreen = "正在查看当前屏幕…"
            override val phoneCollapseSteps = "收起步骤 ▲"
            override val phoneExpandSteps: (Int) -> String = { "展开全部 $it 步 ▼" }
            override val phoneEmergencyStop = "急停"
            override val phoneSensitiveConfirmTitle = "敏感操作确认"
            override val phoneAllowOnce = "允许本次"
            override val phoneAllowThisTask = "允许本任务操作"
            override val phoneHandoffNeeded: (String) -> String = { raw ->
                val t = raw.trim()
                if (Regex("Shizuku|shizuku|虚拟屏|后台助手|ADB|adb|USB|Shell").containsMatchIn(t)) {
                    "这一步需要你在手机上按提示完成授权，弄好后点「好了，继续」。"
                } else {
                    "需要你亲自处理：$t"
                }
            }
            override val phoneIWillHandle = "我去处理"
            override val phoneDoneContinue = "好了，继续"
            override val phoneLiveScreenTitle = "手机实时画面"
            override val phoneLiveScreenHeader = "实时手机画面"
            override val phoneLiveScreenBack = "返回"
            override val phoneScreenLive = "实时"
            override val phoneScreenFrozen = "画面已定格"
            override val phoneTapToZoom = "点击放大"
            override val phoneWaitingFrame = "等待画面…"
            override val phoneFinishedInApp: (String) -> String = { "已在「$it」结束操作" }
            override val phoneFinishedGeneric = "手机操作已结束"
            override val phoneLastFrameThumb = "末帧缩略图"
            override val phoneCollapseRecords: (Int) -> String = { "收起 $it 条操作记录 ▲" }
            override val phoneExpandRecords: (Int) -> String = { "查看 $it 条操作记录 ▼" }
            override val toastPhoneConfirmAllowed = "已允许本次操作，继续执行"
            override val toastPhoneConfirmDenied = "已拒绝该敏感操作"
            override val toastPhoneConfirmFailed: (String) -> String = { "提交确认失败：$it" }
            override val toastPhoneResumed = "已通知核桃 AI 继续执行"
            override val toastPhoneResumeFailed: (String) -> String = { "恢复执行失败：$it" }
            override val toastPhoneStopped = "已急停手机操控"
            override val toastPhoneStopFailed: (String) -> String = { "急停失败：$it" }
            override val toastApprovalAllowed = "已允许该操作"
            override val toastApprovalDenied = "已拒绝该操作"
            override val toastApprovalFailed: (String) -> String = { "审批提交失败：$it" }
            override val summaryBlankHint = "空白摘要，点击开始书写…"
            override val summaryPinned = "已置顶"
            override val summaryAll = "全部摘要"
            override val summaryEmptyChannel = "当前频道暂无摘要，点击右下角 + 新建"
            override val summaryCalendarMonth: (Int, Int) -> String = { y, m -> "${y}年${m}月" }
            override val summaryCalendarToday = "今天"
            override val summaryCountBadge: (Int) -> String = { "$it 篇" }
            override val summaryWeekdays = listOf("一", "二", "三", "四", "五", "六", "日")
            override val summaryDayCountShort: (Int) -> String = { "${it}篇" }
            override val summaryMonthDay: (Int, Int) -> String = { m, d -> "${m}月${d}日" }
            override val summaryNoRecords = "无记录"
            override val summaryDayCountLabel: (Int) -> String = { "$it 篇摘要" }
            override val summaryEmptyDayHint = "这一天还没有沉淀摘要，点右下角 + 可手动记录"
            override val summaryChannelFilterHint: (String) -> String = { "仅显示「$it」频道内的摘要" }
            override val summaryUntitled = "无标题摘要"
            override val summaryAutoSaved = "已自动保存"
            override val summarySaving = "保存中…"
            override val summarySaveFailed = "保存失败"
            override val summaryUpdatedByUser = "你手动编辑"
            override val summaryUpdatedByAgent = "核桃 AI 更新"
            override val summaryBlockHeading = "标题"
            override val summaryBlockBody = "正文"
            override val summaryBlockList = "• 列表"
            override val summaryBlockTodo = "☑ 待办"
            override val summaryBlockConclusion = "❝ 结论"
            override val summaryHeadingPlaceholder = "小标题"
            override val summaryConclusionPlaceholder = "写下拍定的核心结论…"
            override val summaryListPlaceholder = "列表要点…"
            override val summaryTodoPlaceholder = "待办事项…"
            override val summaryBodyPlaceholder = "输入正文…"
            override val summaryQuoteLabel: (String) -> String = { "摘要·$it" }
            override val summaryDeleteConfirmTitle = "删除这条摘要？"
            override val summaryDeleteConfirmBody = "删除后无法恢复。"
            override val summaryDeleteDontAskAgain = "不再提示"
            override val toastSummaryCreateFailed = "后台未连接，新建摘要失败"
            override val toastSummaryUpdateFailed = "保存摘要失败，已恢复原内容"
            override val toastSummaryDeleteFailed = "删除摘要失败，已恢复"
            override val toastSummaryPinFailed = "更新置顶状态失败，已恢复"
            override val toastSummaryDeleted = "已删除摘要"
            override val toastSummaryPinned = "已置顶摘要"
            override val toastSummaryUnpinned = "已取消置顶"
            override val toastSummaryQuoted: (String) -> String = { "已将「$it」引用到输入框" }
            override val toastTaskHandback = "已将你的补充需求转交主对话处理"
            override val engineBootingMessage = "正在启动核桃 AI 服务…"
            override val engineReadyToast: (String) -> String = { "核桃 AI 已就绪（$it）" }
            override val engineLabelDeepSeek = "DeepSeek"
            override val apiKeyMissingBanner = "未配置 DeepSeek API Key · 点击前往设置"
            override val chatInputPlaceholderMissingKey = "请先配置 API Key 后开始对话"
            override val toastBackendDisconnected = "服务暂时没连上，内容已退回输入框"
            override val toastSendFailedEngineStarting = "核桃 AI 正在准备中，内容已保留在输入框，请稍后再试"
            override val toastSendFailedTimeout = "发送超时，内容已退回输入框，请重试"
            override val toastSendFailedServer: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "服务暂时没响应，内容已退回输入框，请稍后重试"
                else "服务暂时没响应（$msg），内容已退回输入框"
            }
            override val toastSendFailedHttp: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "发送未成功，内容已退回输入框，请稍后重试"
                else "发送未成功（$msg），内容已退回输入框"
            }
            override val toastSendFailedAttachment: (String) -> String = { reason ->
                if (reason.isBlank()) "附件保存失败，内容已退回输入框"
                else "附件保存失败（$reason），内容已退回输入框"
            }
            override val toastSendFailedGeneric: (String) -> String = { reason ->
                "发送失败（$reason），内容已退回输入框"
            }
            override val runtimeServiceNotifText = "核桃 AI 正在后台运行"
            override val runtimeServiceChannelName = "核桃 AI 后台服务"
            override val runtimeServiceChannelDesc = "保持手机本地后台服务与任务执行持续运行"
            override val backupCannotReadFile = "无法读取所选文件"
            override val backupCannotWriteFile = "无法写入目标文件"
            override val backupFileTooLarge: (Long) -> String = { maxMb ->
                "备份文件超过 ${maxMb} MB 上限，无法恢复"
            }
            override val ambientModeLabel = "响应模式"
            override val ambientModeOff = "关闭"
            override val ambientModePassive = "被动监听"
            override val ambientModeActive = "主动响应"
            override val ambientModeSwitched: (String) -> String = { "环境监听已切换为「$it」" }
            override val ambientBucketHint: (Int) -> String = { "已暂存 $it 段" }
            override val qwenTitle = "Qwen API Key"
            override val qwenStatusNotConfigured = "未配置"
            override val qwenStatusConfigured = "已配置"
            override val qwenIntroNote = "只在主动响应时调用；被动监听只用手机本地识别。"
            override val qwenApiKeyLabel = "API Key"
            override val qwenApiKeyPlaceholder = "粘贴阿里云百炼 API Key"
            override val qwenApiKeySaved = "已保存（出于安全不显示明文）"
            override val qwenApiKeyKeepHint = "留空表示保留当前已保存的 Key"
            override val qwenRegionLabel = "服务区域"
            override val qwenRegionBeijing = "北京"
            override val qwenRegionSingapore = "新加坡"
            override val qwenWorkspaceLabel = "业务空间 ID"
            override val qwenWorkspacePlaceholder = "例如 ws-xxxxxxxxxxxxxxxx"
            override val qwenWorkspaceHint = "在阿里云百炼控制台「业务空间信息」中可以找到业务空间 ID。"
            override val qwenModelLabel = "使用模型"
            override val qwenModelHint = "一般保持默认即可。"
            override val qwenTestConnection = "测试连接"
            override val qwenTesting = "正在测试连接…"
            override val qwenTestSuccess = "连接成功"
            override val qwenTestFailed: (String) -> String = { "连接失败：$it" }
            override val qwenTestEngineStarting = "本地服务正在启动，请稍后再试"
            override val apiKeyClear = "清除 Key"
            override val qwenUsageTitle = "用量管理"
            override val qwenUsageConnection = "云端连接"
            override val qwenUsageConnected = "已连接"
            override val qwenUsageDisconnected = "未连接"
            override val qwenUsageUploaded = "本次主动响应已上传语音"
            override val qwenUsageSeconds: (String) -> String = { "$it 秒" }
            override val qwenSaved = "已保存，正在重新连接引擎"
            override val qwenNeedKey = "请填写 API Key"
            override val qwenNeedWorkspace = "请填写业务空间 ID"
            override val doubaoTitle = "豆包实时语音"
            override val doubaoIntroNote = "只在主动响应时调用；被动监听只用手机本地识别。使用前需在火山引擎控制台「开通管理」里开通 Doubao-Seed-Realtime-1.0。"
            override val doubaoApiKeyPlaceholder = "粘贴火山引擎豆包语音 API Key"
            override val doubaoModelHint = "一般保持默认 1.3.0.0 即可。"
            override val doubaoNeedKey = "请填写豆包 API Key"
            override val realtimeUseThis = "设为当前实时模型"
            override val realtimeInUse = "当前使用中"
            override val ambientTacticalNeedsDoubao = "开启主动响应前，请先配置豆包实时语音"
            override val ambientTacticalNeedsOnDeviceModel = "端侧主动响应模型尚未就绪，暂不可用"
            override val ambientTacticalUnavailable = "当前主动响应能力未就绪，仅支持被动监听"
            override val consentTitle = "开启主动响应前，请确认"
            override val consentBody = "开启「主动响应」后，手机周围的声音会实时发送给火山引擎豆包实时模型，用来生成提醒。\n「被动监听」只在手机本地转写，不上传声音。\n你可以随时切换到关闭或被动监听。"
            override val consentAgree = "同意并开启"
            override val consentDecline = "先不开启"
            override val consentRevoked = "已撤回授权，主动响应已转为被动监听"
            override val ambientConsentManage = "云端音频授权"
            override val ambientConsentGranted = "已同意上传你和旁人的声音到所选云端实时模型"
            override val ambientConsentNotGranted = "未同意上传声音，主动响应不可用"
            override val ambientConsentRevoke = "撤回授权"
            override val ambientTacticalNeedsConsent = "开启主动响应前，需要先同意云端音频授权"
            override val ambientTacticalNeedsQwen = "开启主动响应前，请先配置豆包实时语音"
            override val ambientTacticalNeedsModel = "本地识别模型尚未就绪，无法开启主动响应"
            override val ambientGoConfigure = "去配置"
            override val ambientGoGrant = "查看授权"
            override val socialConnecting = "正在连接..."
            override val socialConnected = "主动响应中"
            override val socialReconnecting = "连接中断，正在重连..."
            override val socialDegraded = "已降级为被动监听"
            override val ambientModePickerTitle = "响应模式"
            override val ambientEnableFailed: (String) -> String = { "开启失败：$it" }
            override val ambientNotifPassiveText = "仅本地处理人声，不上传原始音频"
            override val ambientNotifTacticalText = "主动响应中：手机周围的声音会实时上传云端"
            override val voiceEnrollPrompts = listOf(
                "今天天气不错，帮我留意一下周围的对话。",
                "如果开会或者面试有人提问，随时给我提个醒。",
                "记住我现在的声音，以后只把我的话标成我自己。",
            )
            override val voiceEnrollTitle: (Int, Int) -> String = { step, total -> "录制你的声音（$step/$total）" }
            override val voiceEnrollSubtitle = "声纹特征只保存在本机，不会上传。用于区分「你」和「旁人 A / B」。"
            override val voiceEnrollQuote: (String) -> String = { "「$it」" }
            override val voiceEnrollSkip = "先跳过"
            override val voiceEnrollStartBtn = "开始读这一句"
            override val voiceEnrollRecordingBtn = "录音中…"
            override val voiceEnrollTipIdle = "点击下方按钮后，用平时说话的音量读出这句话"
            override val voiceEnrollTipRecording = "正在录音，请自然读出上方句子…"
            override val voiceEnrollTipRetry = "声音偏小或声纹模型未就绪，请再试一次"
            override val voiceEnrollTipNext = "很好！继续读下一句"
            override val voiceEnrollTipMergeFailed = "声纹合并失败，请重新录制"
            override val engineOfflineBanner = "服务暂未连接 · 点击重试"
            override val engineRetryingBanner = "正在重新连接服务…"
            override val engineOfflineMessage = "服务暂未连接，点击重试即可恢复。"
            override val engineRetryingToast = "正在重新连接服务…"
            override val engineRetryConnect = "重试连接"
            override val bgScreenSection = "后台虚拟屏（不打扰模式）"
            override val bgModeOff = "关闭"
            override val bgModeHelper = "USB 助手"
            override val bgModeShizuku = "Shizuku"
            override val bgModeRoot = "Root"
            override val bgModeAdb = "无线"
            override val bgCopyUsbCommand = "复制电脑启动命令"
            override val toastUsbCommandCopied = "已复制启动命令，请在电脑终端运行"
            override val bgShizukuGrant = "授权 Shizuku"
            override val bgAdbPair = "无线调试配对"
            override val bgAdbConnect = "连接 ADB"
            override val bgReconnect = "重新连接"
            override val bgRefresh = "刷新"
            override val shellSection = "Android Shell 工具"
            override val shellToggleTitle = "启用 Android Shell"
            override val shellToggleDesc = "允许核桃 AI 通过 Shizuku 或无线调试执行本机 Shell 命令（执行前需确认）"
            override val shellConnect = "连接"
            override val shellConnectedUid: (Int) -> String = { "已连接 · UID $it" }
            override val ambientStateStopped = "未开启"
            override val ambientStateRunning = "正在旁听"
            override val ambientStateWaitingEngine = "等待服务就绪"
            override val ambientStatePausedConflict = "已暂停（通话/录音中）"
            override val ambientStatePausedPlayback = "已暂停（媒体外放中）"
            override val ambientStatePausedLowBattery = "已暂停（电量低）"
            override val ambientStatePausedQuietHours = "已暂停（夜间静默）"
            override val ambientStateNeedsUserResume = "需要点一下恢复"
            override val ambientStateModelMissing = "语音模型未就绪"
            override val ambientStateDegraded = "推理异常，已降级"
            override val ambientModelPreparing: (String, Int) -> String = { file, pct -> "正在准备${file}（${pct}%）" }
            override val ambientModelDownloadWifi = "下载离线语音模型（约 200MB · Wi-Fi）"
            override val ambientModelDownloadCellular = "用流量下载"
            override val ambientVoiceprintRecorded = "本人声纹：已录制（重录）"
            override val ambientVoiceprintEnroll = "录制本人声纹（区分你与旁人）"
            override val ambientBatteryUnrestricted = "电池无限制"
            override val ambientBatteryTitle = "防止后台被手机停掉"
            override val ambientBatteryDesc = "设为「不受限制」后，锁屏或切出应用也能继续旁听，不容易被系统自动关掉。"
            override val ambientBatteryAction = "去设置"
            override val ambientBatteryStatusLabel = "后台防中断"
            override val ambientBatteryReady = "已开启"
            override val ambientModelDeleting = "正在删除…"
            override val ambientModelDelete = "删除模型"
            override val ambientModelDeleteWithSize: (Long) -> String = { "删除模型(${it}MB)" }
            override val voiceprintManageTitle = "声纹管理"
            override val voiceprintManageSummary: (Boolean, Int, Int) -> String = { hasMe, known, pending ->
                val parts = mutableListOf<String>()
                parts += if (hasMe) "已录本人" else "未录本人"
                if (known > 0) parts += "${known}位熟人"
                if (pending > 0) parts += "${pending}位待认领"
                parts.joinToString(" · ")
            }
            override val voiceprintSectionMe = "我的声纹"
            override val voiceprintMeLabel = "我（本人）"
            override val voiceprintMeRecorded = "已录入，用于区分你与旁人"
            override val voiceprintMeNotRecorded = "未录入，录入后可识别你与旁人"
            override val voiceprintRecordAction = "录入"
            override val voiceprintRerecordAction = "重录"
            override val voiceprintSectionKnown = "已认识的人"
            override val voiceprintAddKnown = "+ 添加熟人"
            override val voiceprintKnownEmpty = "还没有录入熟人声纹，可手动添加或从下方「最近听到」一键认领。"
            override val voiceprintSectionPending = "最近听到 · 待认领（24小时内）"
            override val voiceprintPendingEmpty = "24 小时内暂无未认领的新声音。"
            override val voiceprintPendingSpeaker: (String) -> String = { "旁人$it" }
            override val voiceprintPlaySample = "试听"
            override val voiceprintStopSample = "停止"
            override val voiceprintEditAction = "编辑"
            override val voiceprintClaimAction = "命名入库"
            override val voiceprintIgnoreAction = "忽略"
            override val voiceprintNameLabel = "称呼"
            override val voiceprintNamePlaceholder = "例如：张三、老板、老婆"
            override val voiceprintNoteLabel = "身份/关系备注（选填）"
            override val voiceprintNotePlaceholder = "例如：直属领导、产品经理（帮助 AI 理解上下文）"
            override val voiceprintSaveAction = "保存"
            override val voiceprintDeleteConfirmTitle = "删除这条声纹？"
            override val voiceprintDeleteConfirmBody: (String) -> String = { "删除后，再次听到「$it」的声音将不再自动识别其身份。" }
            override val voiceprintToastSaved = "声纹已保存"
            override val voiceprintToastDeleted = "已删除声纹"
            override val voiceprintToastClaimed: (String) -> String = { "已将声音入库为「$it」" }
            override val voiceprintAddKnownDialogTitle = "添加熟人声纹"
            override val voiceprintEditDialogTitle = "编辑声纹信息"
            override val voiceprintClaimDialogTitle = "命名并入库"
            override val voiceprintNextRecord = "下一步：录声纹"
            override val voiceprintEnrollPersonSubtitle: (String) -> String = { "请让「$it」依次朗读以下短句（或贴近对方说话录制），仅保存在本机。" }
            override val voiceprintModelNotReadyHint = "离线语音引擎准备中，就绪后可录制新声纹。"
            override val toastVoiceprintSaved = "本人声纹已保存在本机"
            override val shellStatusDisabled = "未启用"
            override val shellStatusShizukuMissing = "未安装 Shizuku"
            override val shellStatusShizukuStopped = "Shizuku 未运行"
            override val shellStatusPermissionRequired = "需要 Shizuku 授权"
            override val shellStatusAdbNotPaired = "无线调试未配对"
            override val shellStatusNotConnected = "未连接"
            override val shellErrorBusy = "操作进行中，请稍候"
            override val shellErrorCancelled = "连接已取消"
            override val shellErrorConnectFailed = "连接失败，请确认权限或无线调试已开启"
            override val shellErrorCleanupFailed = "清理旧连接失败，请重试"
            override val shellErrorInvalidArgs = "参数无效"
            override val shellErrorTransportLost = "连接已断开，请重新连接"
            override val shellErrorIdentityChanged = "授权身份已变更，请重新连接"
            override val shellShizukuNeedInstallOrStart = "无法发起授权，请先安装并启动 Shizuku 服务"
            override val toastFileTooLarge = "文件超过 10MB 上限，暂不支持直接上传"
            override val toastFileShareFailed = "无法分享该路径下的文件"
            override val toastFileNoApp = "未找到可打开此类型文件的应用"
            override val toastFileOpenFailed: (String) -> String = { "无法打开文件：$it" }
            override val toastFileInvalidPath = "文件路径无效"
            override val toastFileDownloadFailed = "文件不存在或下载失败"
            override val toastFileNotFound = "文件不存在或已被移除"
            override val unknownError = "未知错误"
        }

        val ZH_HANT: WalnutStrings = object : WalnutStrings {
            override val appName = "核桃 AI"
            override val tabChat = "聊天"
            override val tabTodo = "待辦"
            override val tabSummary = "摘要"
            override val drawerChannels = "頻道"
            override val drawerNewChannel = "新增頻道"
            override val drawerSearchPlaceholder = "搜尋聊天紀錄…"
            override val drawerSettings = "設定"
            override val settingsTitle = "設定"
            override val sectionEngine = "模型與引擎"
            override val engineApiKey = "DeepSeek API Key"
            override val engineStatusLive = "正常"
            override val engineStatusUnconfigured = "未配置 API Key"
            override val engineStatusBooting = "啟動中…"
            override val engineStatusOffline = "未連線"
            override val apiKeyPlaceholder = "輸入 sk-... 官方 DeepSeek API Key"
            override val cancel = "取消"
            override val saveAndRestartEngine = "儲存並生效"
            override val toastApiKeySaved = "已儲存，正在生效…"
            override val toastApiKeyCleared = "已清空 API Key，請重新配置後再使用"
            override val toastApiKeyRequired = "請先配置 DeepSeek API Key"
            override val engineAgentUsage = "核桃 AI 用量"
            override val engineAgentUsageDetail: (String) -> String = { used ->
                "今天已用 $used Token"
            }
            override val engineUsageAndBalance = "DeepSeek 用量與餘額"
            override val usageSheetTitle = "用量與餘額"
            override val usageSectionContext = "上下文視窗"
            override val usageContextWaiting = "發起對話後顯示目前上下文佔用"
            override val usageContextNearFull = "接近上下文上限，系統會自動壓縮較早對話"
            override val usageSectionToday = "今日消耗強度"
            override val usageStatInput = "累計輸入"
            override val usageStatOutput = "輸出"
            override val usageStatCacheHit = "快取命中"
            override val usageTodaySummary: (Int, String) -> String = { calls, total ->
                "共 $calls 次請求 · 總計 $total Token"
            }
            override val usageInputIncludesCache = "輸入含快取命中"
            override val usageSectionBalance = "DeepSeek 餘額"
            override val balancePrefix = "餘額 "
            override val balancePaid: (String) -> String = { "儲值 $it" }
            override val balanceGranted: (String) -> String = { "贈送 $it" }
            override val balanceLowTag = "餘額偏低"
            override val balanceUnavailableTag = "餘額不足"
            override val balanceTopUp = "去儲值"
            override val balanceKeyRequired = "配置 API Key 後查看餘額"
            override val balanceInvalidKey = "API Key 無效，無法查詢餘額"
            override val balanceInvalidKeyShort = "Key 無效"
            override val balanceChecking = "正在查詢餘額…"
            override val balanceCheckFailed = "暫時無法取得餘額"
            override val balanceAlertLabel = "低餘額提醒"
            override val balanceAlertOff = "關閉"
            override val balanceAlertBelow: (String) -> String = { "低於 $it" }
            override val balanceBannerRemaining: (String) -> String = { "餘額僅剩 $it" }
            override val balanceBannerDepleted = "DeepSeek 餘額不足"
            override val balanceBannerTopUpHint = "儲值後可恢復呼叫"
            override val balanceOpenBrowserFailed = "無法開啟瀏覽器，請前往 platform.deepseek.com 儲值"
            override val sectionSmartPrivacy = "智慧與隱私"
            override val listenTitle = "事件監聽"
            override val crossAppTitle = "操作手機"
            override val sectionEmbodiment = "環境聽音"
            override val ambientTitle = "聽你所聽"
            override val ambientSummaryOff = "已關閉"
            override val sectionGeneral = "一般"
            override val remindersTitle = "訊息提醒"
            override val appearanceTitle = "外觀與語言"
            override val backupTitle = "資料與備份"
            override val backupValueHint = "匯入 / 匯出"
            override val listenSummaryAllOff = "已全部關閉"
            override val listenSummaryAllOn: (Int) -> String = { "已全部開啟（$it 項）" }
            override val listenSummaryCount: (Int) -> String = { "已開啟 $it 項" }
            override val listenAllowedRatio: (Int, Int) -> String = { enabled, total -> "已允許 $enabled / $total" }
            override val listenEnableAll = "一鍵全部開啟"
            override val listenDisableAll = "全部關閉"
            override val listenSearchPlaceholder = "搜尋簡訊或已安裝應用"
            override val listenPageIntro = "打開開關後，核桃 AI 會幫你留意帳單、取件碼、行程變動等重要訊息；驗證碼絕不記錄。"
            override val listenSmsName = "簡訊"
            override val listenSmsTag = "原生"
            override val listenSmsTip = "帳單、出票、取件碼 · 不記錄驗證碼"
            override val listenAmbientName = "手機周圍的聲音"
            override val listenAmbientTip = "即時辨識周圍語音，幫你記事與即時提醒"
            override val listenSystemSourcesLabel = "核心事件源"
            override val listenThirdPartyAppsLabel = "第三方應用通知"
            override val listenLoadingApps = "正在掃描已安裝的第三方應用…"
            override val listenNoThirdPartyApps = "暫未偵測到已安裝的第三方應用"
            override val listenNoMatchingApps = "找不到符合的應用"
            override val listenNoticeAccessTitle = "需要開啟系統通知存取權"
            override val listenNoticeAccessBody = "開啟後才能接收已開啟應用的通知事件，返回後自動生效。"
            override val listenGoGrant = "去開啟"
            override val listenToastAllOn = "已一鍵開啟全部監聽"
            override val listenToastAllOff = "已關閉全部監聽"
            override val listenToastSmsDenied = "未授予簡訊權限，可在系統應用權限中開啟"
            override val appLinkLoadingApps = "正在掃描已安裝應用…"
            override val appLinkNoAppsFound = "找不到符合的應用"
            override val listenToastMicDenied = "未授予麥克風權限，可在系統應用權限中開啟"
            override val crossAppToggleTitle = "允許操作手機"
            override val crossAppToggleDesc = "開啟後可幫你查訂單、填草稿、處理日常事務"
            override val crossAppSummaryOff = "已關閉"
            override val crossAppSummaryOn = "已開啟"
            override val crossAppSummaryNeedGrant = "待開啟權限"
            override val crossAppSystemAuthLabel = "權限狀態"
            override val crossAppSystemReady = "已開啟"
            override val crossAppNeedAuthTitle = "還差一步：到系統裡打開開關"
            override val crossAppNeedAuthBody = "點下方按鈕進入手機設定，找到「核桃 AI」把開關打開，切回來即生效。"
            override val crossAppNeedAuthBtn = "去開啟"
            override val crossAppSafetyTitle = "安全底線（不可關閉）"
            override val crossAppSafetyRule1 = "· 支付寶、銀行與密碼介面永不觸碰。"
            override val crossAppSafetyRule2 = "· 傳訊息給真人、付款、刪資料前必須由你點頭確認。"
            override val crossAppOpenA11yFailed = "無法開啟系統無障礙設定"
            override val remindersMasterTitle = "允許傳送系統通知"
            override val remindersMasterDesc = "有重要帳單、行程變動、任務結果或需要確認時，在手機通知欄及時提醒你。"
            override val remindersNightQuietTitle = "夜間免打擾"
            override val remindersNightQuietDesc = "23:00 – 07:00 暫不推播提醒，次日早間彙總。"
            override val remindersSummaryOff = "已關閉"
            override val remindersSummaryOn = "已開啟"
            override val remindersSummaryOnQuiet = "已開啟 · 夜間免打擾"
            override val notifAttentionTitle = "需要你處理"
            override val notifAttentionSubtitle = "需要你接管、確認、回答時"
            override val notifResultTitle = "任務結果"
            override val notifResultSubtitle = "任務完成時"
            override val notifProgressTitle = "任務進度"
            override val notifProgressSubtitle = "任務進行中，持續顯示在通知欄"
            override val toastNotifPermissionDenied = "未授予通知權限，可在系統設定中開啟"
            override val toastNotifSettingsUnavailable = "無法開啟系統通知設定"
            override val onboardTitle = "快速啟用"
            override val onboardSubtitle = "開啟以下 6 項即進入滿血狀態；原生基礎能力安裝即預設可用，任一項也可先跳過。"
            override val onboardStepLocationTitle = "允許使用位置資訊"
            override val onboardStepLocationDesc = "查天氣、找附近地點等需要位置的提問會用到，只在你提問時讀取。"
            override val onboardLocationDenied = "未授予定位權限，可在系統設定中開啟"
            override val onboardStep1Title = "允許傳送通知"
            override val onboardStep1Desc = "有重要提醒或需確認時，在系統通知欄通知你。"
            override val onboardStep2Title = "開啟簡訊監聽"
            override val onboardStep2Desc = "讀取收到的簡訊內容，驗證碼絕不記錄。"
            override val onboardStep3Title = "開啟系統通知監聽能力"
            override val onboardStep3Desc = "讀取允許清單內的應用通知，驗證碼絕不記錄。"
            override val onboardStep4Title = "開啟跨應用操作"
            override val onboardStep4Desc = "允許背景操作其他應用；傳訊息與付款仍需你確認。"
            override val onboardStep5Title = "開啟背景手機操作（配對一次）"
            override val onboardStep5Desc = "讓你在用其他 App 時，核桃 AI 也能自己在背景操作手機。點下面按鈕後，跟著提示點一下系統彈窗即可。配對一次就好，需要先連上一個 Wi-Fi（不用能上網）。"
            override val onboardStep5Action = "開始配對"
            override val onboardStep5Repair = "重新配對"
            override val onboardPairPreparing = "正在開啟設定…"
            override val onboardPairConfirm = "請在系統彈窗上點確認"
            override val onboardPairWaiting = "正在開啟無線偵錯和配對視窗，請按提示點確認…"
            override val onboardPairPairing = "已讀到配對碼，正在配對…"
            override val onboardPairConnecting = "配對成功，正在啟動背景手機操作…"
            override val onboardPairManual = "沒有自動讀到配對碼。請開啟系統設定裡的「使用配對碼配對裝置」視窗，把上面的 6 位配對碼和連接埠填在下面。"
            override val onboardPairCodeHint = "6 位配對碼"
            override val onboardPairPortHint = "連接埠（IP 後面的數字）"
            override val onboardPairSubmit = "確認配對"
            override val onboardPairInvalid = "配對碼或連接埠格式不對，請重新輸入"
            override val onboardPairFailA11y = "請先完成第 5 步「開啟跨應用操作」"
            override val onboardPairFailOld = "這台手機系統版本太舊，無法開啟背景手機操作"
            override val onboardPairFailSettings = "沒能自動開啟系統設定，請手動開啟「無線偵錯」後再試"
            override val onboardPairFailPairing = "配對沒成功，請再試一次"
            override val onboardPairFailConnect = "配對成功，但背景手機操作沒啟動起來，請再試一次"
            override val onboardPairFailTimeout = "沒讀到配對碼，請重新開始，或手動填配對碼和連接埠"
            override val onboardGoEnable = "去開啟"
            override val onboardEnabled = "已開啟"
            override val onboardAutoEffective = "返回後自動生效"
            override val onboardFinishAllReady = "全部就緒，開始使用"
            override val onboardSkipEnter = "暫跳過，進入應用"
            override val phoneReauthHint = "應用更新後系統會關閉無障礙授權，重新開啟一次即可。"
            override val sectionLanguage = "語言"
            override val langFollowSystem = "跟隨系統"
            override val langZhHans = "简体中文"
            override val langZhHant = "繁體中文"
            override val langEnglish = "English"
            override val sectionThemeMode = "主題外觀"
            override val themeFollowSystem = "跟隨系統"
            override val themeDark = "深色"
            override val themeLight = "淺色"
            override val sectionAccent = "強調色"
            override val accentApricot = "杏橙"
            override val accentTerracotta = "陶土"
            override val accentMillet = "小米黃"
            override val accentSlateBlue = "灰藍"
            override val toastLangSet: (String) -> String = { "語言已設為「$it」" }
            override val toastThemeSet: (String) -> String = { "主題外觀：$it" }
            override val toastAccentSet: (String) -> String = { "強調色已切換為「$it」" }
            override val backupUnencryptedTitle = "此備份未加密"
            override val backupUnencryptedBody = "匯出的 ZIP 包含憑證、聊天與設定，請妥善保管並在匯入後刪除。"
            override val sectionActions = "操作"
            override val backupExportZip = "匯出本機備份（ZIP）"
            override val backupRestoreZip = "從備份檔案還原"
            override val backupExportedCount: (Int) -> String = { "已匯出本機備份（共 $it 個檔案）" }
            override val backupExportFailed = "匯出備份失敗"
            override val backupRestoredCount: (Int) -> String = { "已還原 $it 個檔案，正在重新載入資料…" }
            override val backupRestoreFailed = "還原備份失敗"
            override val backupConfirmTitle = "覆蓋目前資料？"
            override val backupConfirmBody: (Int) -> String = { "該備份包含 $it 個檔案。還原會取代目前裝置上的聊天紀錄、API Key 與偏好設定，且無法復原。" }
            override val backupReplaceAction = "覆蓋還原"
            override val backupBusyExporting = "匯出中…"
            override val backupBusyRestoring = "還原中…"
            override val backupRestartNote = "還原後會自動重新載入本機設定並生效；為保護隱私，匯入完成後請刪除該 ZIP 備份檔案。"
            override val chatInputPlaceholder = "傳訊息給核桃 AI…"
            override val chatVoiceListening = "正在聆聽…"
            override val chatVoicePreparing = "正在準備離線語音模型…"
            override val chatVoiceTranscribing = "正在離線轉寫…"
            override val chatVoiceTapToStop = "點此完成"
            override val chatVoiceHoldToTalk = "按住說話"
            override val chatVoiceReleaseToSend = "鬆手發送，上移取消"
            override val chatVoiceReleaseToCancel = "鬆手取消發送"
            override val toastVoiceModelNotReady = "離線語音模型未就緒，請先在「設定 → 聽你所聽」中下載"
            override val toastVoiceMicUnavailable = "無法開啟麥克風，請檢查錄音權限或關閉其他佔用應用"
            override val toastVoiceTooShort = "說話時間太短，請再試一次"
            override val toastVoiceNoSpeech = "未辨識到清晰語音，請再試一次"
            override val todoEmptyHint = "暫無進行中的待辦任務"
            override val summaryEmptyHint = "暫無動態摘要卡片"
            override val copy = "複製"
            override val copied = "已複製"
            override val reply = "回覆"
            override val quote = "引用"
            override val selectText = "選取文字"
            override val selectTextHint = "長按或拖動可選取部分文字"
            override val copyAll = "複製全部"
            override val shareText = "分享"
            override val resend = "重新傳送"
            override val retry = "重試"
            override val viewTask = "檢視任務"
            override val delete = "刪除"
            override val back = "返回"
            override val allow = "允許"
            override val deny = "拒絕"
            override val preview = "預覽"
            override val sourceCode = "原始碼"
            override val fullScreen = "全螢幕"
            override val justNow = "剛剛"
            override val todayAt: (String) -> String = { "今天 $it" }
            override val yesterdayAt: (String) -> String = { "昨天 $it" }
            override val monthDayAt: (Int, Int, String) -> String = { m, d, hm -> "${m}月${d}日 $hm" }
            override val yearMonthDayAt: (Int, Int, Int, String) -> String = { y, m, d, hm -> "${y}年${m}月${d}日 $hm" }
            override val toastCopiedMessage = "已複製訊息內容"
            override val toastRetry = "請重試"
            override val channelRootName = "主對話"
            override val channelRootSubtitle = "跨頻道全域視角 · 預設入口"
            override val channelFocusedSubtitle = "專屬聚焦頻道"
            override val drawerSearchEmpty: (String) -> String = { "找不到包含「$it」的聊天紀錄" }
            override val drawerSearchHits: (Int) -> String = { "跨全部頻道找到 $it 筆紀錄" }
            override val drawerSearchLoading = "搜尋中…"
            override val drawerNewChannelTitle = "新增子頻道"
            override val drawerChannelNameLabel = "頻道名稱"
            override val drawerChannelNamePlaceholder = "例如：買房看房 / 健身飲食"
            override val drawerChannelDescLabel = "一句話說明（同時告訴核桃 AI 本頻道聚焦範圍）"
            override val drawerChannelDescPlaceholder = "例如：只聊房源比較、議價與合約避坑"
            override val drawerChannelTemplateLabel = "常用範本（可選）"
            override val drawerChannelTemplates = listOf(
                "工作專案" to "會議紀要、進度推進與待辦拆分",
                "學習筆記" to "讀書思考、知識點整理與覆盤",
                "旅行規劃" to "路線靈感、預算與出行清單",
            )
            override val drawerCreateAndEnter = "建立並進入"
            override val toastChannelCreated: (String) -> String = { "已建立頻道「$it」" }
            override val toastChannelCreateFailed = "背景未連線，建立頻道失敗"
            override val chatNewMessagesDown: (Int) -> String = { "$it 則新訊息 ↓" }
            override val chatBackToBottom = "回到最底 ↓"
            override val chatCamera = "相機"
            override val chatGallery = "相簿"
            override val chatFile = "檔案"
            override val chatPhoto = "圖片"
            override val chatTakePhoto = "拍照"
            override val chatImageIndex: (Int) -> String = { "圖$it" }
            override val chatImagePreview = "圖片預覽"
            override val chatImageLoadFailed = "無法載入原圖（可能已移出本機相簿）"
            override val chatImageSave = "儲存到相簿"
            override val chatImageShare = "分享"
            override val toastImageSaved = "已儲存到相簿"
            override val toastImageSaveFailed = "儲存失敗"
            override val chatImageCopy = "複製圖片"
            override val toastImageCopied = "已複製，可貼上到其他 App"
            override val toastImageCopyFailed = "複製失敗"
            override val chatUnnamedFile = "未命名檔案"
            override val toastOpenCameraFailed = "無法開啟相機"
            override val toastOpenGalleryFailed = "無法開啟相簿"
            override val toastOpenFilePickerFailed = "無法開啟檔案選擇器"
            override val chatBgDelivery: (String) -> String = { "背景交付 · $it" }
            override val chatApprovalConfirmTool: (String) -> String = { "請求確認：$it" }
            override val chatApprovalRequestTitle = "核桃 AI 請求操作確認"
            override val chatDecisionTitle = "等你決定"
            override val chatDecisionTitleMultiple: (Int) -> String = { "有 $it 件事等你決定" }
            override val chatDecisionCustomPlaceholder = "或者直接輸入你的想法…"
            override val chatDecisionEmptyOptionsPlaceholder = "直接輸入你的想法…"
            override val chatDecisionConfirm = "確認送出"
            override val chatDecisionSending = "正在送出…"
            override val chatDecisionLater = "稍後"
            override val chatDecisionExpand = "展開"
            override val chatDecisionDetail = "詳情"
            override val chatDecisionFallbackPrompt = "這件事需要你確認下一步做法"
            override val chatPendingWorking = "正在處理，請稍候…"
            override val chatStatusWorking: (String) -> String = { "正在處理 · $it" }
            override val chatStatusWaiting: (String) -> String = { "等你確認 · $it" }
            override val chatStatusDone: (String) -> String = { "已完成 · $it" }
            override val chatStatusFailed: (String) -> String = { "未完成 · $it" }
            override val chatStatusStopped: (String) -> String = { "已停止 · $it" }
            override val chatStatusWorkingShort = "正在處理…"
            override val chatStatusWaitingShort = "等你確認"
            override val chatStatusDoneShort = "已完成"
            override val chatStatusFailedShort = "未完成"
            override val chatStatusStoppedShort = "已停止"
            override val chatTaskActionStop = "停止"
            override val chatTaskActionView = "查看"
            override val chatApprovalAllowOnce = "允許一次"
            override val chatApprovalQueueLabel: (Int, Int) -> String = { cur, total -> "第 $cur / $total 個" }
            override val chatConnectHelpTitle = "需要你幫忙"
            override val chatConnectSkipHint = "跳過的話這一步不會完成，之後可以再點開。"
            override val chatConnectSkip = "先不用"
            override val chatConnectActionFallback = "去設定"
            override val chatConnectOAuthFallback = "去連結"
            override val chatConnectResolving = "正在處理…"
            override val chatReceiptViewTask = "查看任務"
            override val chatReceiptRetry = "重試"
            override val chatReceiptReopen = "重新發起"
            override val chatReceiptConnected = "已連上"
            override val chatReceiptConnectedAccount: (String) -> String = { "已連上（$it）" }
            override val chatReceiptConnectSkipped = "已跳過 · 這一步沒有執行"
            override val chatReceiptConnectExpired = "已逾時，未完成"
            override val chatReceiptConnectFailed: (String) -> String = { "沒辦成：$it" }
            override val chatReceiptConnectFailedGeneric = "沒辦成，請稍後再試"
            override val chatReceiptApprovalAllowed = "已允許"
            override val chatReceiptApprovalDenied = "已拒絕"
            override val chatReceiptApprovalTimeout = "已逾時，操作已自動取消"
            override val chatReceiptReinitiateMessage: (String) -> String = { "請重新發起：$it" }
            override val chatPendingStop = "停止"
            override val chatPendingStopping = "正在停止…"
            override val chatReceiptReplyStopped = "你已停止本次回覆"
            override val chatReceiptResend = "重新傳送"
            override val chatReceiptStoppedSubjectFallback = "上一則訊息"
            override val toastStopReplyFailed = "停止回覆失敗，請稍後再試"
            override val chatInteractiveView = "互動檢視"
            override val chatEmptyRootTitle = "你好，我是核桃 AI"
            override val chatEmptyRootSubtitle = "直接傳訊息就行。複雜的事交給我背景去跑，聊出的結論會自動沉澱到摘要。"
            override val chatEmptySubChannelSubtitle: (String) -> String = { "「$it」裡還沒有訊息，這裡的對話不會刷進主對話。" }
            override val chatEmptyConfigureKeyBtn = "設定 DeepSeek API Key"
            override val chatEmptyPrompts = listOf(
                "晚餐吃點什麼清淡又快手的",
                "明早 8 點提醒我帶體檢報告",
                "週末帶家人去周邊逛逛，給 3 個方案",
                "幫我把這段聊天記成待辦和重點",
            )
            override val chatDiagram = "圖形"
            override val chatMermaidFullscreenTitle = "Mermaid 圖表（支援雙指縮放拖曳）"
            override val fileTypePdf = "PDF 文件"
            override val fileTypeWord = "Word 文件"
            override val fileTypeSpreadsheet = "試算表"
            override val fileTypePresentation = "簡報"
            override val fileTypePlainText = "純文字"
            override val fileTypeCode = "程式碼檔案"
            override val fileTypeArchive = "壓縮檔"
            override val fileTypeAudio = "音訊檔案"
            override val fileTypeVideo = "影片檔案"
            override val fileTypeImage = "圖片檔案"
            override val fileTypeLocal = "本機檔案"
            override val todoChannelFilterHint: (String) -> String = { "僅顯示「$it」頻道的背景任務" }
            override val todoNeedsYou = "等你處理"
            override val todoRunningInBg = "背景執行中"
            override val todoEmptyDesc = "目前沒有待處理的背景任務，可在下方直接指派一個"
            override val todoStopped = "已停止"
            override val todoScheduled = "定時提醒"
            override val scheduleStatusActive = "生效中"
            override val scheduleStatusPaused = "已暫停"
            override val scheduleStatusEnded = "已結束"
            override val schedulePause = "暫停"
            override val scheduleResume = "恢復"
            override val scheduleRunNow = "立即執行"
            override val scheduleDelete = "刪除"
            override val scheduleNextRun = "下次觸發"
            override val scheduleLastRun = "上次觸發"
            override val schedulePromptLabel = "執行指令"
            override val toastSchedulePaused = "已暫停該定時提醒"
            override val toastScheduleResumed = "已恢復該定時提醒"
            override val toastScheduleTriggered = "已立即觸發該定時提醒"
            override val toastScheduleDeleted = "已刪除該定時提醒"
            override val toastScheduleActionFailed = "定時提醒操作失敗"
            override val todoAddPlaceholder = "新增背景任務…"
            override val todoFromChannelHint: (String) -> String = { "來源：$it · 點擊查看或補充指示" }
            override val todoWorkerWaiting = "背景助手正在等你決定："
            override val todoReplyWorkerPlaceholder = "直接回覆背景助手（不打擾主聊天）"
            override val todoStopTask = "停止此任務"
            override val todoMenuReply = "回覆"
            override val todoRetryTask = "重新執行"
            override val todoResumeTask = "恢復任務"
            override val todoDeleteTask = "刪除任務"
            override val todoCollapse = "收合"
            override val todoLiveScreen = "即時畫面"
            override val taskStatusReady = "待查看"
            override val taskStatusNeedsInput = "等你確認"
            override val taskStatusFailed = "失敗"
            override val taskStatusStopped = "已停止"
            override val taskStatusQueued = "排隊中"
            override val taskStatusRunning = "進行中"
            override val toastTaskDispatched = "已交由背景助手處理"
            override val toastTaskDispatchFailed = "背景未連線，指派任務失敗"
            override val toastTaskReplied = "已傳給背景助手繼續處理"
            override val toastTaskReplyFailed: (String) -> String = { "回覆任務失敗：$it" }
            override val toastTaskStopped = "已停止任務"
            override val toastTaskStopFailed = "停止任務失敗"
            override val toastTaskDeleted = "已刪除任務"
            override val toastTaskResumed = "已恢復任務"
            override val toastTaskResumeFailed = "恢復任務失敗"
            override val phoneControlTitle = "手機操控"
            override val phoneStatusConfirm = "待確認"
            override val phoneStatusHandoff = "待接管"
            override val phoneStatusQueued = "排隊中"
            override val phoneStatusRunning = "執行中"
            override val phoneStatusDone = "已完成"
            override val phoneStatusStopped = "已中止"
            override val phoneStatusIncomplete = "未完成"
            override val phonePrepareAction: (String, String) -> String = { action, target -> "準備${action}「${target}」" }
            override val phoneWaitingScreen = "等待主螢幕釋放中…"
            override val phoneInspectingScreen = "正在檢視目前螢幕…"
            override val phoneCollapseSteps = "收合步驟 ▲"
            override val phoneExpandSteps: (Int) -> String = { "展開全部 $it 步 ▼" }
            override val phoneEmergencyStop = "急停"
            override val phoneSensitiveConfirmTitle = "敏感操作確認"
            override val phoneAllowOnce = "允許本次"
            override val phoneAllowThisTask = "允許本任務操作"
            override val phoneHandoffNeeded: (String) -> String = { raw ->
                val t = raw.trim()
                if (Regex("Shizuku|shizuku|虛擬屏|虚拟屏|後台助手|后台助手|ADB|adb|USB|Shell").containsMatchIn(t)) {
                    "這一步需要你在手機上按提示完成授權，弄好後點「好了，繼續」。"
                } else {
                    "需要你親自處理：$t"
                }
            }
            override val phoneIWillHandle = "我去處理"
            override val phoneDoneContinue = "好了，繼續"
            override val phoneLiveScreenTitle = "手機即時畫面"
            override val phoneLiveScreenHeader = "即時手機畫面"
            override val phoneLiveScreenBack = "返回"
            override val phoneScreenLive = "即時"
            override val phoneScreenFrozen = "畫面已定格"
            override val phoneTapToZoom = "點擊放大"
            override val phoneWaitingFrame = "等待畫面…"
            override val phoneFinishedInApp: (String) -> String = { "已在「$it」結束操作" }
            override val phoneFinishedGeneric = "手機操作已結束"
            override val phoneLastFrameThumb = "末幀縮圖"
            override val phoneCollapseRecords: (Int) -> String = { "收合 $it 筆操作紀錄 ▲" }
            override val phoneExpandRecords: (Int) -> String = { "檢視 $it 筆操作紀錄 ▼" }
            override val toastPhoneConfirmAllowed = "已允許本次操作，繼續執行"
            override val toastPhoneConfirmDenied = "已拒絕該敏感操作"
            override val toastPhoneConfirmFailed: (String) -> String = { "提交確認失敗：$it" }
            override val toastPhoneResumed = "已通知核桃 AI 繼續執行"
            override val toastPhoneResumeFailed: (String) -> String = { "恢復執行失敗：$it" }
            override val toastPhoneStopped = "已急停手機操控"
            override val toastPhoneStopFailed: (String) -> String = { "急停失敗：$it" }
            override val toastApprovalAllowed = "已允許該操作"
            override val toastApprovalDenied = "已拒絕該操作"
            override val toastApprovalFailed: (String) -> String = { "審批提交失敗：$it" }
            override val summaryBlankHint = "空白摘要，點擊開始書寫…"
            override val summaryPinned = "已釘選"
            override val summaryAll = "全部摘要"
            override val summaryEmptyChannel = "目前頻道暫無摘要，點擊右下角 + 新增"
            override val summaryCalendarMonth: (Int, Int) -> String = { y, m -> "${y}年${m}月" }
            override val summaryCalendarToday = "今天"
            override val summaryCountBadge: (Int) -> String = { "$it 篇" }
            override val summaryWeekdays = listOf("一", "二", "三", "四", "五", "六", "日")
            override val summaryDayCountShort: (Int) -> String = { "${it}篇" }
            override val summaryMonthDay: (Int, Int) -> String = { m, d -> "${m}月${d}日" }
            override val summaryNoRecords = "無紀錄"
            override val summaryDayCountLabel: (Int) -> String = { "$it 篇摘要" }
            override val summaryEmptyDayHint = "這一天還沒有沉澱摘要，點右下角 + 可手動記錄"
            override val summaryChannelFilterHint: (String) -> String = { "僅顯示「$it」頻道內的摘要" }
            override val summaryUntitled = "無標題摘要"
            override val summaryAutoSaved = "已自動儲存"
            override val summarySaving = "儲存中…"
            override val summarySaveFailed = "儲存失敗"
            override val summaryUpdatedByUser = "你手動編輯"
            override val summaryUpdatedByAgent = "核桃 AI 更新"
            override val summaryBlockHeading = "標題"
            override val summaryBlockBody = "正文"
            override val summaryBlockList = "• 清單"
            override val summaryBlockTodo = "☑ 待辦"
            override val summaryBlockConclusion = "❝ 結論"
            override val summaryHeadingPlaceholder = "小標題"
            override val summaryConclusionPlaceholder = "寫下拍定的核心結論…"
            override val summaryListPlaceholder = "清單要點…"
            override val summaryTodoPlaceholder = "待辦事項…"
            override val summaryBodyPlaceholder = "輸入正文…"
            override val summaryQuoteLabel: (String) -> String = { "摘要·$it" }
            override val summaryDeleteConfirmTitle = "刪除這條摘要？"
            override val summaryDeleteConfirmBody = "刪除後無法復原。"
            override val summaryDeleteDontAskAgain = "不再提示"
            override val toastSummaryCreateFailed = "背景未連線，新增摘要失敗"
            override val toastSummaryUpdateFailed = "儲存摘要失敗，已恢復原內容"
            override val toastSummaryDeleteFailed = "刪除摘要失敗，已恢復"
            override val toastSummaryPinFailed = "更新釘選狀態失敗，已恢復"
            override val toastSummaryDeleted = "已刪除摘要"
            override val toastSummaryPinned = "已釘選摘要"
            override val toastSummaryUnpinned = "已取消釘選"
            override val toastSummaryQuoted: (String) -> String = { "已將「$it」引用到輸入框" }
            override val toastTaskHandback = "已將你的補充需求轉交主對話處理"
            override val engineBootingMessage = "正在啟動核桃 AI 服務…"
            override val engineReadyToast: (String) -> String = { "核桃 AI 已就緒（$it）" }
            override val engineLabelDeepSeek = "DeepSeek"
            override val apiKeyMissingBanner = "未配置 DeepSeek API Key · 點擊前往設定"
            override val chatInputPlaceholderMissingKey = "請先配置 API Key 後開始對話"
            override val toastBackendDisconnected = "服務暫時沒連上，內容已退回輸入框"
            override val toastSendFailedEngineStarting = "核桃 AI 正在準備中，內容已保留在輸入框，請稍後再試"
            override val toastSendFailedTimeout = "傳送逾時，內容已退回輸入框，請重試"
            override val toastSendFailedServer: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "服務暫時沒有回應，內容已退回輸入框，請稍後重試"
                else "服務暫時沒有回應（$msg），內容已退回輸入框"
            }
            override val toastSendFailedHttp: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "傳送未成功，內容已退回輸入框，請稍後重試"
                else "傳送未成功（$msg），內容已退回輸入框"
            }
            override val toastSendFailedAttachment: (String) -> String = { reason ->
                if (reason.isBlank()) "附件儲存失敗，內容已退回輸入框"
                else "附件儲存失敗（$reason），內容已退回輸入框"
            }
            override val toastSendFailedGeneric: (String) -> String = { reason ->
                "傳送失敗（$reason），內容已退回輸入框"
            }
            override val runtimeServiceNotifText = "核桃 AI 正在背景執行"
            override val runtimeServiceChannelName = "核桃 AI 背景服務"
            override val runtimeServiceChannelDesc = "維持手機本機背景服務與任務執行持續運作"
            override val backupCannotReadFile = "無法讀取所選檔案"
            override val backupCannotWriteFile = "無法寫入目標檔案"
            override val backupFileTooLarge: (Long) -> String = { maxMb ->
                "備份檔案超過 ${maxMb} MB 上限，無法還原"
            }
            override val ambientModeLabel = "回應模式"
            override val ambientModeOff = "關閉"
            override val ambientModePassive = "被動監聽"
            override val ambientModeActive = "主動回應"
            override val ambientModeSwitched: (String) -> String = { "環境監聽已切換為「$it」" }
            override val ambientBucketHint: (Int) -> String = { "已暫存 $it 段" }
            override val qwenTitle = "Qwen API Key"
            override val qwenStatusNotConfigured = "未設定"
            override val qwenStatusConfigured = "已設定"
            override val qwenIntroNote = "只在主動回應時呼叫；被動監聽只用手機本機辨識。"
            override val qwenApiKeyLabel = "API Key"
            override val qwenApiKeyPlaceholder = "貼上阿里雲百煉 API Key"
            override val qwenApiKeySaved = "已儲存（基於安全不顯示明文）"
            override val qwenApiKeyKeepHint = "留空表示保留目前已儲存的 Key"
            override val qwenRegionLabel = "服務區域"
            override val qwenRegionBeijing = "北京"
            override val qwenRegionSingapore = "新加坡"
            override val qwenWorkspaceLabel = "業務空間 ID"
            override val qwenWorkspacePlaceholder = "例如 ws-xxxxxxxxxxxxxxxx"
            override val qwenWorkspaceHint = "在阿里雲百煉控制台「業務空間資訊」中可以找到業務空間 ID。"
            override val qwenModelLabel = "使用模型"
            override val qwenModelHint = "一般保持預設即可。"
            override val qwenTestConnection = "測試連線"
            override val qwenTesting = "正在測試連線…"
            override val qwenTestSuccess = "連線成功"
            override val qwenTestFailed: (String) -> String = { "連線失敗：$it" }
            override val qwenTestEngineStarting = "本機服務正在啟動，請稍後再試"
            override val apiKeyClear = "清除 Key"
            override val qwenUsageTitle = "用量管理"
            override val qwenUsageConnection = "雲端連線"
            override val qwenUsageConnected = "已連線"
            override val qwenUsageDisconnected = "未連線"
            override val qwenUsageUploaded = "本次主動回應已上傳語音"
            override val qwenUsageSeconds: (String) -> String = { "$it 秒" }
            override val qwenSaved = "已儲存，正在重新連線引擎"
            override val qwenNeedKey = "請填寫 API Key"
            override val qwenNeedWorkspace = "請填寫業務空間 ID"
            override val doubaoTitle = "豆包即時語音"
            override val doubaoIntroNote = "只在主動回應時呼叫；被動監聽只用手機本機辨識。使用前需在火山引擎控制台「開通管理」裡開通 Doubao-Seed-Realtime-1.0。"
            override val doubaoApiKeyPlaceholder = "貼上火山引擎豆包語音 API Key"
            override val doubaoModelHint = "一般保持預設 1.3.0.0 即可。"
            override val doubaoNeedKey = "請填寫豆包 API Key"
            override val realtimeUseThis = "設為目前即時模型"
            override val realtimeInUse = "目前使用中"
            override val ambientTacticalNeedsDoubao = "開啟主動回應前，請先設定豆包即時語音"
            override val ambientTacticalNeedsOnDeviceModel = "端側主動回應模型尚未就緒，暫不可用"
            override val ambientTacticalUnavailable = "目前主動回應能力未就緒，僅支援被動監聽"
            override val consentTitle = "開啟主動回應前，請確認"
            override val consentBody = "開啟「主動回應」後，手機周圍的聲音會即時傳送給你選擇的雲端即時模型（阿里雲通義千問或火山引擎豆包），用來產生提醒。\n「被動監聽」只在手機本機轉寫，不上傳聲音。\n你可以隨時切換到關閉或被動監聽。"
            override val consentAgree = "同意並開啟"
            override val consentDecline = "先不開啟"
            override val consentRevoked = "已撤回授權，主動回應已轉為被動監聽"
            override val ambientConsentManage = "雲端音訊授權"
            override val ambientConsentGranted = "已同意上傳你和旁人的聲音到所選雲端即時模型"
            override val ambientConsentNotGranted = "未同意上傳聲音，主動回應不可用"
            override val ambientConsentRevoke = "撤回授權"
            override val ambientTacticalNeedsConsent = "開啟主動回應前，需要先同意雲端音訊授權"
            override val ambientTacticalNeedsQwen = "開啟主動回應前，請先設定豆包即時語音"
            override val ambientTacticalNeedsModel = "本機辨識模型尚未就緒，無法開啟主動回應"
            override val ambientGoConfigure = "去設定"
            override val ambientGoGrant = "查看授權"
            override val socialConnecting = "正在連線..."
            override val socialConnected = "主動回應中"
            override val socialReconnecting = "連線中斷，正在重連..."
            override val socialDegraded = "已降級為被動監聽"
            override val ambientModePickerTitle = "回應模式"
            override val ambientEnableFailed: (String) -> String = { "開啟失敗：$it" }
            override val ambientNotifPassiveText = "僅本機處理人聲，不上傳原始音訊"
            override val ambientNotifTacticalText = "主動回應中：手機周圍的聲音會即時上傳雲端"
            override val voiceEnrollPrompts = listOf(
                "今天天氣不錯，幫我留意一下周圍的對話。",
                "如果開會或者面試有人提問，隨時給我提個醒。",
                "記住我現在的聲音，以後只把我的話標成我自己。",
            )
            override val voiceEnrollTitle: (Int, Int) -> String = { step, total -> "錄製你的聲音（$step/$total）" }
            override val voiceEnrollSubtitle = "聲紋特徵只儲存在本機，不會上傳。用於區分「你」和「旁人 A / B」。"
            override val voiceEnrollQuote: (String) -> String = { "「$it」" }
            override val voiceEnrollSkip = "先跳過"
            override val voiceEnrollStartBtn = "開始讀這一句"
            override val voiceEnrollRecordingBtn = "錄音中…"
            override val voiceEnrollTipIdle = "點擊下方按鈕後，用平時說話的音量讀出這句話"
            override val voiceEnrollTipRecording = "正在錄音，請自然讀出上方句子…"
            override val voiceEnrollTipRetry = "聲音偏小或聲紋模型未就緒，請再試一次"
            override val voiceEnrollTipNext = "很好！繼續讀下一句"
            override val voiceEnrollTipMergeFailed = "聲紋合併失敗，請重新錄製"
            override val engineOfflineBanner = "服務暫未連線 · 點擊重試"
            override val engineRetryingBanner = "正在重新連線服務…"
            override val engineOfflineMessage = "服務暫未連線，點擊重試即可恢復。"
            override val engineRetryingToast = "正在重新連線服務…"
            override val engineRetryConnect = "重試連線"
            override val bgScreenSection = "背景虛擬螢幕（不打擾模式）"
            override val bgModeOff = "關閉"
            override val bgModeHelper = "USB 助手"
            override val bgModeShizuku = "Shizuku"
            override val bgModeRoot = "Root"
            override val bgModeAdb = "無線"
            override val bgCopyUsbCommand = "複製電腦啟動指令"
            override val toastUsbCommandCopied = "已複製啟動指令，請在電腦終端執行"
            override val bgShizukuGrant = "授權 Shizuku"
            override val bgAdbPair = "無線偵錯配對"
            override val bgAdbConnect = "連線 ADB"
            override val bgReconnect = "重新連線"
            override val bgRefresh = "重新整理"
            override val shellSection = "Android Shell 工具"
            override val shellToggleTitle = "啟用 Android Shell"
            override val shellToggleDesc = "允許核桃 AI 透過 Shizuku 或無線偵錯執行本機 Shell 指令（執行前需確認）"
            override val shellConnect = "連線"
            override val shellConnectedUid: (Int) -> String = { "已連線 · UID $it" }
            override val ambientStateStopped = "未開啟"
            override val ambientStateRunning = "正在旁聽"
            override val ambientStateWaitingEngine = "等待服務就緒"
            override val ambientStatePausedConflict = "已暫停（通話/錄音中）"
            override val ambientStatePausedPlayback = "已暫停（媒體外放中）"
            override val ambientStatePausedLowBattery = "已暫停（電量低）"
            override val ambientStatePausedQuietHours = "已暫停（夜間靜默）"
            override val ambientStateNeedsUserResume = "需要點一下恢復"
            override val ambientStateModelMissing = "語音模型未就緒"
            override val ambientStateDegraded = "推理異常，已降級"
            override val ambientModelPreparing: (String, Int) -> String = { file, pct -> "正在準備${file}（${pct}%）" }
            override val ambientModelDownloadWifi = "下載離線語音模型（約 200MB · Wi-Fi）"
            override val ambientModelDownloadCellular = "使用行動網路下載"
            override val ambientVoiceprintRecorded = "本人聲紋：已錄製（重錄）"
            override val ambientVoiceprintEnroll = "錄製本人聲紋（區分你與旁人）"
            override val ambientBatteryUnrestricted = "電池無限制"
            override val ambientBatteryTitle = "防止背景被手機停掉"
            override val ambientBatteryDesc = "設為「不受限制」後，鎖屏或切出應用也能繼續旁聽，不容易被系統自動關掉。"
            override val ambientBatteryAction = "去設定"
            override val ambientBatteryStatusLabel = "背景防中斷"
            override val ambientBatteryReady = "已開啟"
            override val ambientModelDeleting = "正在刪除…"
            override val ambientModelDelete = "刪除模型"
            override val ambientModelDeleteWithSize: (Long) -> String = { "刪除模型(${it}MB)" }
            override val voiceprintManageTitle = "聲紋管理"
            override val voiceprintManageSummary: (Boolean, Int, Int) -> String = { hasMe, known, pending ->
                val parts = mutableListOf<String>()
                parts += if (hasMe) "已錄本人" else "未錄本人"
                if (known > 0) parts += "${known}位熟人"
                if (pending > 0) parts += "${pending}位待認領"
                parts.joinToString(" · ")
            }
            override val voiceprintSectionMe = "我的聲紋"
            override val voiceprintMeLabel = "我（本人）"
            override val voiceprintMeRecorded = "已錄入，用於區分你與旁人"
            override val voiceprintMeNotRecorded = "未錄入，錄入後可識別你與旁人"
            override val voiceprintRecordAction = "錄入"
            override val voiceprintRerecordAction = "重錄"
            override val voiceprintSectionKnown = "已認識的人"
            override val voiceprintAddKnown = "+ 新增熟人"
            override val voiceprintKnownEmpty = "尚未錄入熟人聲紋，可手動新增或從下方「最近聽到」一鍵認領。"
            override val voiceprintSectionPending = "最近聽到 · 待認領（24小時內）"
            override val voiceprintPendingEmpty = "24 小時內暫無未認領的新聲音。"
            override val voiceprintPendingSpeaker: (String) -> String = { "旁人$it" }
            override val voiceprintPlaySample = "試聽"
            override val voiceprintStopSample = "停止"
            override val voiceprintEditAction = "編輯"
            override val voiceprintClaimAction = "命名入庫"
            override val voiceprintIgnoreAction = "忽略"
            override val voiceprintNameLabel = "稱呼"
            override val voiceprintNamePlaceholder = "例如：張三、主管、太太"
            override val voiceprintNoteLabel = "身分/關係備註（選填）"
            override val voiceprintNotePlaceholder = "例如：直屬主管、產品經理（協助 AI 理解語境）"
            override val voiceprintSaveAction = "儲存"
            override val voiceprintDeleteConfirmTitle = "刪除此聲紋？"
            override val voiceprintDeleteConfirmBody: (String) -> String = { "刪除後，再次聽到「$it」的聲音將不再自動識別其身分。" }
            override val voiceprintToastSaved = "聲紋已儲存"
            override val voiceprintToastDeleted = "已刪除聲紋"
            override val voiceprintToastClaimed: (String) -> String = { "已將聲音入庫為「$it」" }
            override val voiceprintAddKnownDialogTitle = "新增熟人聲紋"
            override val voiceprintEditDialogTitle = "編輯聲紋資訊"
            override val voiceprintClaimDialogTitle = "命名並入庫"
            override val voiceprintNextRecord = "下一步：錄聲紋"
            override val voiceprintEnrollPersonSubtitle: (String) -> String = { "請讓「$it」依序朗讀以下短句，僅儲存在本機。" }
            override val voiceprintModelNotReadyHint = "離線語音引擎準備中，就緒後可錄製新聲紋。"
            override val toastVoiceprintSaved = "本人聲紋已儲存在本機"
            override val shellStatusDisabled = "未啟用"
            override val shellStatusShizukuMissing = "未安裝 Shizuku"
            override val shellStatusShizukuStopped = "Shizuku 未執行"
            override val shellStatusPermissionRequired = "需要 Shizuku 授權"
            override val shellStatusAdbNotPaired = "無線偵錯未配對"
            override val shellStatusNotConnected = "未連線"
            override val shellErrorBusy = "操作進行中，請稍候"
            override val shellErrorCancelled = "連線已取消"
            override val shellErrorConnectFailed = "連線失敗，請確認權限或無線偵錯已開啟"
            override val shellErrorCleanupFailed = "清理舊連線失敗，請重試"
            override val shellErrorInvalidArgs = "參數無效"
            override val shellErrorTransportLost = "連線已中斷，請重新連線"
            override val shellErrorIdentityChanged = "授權身分已變更，請重新連線"
            override val shellShizukuNeedInstallOrStart = "無法發起授權，請先安裝並啟動 Shizuku 服務"
            override val toastFileTooLarge = "檔案超過 10MB 上限，暫不支援直接上傳"
            override val toastFileShareFailed = "無法分享該路徑下的檔案"
            override val toastFileNoApp = "找不到可開啟此類型檔案的應用程式"
            override val toastFileOpenFailed: (String) -> String = { "無法開啟檔案：$it" }
            override val toastFileInvalidPath = "檔案路徑無效"
            override val toastFileDownloadFailed = "檔案不存在或下載失敗"
            override val toastFileNotFound = "檔案不存在或已被移除"
            override val unknownError = "未知錯誤"
        }

        val EN: WalnutStrings = object : WalnutStrings {
            override val appName = "Walnut AI"
            override val tabChat = "Chat"
            override val tabTodo = "Todo"
            override val tabSummary = "Summary"
            override val drawerChannels = "Channels"
            override val drawerNewChannel = "New Channel"
            override val drawerSearchPlaceholder = "Search chat history…"
            override val drawerSettings = "Settings"
            override val settingsTitle = "Settings"
            override val sectionEngine = "Model & Engine"
            override val engineApiKey = "DeepSeek API Key"
            override val engineStatusLive = "Ready"
            override val engineStatusUnconfigured = "API Key required"
            override val engineStatusBooting = "Starting…"
            override val engineStatusOffline = "Offline"
            override val apiKeyPlaceholder = "Enter sk-... DeepSeek API Key"
            override val cancel = "Cancel"
            override val saveAndRestartEngine = "Save & Apply"
            override val toastApiKeySaved = "Saved, applying changes…"
            override val toastApiKeyCleared = "API Key cleared; configure a key to continue"
            override val toastApiKeyRequired = "Please configure your DeepSeek API Key first"
            override val engineAgentUsage = "Walnut AI Usage"
            override val engineAgentUsageDetail: (String) -> String = { used ->
                "Today: $used Tokens"
            }
            override val engineUsageAndBalance = "DeepSeek Usage & Balance"
            override val usageSheetTitle = "Usage & Balance"
            override val usageSectionContext = "Context Window"
            override val usageContextWaiting = "Context usage appears after your first turn"
            override val usageContextNearFull = "Near context limit — earlier turns will auto-compact"
            override val usageSectionToday = "Today's Intensity"
            override val usageStatInput = "Input"
            override val usageStatOutput = "Output"
            override val usageStatCacheHit = "Cache Hit"
            override val usageTodaySummary: (Int, String) -> String = { calls, total ->
                "$calls requests · $total total tokens"
            }
            override val usageInputIncludesCache = "Input includes cache hits"
            override val usageSectionBalance = "DeepSeek Balance"
            override val balancePrefix = "Balance "
            override val balancePaid: (String) -> String = { "Paid $it" }
            override val balanceGranted: (String) -> String = { "Bonus $it" }
            override val balanceLowTag = "Low balance"
            override val balanceUnavailableTag = "Insufficient balance"
            override val balanceTopUp = "Top up"
            override val balanceKeyRequired = "Configure an API Key to check balance"
            override val balanceInvalidKey = "Invalid API Key — unable to check balance"
            override val balanceInvalidKeyShort = "Invalid Key"
            override val balanceChecking = "Checking balance…"
            override val balanceCheckFailed = "Unable to check balance right now"
            override val balanceAlertLabel = "Low balance alert"
            override val balanceAlertOff = "Off"
            override val balanceAlertBelow: (String) -> String = { "Below $it" }
            override val balanceBannerRemaining: (String) -> String = { "Only $it left" }
            override val balanceBannerDepleted = "DeepSeek balance depleted"
            override val balanceBannerTopUpHint = "Top up to resume"
            override val balanceOpenBrowserFailed = "Couldn't open browser — visit platform.deepseek.com to top up"
            override val sectionSmartPrivacy = "Intelligence & Privacy"
            override val listenTitle = "Event Listening"
            override val crossAppTitle = "Phone Control"
            override val sectionEmbodiment = "Ambient Listening"
            override val ambientTitle = "Hear What You Hear"
            override val ambientSummaryOff = "Off"
            override val sectionGeneral = "General"
            override val remindersTitle = "Reminders"
            override val appearanceTitle = "Appearance & Language"
            override val backupTitle = "Data & Backup"
            override val backupValueHint = "Import / Export"
            override val listenSummaryAllOff = "All off"
            override val listenSummaryAllOn: (Int) -> String = { "All enabled ($it)" }
            override val listenSummaryCount: (Int) -> String = { "$it enabled" }
            override val listenAllowedRatio: (Int, Int) -> String = { enabled, total -> "Allowed $enabled / $total" }
            override val listenEnableAll = "Enable All"
            override val listenDisableAll = "Disable All"
            override val listenSearchPlaceholder = "Search SMS or installed apps"
            override val listenPageIntro = "When enabled, Walnut AI watches for important updates like bills, pickup codes, and travel changes. Verification codes are never saved."
            override val listenSmsName = "SMS"
            override val listenSmsTag = "Native"
            override val listenSmsTip = "Bills, tickets, pickup codes · OTPs never stored"
            override val listenAmbientName = "Surrounding Sound"
            override val listenAmbientTip = "Transcribe nearby speech for notes and live cues"
            override val listenSystemSourcesLabel = "Core Event Sources"
            override val listenThirdPartyAppsLabel = "Third-Party App Notifications"
            override val listenLoadingApps = "Scanning third-party apps…"
            override val listenNoThirdPartyApps = "No third-party apps installed"
            override val listenNoMatchingApps = "No matching apps found"
            override val listenNoticeAccessTitle = "Notification Access Required"
            override val listenNoticeAccessBody = "Grant system notification access to receive events from enabled apps."
            override val listenGoGrant = "Enable"
            override val listenToastAllOn = "Enabled all listening targets"
            override val listenToastAllOff = "Disabled all listening targets"
            override val listenToastSmsDenied = "SMS permission denied; enable it in system app permissions"
            override val appLinkLoadingApps = "Scanning installed apps…"
            override val appLinkNoAppsFound = "No matching apps found"
            override val listenToastMicDenied = "Microphone permission denied; enable it in system app permissions"
            override val crossAppToggleTitle = "Allow Phone Control"
            override val crossAppToggleDesc = "Let Walnut AI check orders, fill drafts, and handle everyday tasks for you."
            override val crossAppSummaryOff = "Off"
            override val crossAppSummaryOn = "On"
            override val crossAppSummaryNeedGrant = "Permission needed"
            override val crossAppSystemAuthLabel = "Permission Status"
            override val crossAppSystemReady = "Enabled"
            override val crossAppNeedAuthTitle = "One more step: enable in System Settings"
            override val crossAppNeedAuthBody = "Tap below to open Settings, find Walnut AI and turn it on, then return here."
            override val crossAppNeedAuthBtn = "Enable"
            override val crossAppSafetyTitle = "Safety Baseline (Always On)"
            override val crossAppSafetyRule1 = "· Alipay, banking, and password screens are never touched."
            override val crossAppSafetyRule2 = "· Messaging people, payments, and deletions always require your confirmation."
            override val crossAppOpenA11yFailed = "Unable to open Accessibility settings"
            override val remindersMasterTitle = "Allow System Notifications"
            override val remindersMasterDesc = "Notify you in the notification shade for important bills, travel updates, task results, or confirmations."
            override val remindersNightQuietTitle = "Night Quiet Hours"
            override val remindersNightQuietDesc = "23:00 – 07:00 pause push alerts and summarize in the morning."
            override val remindersSummaryOff = "Off"
            override val remindersSummaryOn = "On"
            override val remindersSummaryOnQuiet = "On · Quiet hours"
            override val notifAttentionTitle = "Needs Your Attention"
            override val notifAttentionSubtitle = "When takeover, approval, or reply is needed"
            override val notifResultTitle = "Task Results"
            override val notifResultSubtitle = "When a task completes"
            override val notifProgressTitle = "Task Progress"
            override val notifProgressSubtitle = "Ongoing status in the notification shade"
            override val toastNotifPermissionDenied = "Notification permission denied; enable it in System Settings"
            override val toastNotifSettingsUnavailable = "Unable to open system notification settings"
            override val onboardTitle = "Quick Setup"
            override val onboardSubtitle = "Enable these 6 items for full capabilities; native capabilities work out of the box, and any step can be skipped."
            override val onboardStepLocationTitle = "Allow Location"
            override val onboardStepLocationDesc = "Used for weather and nearby-place questions, and only read when you ask."
            override val onboardLocationDenied = "Location permission denied; enable it in System Settings"
            override val onboardStep1Title = "Allow Notifications"
            override val onboardStep1Desc = "Alert you in the notification shade for important updates or approvals."
            override val onboardStep2Title = "Enable SMS Listening"
            override val onboardStep2Desc = "Read incoming SMS messages; verification codes are never stored."
            override val onboardStep3Title = "Enable App Notification Listening"
            override val onboardStep3Desc = "Read notifications from allowed apps; verification codes are never stored."
            override val onboardStep4Title = "Enable Cross-App Control"
            override val onboardStep4Desc = "Operate other apps in the background; messages and payments still need confirmation."
            override val onboardStep5Title = "Enable Background Phone Control (pair once)"
            override val onboardStep5Desc = "Lets Walnut AI operate your phone in the background while you use other apps. Tap the button below and confirm the system prompts. Pairing is needed once, and requires a Wi-Fi connection (internet not required)."
            override val onboardStep5Action = "Start Pairing"
            override val onboardStep5Repair = "Pair Again"
            override val onboardPairPreparing = "Opening Settings…"
            override val onboardPairConfirm = "Tap Confirm on the system prompt"
            override val onboardPairWaiting = "Opening Wireless debugging and the pairing window; confirm the prompts…"
            override val onboardPairPairing = "Pairing code found, pairing…"
            override val onboardPairConnecting = "Paired. Starting background phone control…"
            override val onboardPairManual = "Could not read the pairing code automatically. Open \"Pair device with pairing code\" in Settings and enter the 6-digit code and port below."
            override val onboardPairCodeHint = "6-digit pairing code"
            override val onboardPairPortHint = "Port (digits after the IP)"
            override val onboardPairSubmit = "Pair"
            override val onboardPairInvalid = "Invalid pairing code or port"
            override val onboardPairFailA11y = "Complete step 5 first: Enable Cross-App Control"
            override val onboardPairFailOld = "This Android version is too old for background phone control"
            override val onboardPairFailSettings = "Could not open Settings automatically; open Wireless debugging manually and try again"
            override val onboardPairFailPairing = "Pairing failed. Please try again."
            override val onboardPairFailConnect = "Paired, but background phone control did not start. Please try again."
            override val onboardPairFailTimeout = "No pairing code was read. Try again, or enter the code and port manually"
            override val onboardGoEnable = "Enable"
            override val onboardEnabled = "Enabled"
            override val onboardAutoEffective = "Auto-updates when you return"
            override val onboardFinishAllReady = "All Ready — Get Started"
            override val onboardSkipEnter = "Skip for Now"
            override val phoneReauthHint = "System resets Accessibility access after app updates; enable it once to continue."
            override val sectionLanguage = "Language"
            override val langFollowSystem = "Follow System"
            override val langZhHans = "简体中文"
            override val langZhHant = "繁體中文"
            override val langEnglish = "English"
            override val sectionThemeMode = "Appearance"
            override val themeFollowSystem = "System"
            override val themeDark = "Dark"
            override val themeLight = "Light"
            override val sectionAccent = "Accent Color"
            override val accentApricot = "Apricot"
            override val accentTerracotta = "Terracotta"
            override val accentMillet = "Millet"
            override val accentSlateBlue = "Slate"
            override val toastLangSet: (String) -> String = { "Language set to $it" }
            override val toastThemeSet: (String) -> String = { "Theme mode: $it" }
            override val toastAccentSet: (String) -> String = { "Accent switched to $it" }
            override val backupUnencryptedTitle = "Unencrypted Backup"
            override val backupUnencryptedBody = "Exported ZIP contains credentials, chats, and settings. Store securely and delete after restoring."
            override val sectionActions = "Actions"
            override val backupExportZip = "Export Local Backup (ZIP)"
            override val backupRestoreZip = "Restore from Backup"
            override val backupExportedCount: (Int) -> String = { "Backup exported ($it files)" }
            override val backupExportFailed = "Failed to export backup"
            override val backupRestoredCount: (Int) -> String = { "Restored $it files, reloading data…" }
            override val backupRestoreFailed = "Failed to restore backup"
            override val backupConfirmTitle = "Replace Existing Data?"
            override val backupConfirmBody: (Int) -> String = { "This backup contains $it files. Restoring will overwrite chats, API keys, and preferences on this device and cannot be undone." }
            override val backupReplaceAction = "Replace & Restore"
            override val backupBusyExporting = "Exporting…"
            override val backupBusyRestoring = "Restoring…"
            override val backupRestartNote = "Preferences reload and take effect automatically after restore. Delete the ZIP file afterwards to protect your privacy."
            override val chatInputPlaceholder = "Ask Walnut AI…"
            override val chatVoiceListening = "Listening…"
            override val chatVoicePreparing = "Preparing offline speech model…"
            override val chatVoiceTranscribing = "Transcribing offline…"
            override val chatVoiceTapToStop = "Tap to finish"
            override val chatVoiceHoldToTalk = "Hold to talk"
            override val chatVoiceReleaseToSend = "Release to send, slide up to cancel"
            override val chatVoiceReleaseToCancel = "Release to cancel"
            override val toastVoiceModelNotReady = "Offline speech model not ready. Download it in Settings → Ambient Listening."
            override val toastVoiceMicUnavailable = "Unable to access microphone. Check permission or close other recording apps."
            override val toastVoiceTooShort = "Recording too short. Please try again."
            override val toastVoiceNoSpeech = "No clear speech detected. Please try again."
            override val todoEmptyHint = "No active tasks"
            override val summaryEmptyHint = "No living summaries yet"
            override val copy = "Copy"
            override val copied = "Copied"
            override val reply = "Reply"
            override val quote = "Quote"
            override val selectText = "Select Text"
            override val selectTextHint = "Long-press or drag to select text"
            override val copyAll = "Copy All"
            override val shareText = "Share"
            override val resend = "Resend"
            override val retry = "Retry"
            override val viewTask = "View Task"
            override val delete = "Delete"
            override val back = "Back"
            override val allow = "Allow"
            override val deny = "Deny"
            override val preview = "Preview"
            override val sourceCode = "Source"
            override val fullScreen = "Full"
            override val justNow = "Just now"
            override val todayAt: (String) -> String = { "Today $it" }
            override val yesterdayAt: (String) -> String = { "Yesterday $it" }
            override val monthDayAt: (Int, Int, String) -> String = { m, d, hm -> "${englishShortMonth(m)} $d, $hm" }
            override val yearMonthDayAt: (Int, Int, Int, String) -> String = { y, m, d, hm -> "${englishShortMonth(m)} $d, $y $hm" }
            override val toastCopiedMessage = "Copied message"
            override val toastRetry = "Please try again"
            override val channelRootName = "Everything"
            override val channelRootSubtitle = "Cross-channel overview · Default"
            override val channelFocusedSubtitle = "Focused channel"
            override val drawerSearchEmpty: (String) -> String = { "No messages matching \"$it\"" }
            override val drawerSearchHits: (Int) -> String = { "$it results across all channels" }
            override val drawerSearchLoading = "Searching…"
            override val drawerNewChannelTitle = "New Channel"
            override val drawerChannelNameLabel = "Channel Name"
            override val drawerChannelNamePlaceholder = "e.g. Home Buying / Fitness"
            override val drawerChannelDescLabel = "Short description (guides Walnut AI's focus)"
            override val drawerChannelDescPlaceholder = "e.g. Compare listings, pricing, and contracts"
            override val drawerChannelTemplateLabel = "Quick templates (optional)"
            override val drawerChannelTemplates = listOf(
                "Work Projects" to "Meeting briefs, progress, and action items",
                "Study Notes" to "Reading notes, concepts, and reviews",
                "Trip Planning" to "Routes, budgets, and packing checklists",
            )
            override val drawerCreateAndEnter = "Create"
            override val toastChannelCreated: (String) -> String = { "Created channel \"$it\"" }
            override val toastChannelCreateFailed = "Service offline, failed to create channel"
            override val chatNewMessagesDown: (Int) -> String = { "$it new ↓" }
            override val chatBackToBottom = "Latest ↓"
            override val chatCamera = "Camera"
            override val chatGallery = "Photos"
            override val chatFile = "Files"
            override val chatPhoto = "Image"
            override val chatTakePhoto = "Photo"
            override val chatImageIndex: (Int) -> String = { "Img $it" }
            override val chatImagePreview = "Image Preview"
            override val chatImageLoadFailed = "Unable to load image (it may have been removed)"
            override val chatImageSave = "Save to Photos"
            override val chatImageShare = "Share"
            override val toastImageSaved = "Saved to Photos"
            override val toastImageSaveFailed = "Couldn't save image"
            override val chatImageCopy = "Copy Image"
            override val toastImageCopied = "Image copied"
            override val toastImageCopyFailed = "Couldn't copy image"
            override val chatUnnamedFile = "Untitled file"
            override val toastOpenCameraFailed = "Unable to open camera"
            override val toastOpenGalleryFailed = "Unable to open gallery"
            override val toastOpenFilePickerFailed = "Unable to open file picker"
            override val chatBgDelivery: (String) -> String = { "Background · $it" }
            override val chatApprovalConfirmTool: (String) -> String = { "Confirm: $it" }
            override val chatApprovalRequestTitle = "Confirmation Needed"
            override val chatDecisionTitle = "Your decision"
            override val chatDecisionTitleMultiple: (Int) -> String = { "$it decisions waiting" }
            override val chatDecisionCustomPlaceholder = "Or type your own answer…"
            override val chatDecisionEmptyOptionsPlaceholder = "Type your answer…"
            override val chatDecisionConfirm = "Confirm & Send"
            override val chatDecisionSending = "Sending…"
            override val chatDecisionLater = "Later"
            override val chatDecisionExpand = "Open"
            override val chatDecisionDetail = "Details"
            override val chatDecisionFallbackPrompt = "Needs your input on how to proceed"
            override val chatPendingWorking = "Working on it…"
            override val chatStatusWorking: (String) -> String = { "Working · $it" }
            override val chatStatusWaiting: (String) -> String = { "Waiting for you · $it" }
            override val chatStatusDone: (String) -> String = { "Done · $it" }
            override val chatStatusFailed: (String) -> String = { "Not finished · $it" }
            override val chatStatusStopped: (String) -> String = { "Stopped · $it" }
            override val chatStatusWorkingShort = "Working…"
            override val chatStatusWaitingShort = "Waiting for you"
            override val chatStatusDoneShort = "Done"
            override val chatStatusFailedShort = "Not finished"
            override val chatStatusStoppedShort = "Stopped"
            override val chatTaskActionStop = "Stop"
            override val chatTaskActionView = "View"
            override val chatApprovalAllowOnce = "Allow once"
            override val chatApprovalQueueLabel: (Int, Int) -> String = { cur, total -> "$cur of $total" }
            override val chatConnectHelpTitle = "Needs your help"
            override val chatConnectSkipHint = "If you skip, this step won't finish. You can reopen it later."
            override val chatConnectSkip = "Not now"
            override val chatConnectActionFallback = "Configure"
            override val chatConnectOAuthFallback = "Connect"
            override val chatConnectResolving = "Working…"
            override val chatReceiptViewTask = "View task"
            override val chatReceiptRetry = "Retry"
            override val chatReceiptReopen = "Start again"
            override val chatReceiptConnected = "Connected"
            override val chatReceiptConnectedAccount: (String) -> String = { "Connected ($it)" }
            override val chatReceiptConnectSkipped = "Skipped · this step did not run"
            override val chatReceiptConnectExpired = "Timed out, not finished"
            override val chatReceiptConnectFailed: (String) -> String = { "Failed: $it" }
            override val chatReceiptConnectFailedGeneric = "Failed, please try again later"
            override val chatReceiptApprovalAllowed = "Allowed"
            override val chatReceiptApprovalDenied = "Denied"
            override val chatReceiptApprovalTimeout = "Timed out, action cancelled"
            override val chatReceiptReinitiateMessage: (String) -> String = { "Please start again: $it" }
            override val chatPendingStop = "Stop"
            override val chatPendingStopping = "Stopping…"
            override val chatReceiptReplyStopped = "You stopped this reply"
            override val chatReceiptResend = "Send again"
            override val chatReceiptStoppedSubjectFallback = "Previous message"
            override val toastStopReplyFailed = "Couldn't stop the reply. Please try again."
            override val chatInteractiveView = "Interactive View"
            override val chatEmptyRootTitle = "Hi, I'm Walnut AI"
            override val chatEmptyRootSubtitle = "Just send a message. I'll run heavy tasks in the background and distill key takeaways into summaries."
            override val chatEmptySubChannelSubtitle: (String) -> String = { "No messages in \"$it\" yet. Chats here stay separate from Everything." }
            override val chatEmptyConfigureKeyBtn = "Configure DeepSeek API Key"
            override val chatEmptyPrompts = listOf(
                "Quick & light dinner ideas for tonight",
                "Remind me at 8 AM to bring my report",
                "3 easy weekend outing ideas nearby",
                "Turn my notes into a quick to-do list",
            )
            override val chatDiagram = "Diagram"
            override val chatMermaidFullscreenTitle = "Mermaid Diagram (Pinch & Drag)"
            override val fileTypePdf = "PDF Document"
            override val fileTypeWord = "Word Document"
            override val fileTypeSpreadsheet = "Spreadsheet"
            override val fileTypePresentation = "Presentation"
            override val fileTypePlainText = "Plain Text"
            override val fileTypeCode = "Source Code"
            override val fileTypeArchive = "Archive"
            override val fileTypeAudio = "Audio"
            override val fileTypeVideo = "Video"
            override val fileTypeImage = "Image"
            override val fileTypeLocal = "Local File"
            override val todoChannelFilterHint: (String) -> String = { "Showing tasks in \"$it\"" }
            override val todoNeedsYou = "Needs Attention"
            override val todoRunningInBg = "Running"
            override val todoEmptyDesc = "No background tasks yet. Dispatch one below."
            override val todoStopped = "Stopped"
            override val todoScheduled = "Scheduled"
            override val scheduleStatusActive = "Active"
            override val scheduleStatusPaused = "Paused"
            override val scheduleStatusEnded = "Ended"
            override val schedulePause = "Pause"
            override val scheduleResume = "Resume"
            override val scheduleRunNow = "Run now"
            override val scheduleDelete = "Delete"
            override val scheduleNextRun = "Next run"
            override val scheduleLastRun = "Last run"
            override val schedulePromptLabel = "Instruction"
            override val toastSchedulePaused = "Scheduled reminder paused"
            override val toastScheduleResumed = "Scheduled reminder resumed"
            override val toastScheduleTriggered = "Triggered scheduled reminder"
            override val toastScheduleDeleted = "Scheduled reminder deleted"
            override val toastScheduleActionFailed = "Scheduled reminder action failed"
            override val todoAddPlaceholder = "Add background task…"
            override val todoFromChannelHint: (String) -> String = { "From $it · Tap to view or guide" }
            override val todoWorkerWaiting = "Background assistant needs your decision:"
            override val todoReplyWorkerPlaceholder = "Reply to background assistant…"
            override val todoStopTask = "Stop Task"
            override val todoMenuReply = "Reply"
            override val todoRetryTask = "Retry"
            override val todoResumeTask = "Resume task"
            override val todoDeleteTask = "Delete task"
            override val todoCollapse = "Collapse"
            override val todoLiveScreen = "Live Screen"
            override val taskStatusReady = "Ready"
            override val taskStatusNeedsInput = "Needs Input"
            override val taskStatusFailed = "Failed"
            override val taskStatusStopped = "Stopped"
            override val taskStatusQueued = "Queued"
            override val taskStatusRunning = "Running"
            override val toastTaskDispatched = "Sent to background assistant"
            override val toastTaskDispatchFailed = "Service offline, failed to dispatch task"
            override val toastTaskReplied = "Sent to background assistant to continue"
            override val toastTaskReplyFailed: (String) -> String = { "Failed to reply: $it" }
            override val toastTaskStopped = "Task stopped"
            override val toastTaskStopFailed = "Failed to stop task"
            override val toastTaskDeleted = "Task deleted"
            override val toastTaskResumed = "Task resumed"
            override val toastTaskResumeFailed = "Failed to resume task"
            override val phoneControlTitle = "Phone Control"
            override val phoneStatusConfirm = "Confirm"
            override val phoneStatusHandoff = "Takeover"
            override val phoneStatusQueued = "Queued"
            override val phoneStatusRunning = "Running"
            override val phoneStatusDone = "Done"
            override val phoneStatusStopped = "Stopped"
            override val phoneStatusIncomplete = "Incomplete"
            override val phonePrepareAction: (String, String) -> String = { action, target -> "About to $action \"$target\"" }
            override val phoneWaitingScreen = "Waiting for screen…"
            override val phoneInspectingScreen = "Inspecting screen…"
            override val phoneCollapseSteps = "Hide steps ▲"
            override val phoneExpandSteps: (Int) -> String = { "Show all $it steps ▼" }
            override val phoneEmergencyStop = "Stop"
            override val phoneSensitiveConfirmTitle = "Sensitive Action"
            override val phoneAllowOnce = "Allow Once"
            override val phoneAllowThisTask = "Allow for Task"
            override val phoneHandoffNeeded: (String) -> String = { raw ->
                val t = raw.trim()
                if (Regex("Shizuku|shizuku|virtual display|ADB|adb|USB|Shell").containsMatchIn(t)) {
                    "This step needs you to finish an authorization on your phone. Tap \"Done, Resume\" when finished."
                } else {
                    "Needs your hand: $t"
                }
            }
            override val phoneIWillHandle = "Take Over"
            override val phoneDoneContinue = "Done, Resume"
            override val phoneLiveScreenTitle = "Live Phone Screen"
            override val phoneLiveScreenHeader = "Live Screen"
            override val phoneLiveScreenBack = "Back"
            override val phoneScreenLive = "LIVE"
            override val phoneScreenFrozen = "Frozen"
            override val phoneTapToZoom = "Tap to zoom"
            override val phoneWaitingFrame = "Waiting for frame…"
            override val phoneFinishedInApp: (String) -> String = { "Finished in \"$it\"" }
            override val phoneFinishedGeneric = "Phone task ended"
            override val phoneLastFrameThumb = "Last frame"
            override val phoneCollapseRecords: (Int) -> String = { "Hide $it records ▲" }
            override val phoneExpandRecords: (Int) -> String = { "View $it records ▼" }
            override val toastPhoneConfirmAllowed = "Allowed, continuing…"
            override val toastPhoneConfirmDenied = "Sensitive action denied"
            override val toastPhoneConfirmFailed: (String) -> String = { "Confirmation failed: $it" }
            override val toastPhoneResumed = "Notified Walnut AI to resume"
            override val toastPhoneResumeFailed: (String) -> String = { "Resume failed: $it" }
            override val toastPhoneStopped = "Phone control stopped"
            override val toastPhoneStopFailed: (String) -> String = { "Stop failed: $it" }
            override val toastApprovalAllowed = "Action approved"
            override val toastApprovalDenied = "Action denied"
            override val toastApprovalFailed: (String) -> String = { "Approval failed: $it" }
            override val summaryBlankHint = "Empty summary, tap to write…"
            override val summaryPinned = "Pinned"
            override val summaryAll = "All Summaries"
            override val summaryEmptyChannel = "No summaries in this channel. Tap + to create."
            override val summaryCalendarMonth: (Int, Int) -> String = { y, m -> "${englishFullMonth(m)} $y" }
            override val summaryCalendarToday = "Today"
            override val summaryCountBadge: (Int) -> String = { "$it notes" }
            override val summaryWeekdays = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
            override val summaryDayCountShort: (Int) -> String = { "$it" }
            override val summaryMonthDay: (Int, Int) -> String = { m, d -> "${englishShortMonth(m)} $d" }
            override val summaryNoRecords = "No entries"
            override val summaryDayCountLabel: (Int) -> String = { if (it == 1) "1 summary" else "$it summaries" }
            override val summaryEmptyDayHint = "No summaries on this day. Tap + to add one."
            override val summaryChannelFilterHint: (String) -> String = { "Showing summaries in \"$it\"" }
            override val summaryUntitled = "Untitled Summary"
            override val summaryAutoSaved = "Auto-saved"
            override val summarySaving = "Saving…"
            override val summarySaveFailed = "Save failed"
            override val summaryUpdatedByUser = "Edited by you"
            override val summaryUpdatedByAgent = "Updated by Walnut AI"
            override val summaryBlockHeading = "Heading"
            override val summaryBlockBody = "Text"
            override val summaryBlockList = "• List"
            override val summaryBlockTodo = "☑ Todo"
            override val summaryBlockConclusion = "❝ Note"
            override val summaryHeadingPlaceholder = "Heading"
            override val summaryConclusionPlaceholder = "Key takeaway…"
            override val summaryListPlaceholder = "List item…"
            override val summaryTodoPlaceholder = "To-do item…"
            override val summaryBodyPlaceholder = "Write here…"
            override val summaryQuoteLabel: (String) -> String = { "Summary · $it" }
            override val summaryDeleteConfirmTitle = "Delete this summary?"
            override val summaryDeleteConfirmBody = "This summary will be permanently deleted and cannot be undone."
            override val summaryDeleteDontAskAgain = "Don't ask again"
            override val toastSummaryCreateFailed = "Service offline, failed to create summary"
            override val toastSummaryUpdateFailed = "Failed to save summary; changes reverted"
            override val toastSummaryDeleteFailed = "Failed to delete summary; restored"
            override val toastSummaryPinFailed = "Failed to update pin status; reverted"
            override val toastSummaryDeleted = "Summary deleted"
            override val toastSummaryPinned = "Summary pinned"
            override val toastSummaryUnpinned = "Summary unpinned"
            override val toastSummaryQuoted: (String) -> String = { "Quoted \"$it\" to input" }
            override val toastTaskHandback = "Sent your follow-up to the main chat"
            override val engineBootingMessage = "Starting Walnut AI…"
            override val engineReadyToast: (String) -> String = { "Walnut AI is ready ($it)" }
            override val engineLabelDeepSeek = "DeepSeek"
            override val apiKeyMissingBanner = "DeepSeek API Key not set · Tap to configure"
            override val chatInputPlaceholderMissingKey = "Configure API Key to start chatting"
            override val toastBackendDisconnected = "Service disconnected; draft restored to input"
            override val toastSendFailedEngineStarting = "Walnut AI is starting up; draft kept in input, please try again shortly"
            override val toastSendFailedTimeout = "Send timed out; draft restored to input, please retry"
            override val toastSendFailedServer: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "Service didn't respond; draft restored to input, please try again"
                else "Service error ($msg); draft restored to input"
            }
            override val toastSendFailedHttp: (Int, String) -> String = { _, msg ->
                if (msg.isBlank()) "Couldn't send; draft restored to input, please try again"
                else "Couldn't send ($msg); draft restored to input"
            }
            override val toastSendFailedAttachment: (String) -> String = { reason ->
                if (reason.isBlank()) "Attachment save failed; draft restored to input"
                else "Attachment save failed ($reason); draft restored to input"
            }
            override val toastSendFailedGeneric: (String) -> String = { reason ->
                "Send failed ($reason); draft restored to input"
            }
            override val runtimeServiceNotifText = "Walnut AI is running"
            override val runtimeServiceChannelName = "Walnut AI Background Service"
            override val runtimeServiceChannelDesc = "Keeps background services and tasks running"
            override val backupCannotReadFile = "Unable to read selected file"
            override val backupCannotWriteFile = "Unable to write target file"
            override val backupFileTooLarge: (Long) -> String = { maxMb ->
                "Backup file exceeds the ${maxMb} MB limit and cannot be restored"
            }
            override val ambientModeLabel = "Response Mode"
            override val ambientModeOff = "Off"
            override val ambientModePassive = "Passive listening"
            override val ambientModeActive = "Active"
            override val ambientModeSwitched: (String) -> String = { "Ambient mode switched to $it" }
            override val ambientBucketHint: (Int) -> String = { "$it buffered" }
            override val qwenTitle = "Qwen API Key"
            override val qwenStatusNotConfigured = "Not configured"
            override val qwenStatusConfigured = "Configured"
            override val qwenIntroNote = "Used only in Active mode; Passive listening uses on-device recognition only."
            override val qwenApiKeyLabel = "API Key"
            override val qwenApiKeyPlaceholder = "Paste Alibaba Cloud Bailian API Key"
            override val qwenApiKeySaved = "Saved (hidden for security)"
            override val qwenApiKeyKeepHint = "Leave blank to keep the saved key"
            override val qwenRegionLabel = "Region"
            override val qwenRegionBeijing = "Beijing"
            override val qwenRegionSingapore = "Singapore"
            override val qwenWorkspaceLabel = "Workspace ID"
            override val qwenWorkspacePlaceholder = "e.g. ws-xxxxxxxxxxxxxxxx"
            override val qwenWorkspaceHint = "Find the workspace ID in the Alibaba Cloud Bailian console under workspace information."
            override val qwenModelLabel = "Model"
            override val qwenModelHint = "Usually keep the default."
            override val qwenTestConnection = "Test connection"
            override val qwenTesting = "Testing connection…"
            override val qwenTestSuccess = "Connection succeeded"
            override val qwenTestFailed: (String) -> String = { "Connection failed: $it" }
            override val qwenTestEngineStarting = "Local service is starting, please try again shortly"
            override val apiKeyClear = "Clear key"
            override val qwenUsageTitle = "Usage"
            override val qwenUsageConnection = "Cloud connection"
            override val qwenUsageConnected = "Connected"
            override val qwenUsageDisconnected = "Disconnected"
            override val qwenUsageUploaded = "Audio uploaded in this active session"
            override val qwenUsageSeconds: (String) -> String = { "$it s" }
            override val qwenSaved = "Saved, reconnecting engine"
            override val qwenNeedKey = "Enter an API Key"
            override val qwenNeedWorkspace = "Enter a Workspace ID"
            override val doubaoTitle = "Doubao Realtime Voice"
            override val doubaoIntroNote = "Used only in Active mode; Passive listening uses on-device recognition only. Enable Doubao-Seed-Realtime-1.0 in the Volcengine console under Activation Management before use."
            override val doubaoApiKeyPlaceholder = "Paste the Volcengine Doubao Speech API Key"
            override val doubaoModelHint = "Usually keep the default 1.3.0.0."
            override val doubaoNeedKey = "Enter the Doubao API Key"
            override val realtimeUseThis = "Use as active realtime model"
            override val realtimeInUse = "Currently active"
            override val ambientTacticalNeedsDoubao = "Configure Doubao Realtime Voice before enabling Active mode"
            override val ambientTacticalNeedsOnDeviceModel = "On-device active voice model is not ready yet"
            override val ambientTacticalUnavailable = "Active mode is not ready yet; only Passive listening is available"
            override val consentTitle = "Before turning on Active mode"
            override val consentBody = "After enabling Active mode, sounds around the phone are sent in real time to the Volcengine Doubao realtime model to generate reminders.\nPassive listening transcribes on-device only and uploads no audio.\nYou can switch to Off or Passive listening at any time."
            override val consentAgree = "Agree and enable"
            override val consentDecline = "Not now"
            override val consentRevoked = "Consent revoked; Active mode switched to Passive listening"
            override val ambientConsentManage = "Cloud audio consent"
            override val ambientConsentGranted = "Consent granted to upload your voice and nearby voices to the selected cloud realtime model"
            override val ambientConsentNotGranted = "Consent not granted; Active mode unavailable"
            override val ambientConsentRevoke = "Revoke consent"
            override val ambientTacticalNeedsConsent = "Agree to cloud audio consent before enabling Active mode"
            override val ambientTacticalNeedsQwen = "Configure Doubao realtime before enabling Active mode"
            override val ambientTacticalNeedsModel = "On-device recognition models are not ready yet"
            override val ambientGoConfigure = "Configure"
            override val ambientGoGrant = "Review consent"
            override val socialConnecting = "Connecting…"
            override val socialConnected = "Active"
            override val socialReconnecting = "Reconnecting…"
            override val socialDegraded = "Fell back to Passive listening"
            override val ambientModePickerTitle = "Response Mode"
            override val ambientEnableFailed: (String) -> String = { "Failed to enable: $it" }
            override val ambientNotifPassiveText = "On-device voice processing only; no raw audio uploaded"
            override val ambientNotifTacticalText = "Active: sounds around the phone are uploaded to the cloud in real time"
            override val voiceEnrollPrompts = listOf(
                "The weather is nice today, keep an ear on nearby conversations.",
                "If someone asks a question in a meeting or interview, give me a cue.",
                "Remember my voice now so future transcripts label my speech as me.",
            )
            override val voiceEnrollTitle: (Int, Int) -> String = { step, total -> "Record Your Voice ($step/$total)" }
            override val voiceEnrollSubtitle = "Voiceprint data stays on this device and is never uploaded. Used to tell you apart from nearby speakers."
            override val voiceEnrollQuote: (String) -> String = { "\"$it\"" }
            override val voiceEnrollSkip = "Skip for now"
            override val voiceEnrollStartBtn = "Start Reading"
            override val voiceEnrollRecordingBtn = "Recording…"
            override val voiceEnrollTipIdle = "Tap the button below and read this sentence in your normal voice"
            override val voiceEnrollTipRecording = "Recording — please read the sentence above naturally…"
            override val voiceEnrollTipRetry = "Voice too quiet or model not ready — please try again"
            override val voiceEnrollTipNext = "Great! Continue with the next sentence"
            override val voiceEnrollTipMergeFailed = "Failed to combine voiceprint samples — please re-record"
            override val engineOfflineBanner = "Service offline · Tap to retry"
            override val engineRetryingBanner = "Reconnecting…"
            override val engineOfflineMessage = "Service is offline. Tap Retry below to reconnect."
            override val engineRetryingToast = "Reconnecting service…"
            override val engineRetryConnect = "Retry"
            override val bgScreenSection = "Background Virtual Display"
            override val bgModeOff = "Off"
            override val bgModeHelper = "USB Helper"
            override val bgModeShizuku = "Shizuku"
            override val bgModeRoot = "Root"
            override val bgModeAdb = "Wireless"
            override val bgCopyUsbCommand = "Copy USB Start Command"
            override val toastUsbCommandCopied = "USB start command copied; run it in computer terminal"
            override val bgShizukuGrant = "Grant Shizuku"
            override val bgAdbPair = "Pair Wireless ADB"
            override val bgAdbConnect = "Connect ADB"
            override val bgReconnect = "Reconnect"
            override val bgRefresh = "Refresh"
            override val shellSection = "Android Shell Tool"
            override val shellToggleTitle = "Enable Android Shell"
            override val shellToggleDesc = "Allow Walnut AI to run local shell commands via Shizuku or Wireless ADB (confirmation required)"
            override val shellConnect = "Connect"
            override val shellConnectedUid: (Int) -> String = { "Connected · UID $it" }
            override val ambientStateStopped = "Off"
            override val ambientStateRunning = "Listening"
            override val ambientStateWaitingEngine = "Waiting for service"
            override val ambientStatePausedConflict = "Paused (in call / recording)"
            override val ambientStatePausedPlayback = "Paused (media playing)"
            override val ambientStatePausedLowBattery = "Paused (low battery)"
            override val ambientStatePausedQuietHours = "Paused (quiet hours)"
            override val ambientStateNeedsUserResume = "Tap to resume"
            override val ambientStateModelMissing = "Voice model not ready"
            override val ambientStateDegraded = "Degraded (inference error)"
            override val ambientModelPreparing: (String, Int) -> String = { file, pct -> "Preparing $file ($pct%)" }
            override val ambientModelDownloadWifi = "Download offline voice model (~200MB · Wi-Fi)"
            override val ambientModelDownloadCellular = "Download on mobile data"
            override val ambientVoiceprintRecorded = "Voiceprint: Recorded (Re-record)"
            override val ambientVoiceprintEnroll = "Record your voiceprint"
            override val ambientBatteryUnrestricted = "Unrestricted battery"
            override val ambientBatteryTitle = "Keep running in background"
            override val ambientBatteryDesc = "Allow unrestricted battery so listening keeps working when locked or in the background."
            override val ambientBatteryAction = "Allow"
            override val ambientBatteryStatusLabel = "Background stability"
            override val ambientBatteryReady = "Enabled"
            override val ambientModelDeleting = "Deleting…"
            override val ambientModelDelete = "Delete models"
            override val ambientModelDeleteWithSize: (Long) -> String = { "Delete models (${it}MB)" }
            override val voiceprintManageTitle = "Voiceprints"
            override val voiceprintManageSummary: (Boolean, Int, Int) -> String = { hasMe, known, pending ->
                val parts = mutableListOf<String>()
                parts += if (hasMe) "Me enrolled" else "Not enrolled"
                if (known > 0) parts += "$known known"
                if (pending > 0) parts += "$pending unclaimed"
                parts.joinToString(" · ")
            }
            override val voiceprintSectionMe = "My voiceprint"
            override val voiceprintMeLabel = "Me"
            override val voiceprintMeRecorded = "Enrolled to separate your voice from others"
            override val voiceprintMeNotRecorded = "Not enrolled yet"
            override val voiceprintRecordAction = "Enroll"
            override val voiceprintRerecordAction = "Re-record"
            override val voiceprintSectionKnown = "Known people"
            override val voiceprintAddKnown = "+ Add person"
            override val voiceprintKnownEmpty = "No known voiceprints yet. Add manually or claim from recent voices below."
            override val voiceprintSectionPending = "Recently heard · Unclaimed (24h)"
            override val voiceprintPendingEmpty = "No unclaimed voices in the last 24 hours."
            override val voiceprintPendingSpeaker: (String) -> String = { "Speaker $it" }
            override val voiceprintPlaySample = "Play"
            override val voiceprintStopSample = "Stop"
            override val voiceprintEditAction = "Edit"
            override val voiceprintClaimAction = "Name & save"
            override val voiceprintIgnoreAction = "Ignore"
            override val voiceprintNameLabel = "Name"
            override val voiceprintNamePlaceholder = "e.g. Alex, Boss, Partner"
            override val voiceprintNoteLabel = "Role / relationship (optional)"
            override val voiceprintNotePlaceholder = "e.g. Product Manager (helps AI understand context)"
            override val voiceprintSaveAction = "Save"
            override val voiceprintDeleteConfirmTitle = "Delete this voiceprint?"
            override val voiceprintDeleteConfirmBody: (String) -> String = { "Future speech from \"$it\" will no longer be recognized automatically." }
            override val voiceprintToastSaved = "Voiceprint saved"
            override val voiceprintToastDeleted = "Voiceprint deleted"
            override val voiceprintToastClaimed: (String) -> String = { "Saved as \"$it\"" }
            override val voiceprintAddKnownDialogTitle = "Add known voiceprint"
            override val voiceprintEditDialogTitle = "Edit voiceprint"
            override val voiceprintClaimDialogTitle = "Name & save voiceprint"
            override val voiceprintNextRecord = "Next: Record"
            override val voiceprintEnrollPersonSubtitle: (String) -> String = { "Have \"$it\" read the prompts below. Stored locally on this device only." }
            override val voiceprintModelNotReadyHint = "Offline speech engine is preparing; recording will be available once ready."
            override val toastVoiceprintSaved = "Voiceprint saved on device"
            override val shellStatusDisabled = "Disabled"
            override val shellStatusShizukuMissing = "Shizuku not installed"
            override val shellStatusShizukuStopped = "Shizuku not running"
            override val shellStatusPermissionRequired = "Shizuku permission required"
            override val shellStatusAdbNotPaired = "Wireless ADB not paired"
            override val shellStatusNotConnected = "Not connected"
            override val shellErrorBusy = "Busy, please wait"
            override val shellErrorCancelled = "Connection cancelled"
            override val shellErrorConnectFailed = "Connection failed; check permissions or Wireless Debugging"
            override val shellErrorCleanupFailed = "Failed to clean up previous session; please retry"
            override val shellErrorInvalidArgs = "Invalid arguments"
            override val shellErrorTransportLost = "Connection lost; please reconnect"
            override val shellErrorIdentityChanged = "Authorization changed; please reconnect"
            override val shellShizukuNeedInstallOrStart = "Unable to request permission. Please install and start Shizuku first."
            override val toastFileTooLarge = "File exceeds the 10MB limit and cannot be uploaded directly"
            override val toastFileShareFailed = "Unable to share file from this path"
            override val toastFileNoApp = "No app found to open this file type"
            override val toastFileOpenFailed: (String) -> String = { "Unable to open file: $it" }
            override val toastFileInvalidPath = "Invalid file path"
            override val toastFileDownloadFailed = "File not found or download failed"
            override val toastFileNotFound = "File does not exist or has been removed"
            override val unknownError = "Unknown error"
        }
    }
}

val LocalWalnutStrings = staticCompositionLocalOf { WalnutStrings.ZH_HANS }

private fun englishShortMonth(month: Int): String = when (month) {
    1 -> "Jan"
    2 -> "Feb"
    3 -> "Mar"
    4 -> "Apr"
    5 -> "May"
    6 -> "Jun"
    7 -> "Jul"
    8 -> "Aug"
    9 -> "Sep"
    10 -> "Oct"
    11 -> "Nov"
    12 -> "Dec"
    else -> "$month"
}

private fun englishFullMonth(month: Int): String = when (month) {
    1 -> "January"
    2 -> "February"
    3 -> "March"
    4 -> "April"
    5 -> "May"
    6 -> "June"
    7 -> "July"
    8 -> "August"
    9 -> "September"
    10 -> "October"
    11 -> "November"
    12 -> "December"
    else -> "$month"
}
