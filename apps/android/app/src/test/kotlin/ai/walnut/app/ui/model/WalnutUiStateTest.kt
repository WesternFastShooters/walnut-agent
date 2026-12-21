package ai.walnut.app.ui.model

import ai.walnut.app.data.BalanceResult
import ai.walnut.app.data.BalanceStatus
import ai.walnut.app.data.DeepSeekBalance
import ai.walnut.app.data.DeepSeekBalanceClient
import ai.walnut.app.data.ChannelMessagesPage
import ai.walnut.app.data.ChannelsPayload
import ai.walnut.app.data.MessageSegmentDto
import ai.walnut.app.data.RuntimeInfo
import ai.walnut.app.data.SummariesPage
import ai.walnut.app.data.TasksPage
import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.data.WalnutApiException
import ai.walnut.app.data.ServerAmbientStatusDto
import ai.walnut.app.data.ServerApprovalDto
import ai.walnut.app.data.ServerChannelDto
import ai.walnut.app.data.ServerConnectCardDto
import ai.walnut.app.data.ServerMessageDto
import ai.walnut.app.data.ServerScheduleDto
import ai.walnut.app.data.ServerSummaryDto
import ai.walnut.app.data.ServerTaskDto
import ai.walnut.app.i18n.WalnutStrings
import ai.walnut.app.settings.AppLinkUsage
import ai.walnut.app.ui.chat.INLINE_OBJECT_CHAR
import ai.walnut.app.ui.chat.InlineMediaComposerController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

data class BootstrapPayload(
    val mode: String,
    val configured: Boolean = true,
    val provider: String,
    val model: String,
    val channels: List<ServerChannelDto>,
    val messages: List<ServerMessageDto>,
    val tasks: List<ServerTaskDto>,
    val schedules: List<ServerScheduleDto> = emptyList(),
    val summaries: List<ServerSummaryDto>,
    val approvals: List<ServerApprovalDto> = emptyList(),
    val pendingConnects: List<ServerConnectCardDto> = emptyList(),
    val runningChannels: List<String> = emptyList(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class WalnutUiStateTest {

    private class FakeWalnutApiClient : WalnutApiClient(
        baseUrl = "http://127.0.0.1:19999",
        tokenProvider = { "test-token" },
    ) {
        var bootstrapHandler: suspend () -> BootstrapPayload = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = emptyList(),
                tasks = emptyList(),
                summaries = emptyList(),
            )
        }
        var ambientStatusHandler: suspend () -> ServerAmbientStatusDto = {
            ServerAmbientStatusDto(mode = "passive", bucketCount = 0)
        }
        var usageHandler: suspend () -> AppLinkUsage = {
            AppLinkUsage(date = "2026-12-15", tokensUsed = 0L, callsUsed = 0)
        }
        var sendMessageHandler: suspend (String, String, List<MessageSegmentDto>, Long?) -> ServerMessageDto =
            { channelId, text, segments, quoteId ->
                error("sendMessageHandler not configured")
            }
        var updateSummaryHandler: suspend (String, String?, String?, Boolean?) -> ServerSummaryDto =
            { _, _, _, _ -> error("updateSummaryHandler not configured") }
        var deleteSummaryHandler: suspend (String) -> Boolean = { true }

        var sendCallCount = 0
        val recordedClientMessageIds = mutableListOf<String?>()
        var updateSummaryCallCount = 0
        var deleteSummaryCallCount = 0
        var respondApprovalCallCount = 0
        var fetchApprovalsCallCount = 0
        var replyToTaskCallCount = 0
        var stopTaskCallCount = 0

        var respondApprovalHandler: suspend (String, Boolean, String) -> Boolean = { _, _, _ -> true }
        var respondConnectHandler: suspend (String, String, String) -> Boolean = { _, _, _ -> true }
        var stopChannelReplyHandler: suspend (String) -> Boolean = { true }
        var fetchApprovalsHandler: suspend () -> List<ServerApprovalDto> = { emptyList() }
        var replyToTaskHandler: suspend (String, String) -> ServerTaskDto =
            { _, _ -> error("replyToTaskHandler not configured") }
        var stopTaskHandler: suspend (String) -> ServerTaskDto =
            { _ -> error("stopTaskHandler not configured") }

        var sseOnConnected: (() -> Unit)? = null
        var sseOnDisconnected: (() -> Unit)? = null
        var sseOnEvent: ((String, JSONObject) -> Unit)? = null

        override suspend fun fetchRuntime(): RuntimeInfo {
            val b = bootstrapHandler()
            return RuntimeInfo(b.mode, b.configured, b.provider, b.model)
        }

        override suspend fun fetchChannels(): ChannelsPayload {
            val b = bootstrapHandler()
            return ChannelsPayload(b.channels, b.runningChannels)
        }

        override suspend fun fetchChannelMessagesPage(
            channelId: String,
            beforeId: Long?,
            limit: Int,
        ): ChannelMessagesPage {
            val b = bootstrapHandler()
            val filtered = b.messages
                .filter { it.channelId == channelId && (beforeId == null || it.id < beforeId) }
                .sortedBy { it.id }
                .takeLast(limit.coerceIn(1, 100))
            return ChannelMessagesPage(filtered, false)
        }

        override suspend fun fetchTasks(
            channelId: String?,
            limit: Int,
            cursor: String?,
            statuses: List<String>,
        ): TasksPage {
            val b = bootstrapHandler()
            return TasksPage(b.tasks, attentionCount = 0, nextCursor = null)
        }

        override suspend fun fetchSummaries(channelId: String?, limit: Int, cursor: String?): SummariesPage {
            val b = bootstrapHandler()
            return SummariesPage(b.summaries, nextCursor = null)
        }

        override suspend fun fetchSchedules(): List<ServerScheduleDto> {
            val b = bootstrapHandler()
            return b.schedules
        }

        override suspend fun fetchPendingConnects(): List<ServerConnectCardDto> {
            val b = bootstrapHandler()
            return b.pendingConnects
        }

        override suspend fun fetchAmbientStatus(): ServerAmbientStatusDto = ambientStatusHandler()

        override suspend fun fetchUsage(): AppLinkUsage = usageHandler()

        override suspend fun sendMessage(
            channelId: String,
            text: String,
            segments: List<MessageSegmentDto>,
            quoteMessageId: Long?,
            clientMessageId: String?,
        ): ServerMessageDto {
            sendCallCount++
            recordedClientMessageIds.add(clientMessageId)
            return sendMessageHandler(channelId, text, segments, quoteMessageId)
        }

        override suspend fun fetchApprovals(): List<ServerApprovalDto> {
            fetchApprovalsCallCount++
            return fetchApprovalsHandler()
        }

        override suspend fun respondApproval(
            approvalId: String,
            approved: Boolean,
            note: String,
        ): Boolean {
            respondApprovalCallCount++
            return respondApprovalHandler(approvalId, approved, note)
        }

        override suspend fun respondConnect(
            connectId: String,
            action: String,
            value: String,
        ): Boolean = respondConnectHandler(connectId, action, value)

        override suspend fun stopChannelReply(channelId: String): Boolean = stopChannelReplyHandler(channelId)

        override suspend fun replyToTask(taskId: String, text: String): ServerTaskDto {
            replyToTaskCallCount++
            return replyToTaskHandler(taskId, text)
        }

        override suspend fun stopTask(taskId: String): ServerTaskDto {
            stopTaskCallCount++
            return stopTaskHandler(taskId)
        }

        override suspend fun updateSummary(
            id: String,
            title: String?,
            content: String?,
            pinned: Boolean?,
        ): ServerSummaryDto {
            updateSummaryCallCount++
            return updateSummaryHandler(id, title, content, pinned)
        }

        override suspend fun deleteSummary(id: String): Boolean {
            deleteSummaryCallCount++
            return deleteSummaryHandler(id)
        }

        override suspend fun listenEvents(
            onConnected: () -> Unit,
            onDisconnected: () -> Unit,
            onEvent: (eventType: String, payload: JSONObject) -> Unit,
        ) {
            sseOnConnected = onConnected
            sseOnDisconnected = onDisconnected
            sseOnEvent = onEvent
            // Keep suspended cleanly until cancelled by test scope
            CompletableDeferred<Unit>().await()
        }
    }

    private class FakeBalanceClient : DeepSeekBalanceClient() {
        var handler: suspend (String) -> BalanceResult = { BalanceResult.Unavailable }
        var callCount = 0

        override suspend fun fetchBalance(apiKey: String): BalanceResult {
            callCount++
            return handler(apiKey)
        }
    }

    private fun createState(
        scope: TestScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        api: FakeWalnutApiClient = FakeWalnutApiClient(),
        balanceClient: FakeBalanceClient = FakeBalanceClient(),
        clockMs: () -> Long = { 100_000L },
        retryCount: Int = 3,
        retryDelayMs: Long = 10L,
        summaryDebounceMs: Long = 50L,
    ): Pair<WalnutUiState, FakeWalnutApiClient> {
        val state = WalnutUiState(
            scope = scope.backgroundScope,
            api = api,
            mainDispatcher = dispatcher,
            bootstrapRetryCount = retryCount,
            bootstrapRetryDelayMs = retryDelayMs,
            summaryDebounceMs = summaryDebounceMs,
            balanceClient = balanceClient,
            clockMs = clockMs,
            cacheIoDispatcher = dispatcher,
        )
        state.currentStrings = WalnutStrings.ZH_HANS
        return state to api
    }

    private fun sampleSummary(
        id: String = "sum-1",
        title: String = "原标题",
        markdown: String = "原正文内容",
        pinned: Boolean = false,
    ) = LivingSummaryItem(
        id = id,
        channelId = "everything",
        title = title,
        updatedLabel = "10:00 · Agent 更新",
        date = java.time.LocalDate.of(2026, 12, 15),
        markdown = markdown,
        pinned = pinned,
    )

    // -------------------------------------------------------------------------
    // 1. Send failure -> restore draft/attachments/quote & zero negative-ID bubbles
    // -------------------------------------------------------------------------

    @Test
    fun initialStateHasNoFakePlaceholderBubbleAndStartsInStartingState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, _) = createState(this, dispatcher)

        assertTrue(state.messages.isEmpty())
        assertEquals(EngineState.Starting, state.engineState)
        assertFalse(state.isApiKeyMissing)
    }

    @Test
    fun sendWhileEngineStartingPreservesDraftQuoteAndAddsNoFakeBubble() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val quote = QuoteRef(label = "引用", snippet = "之前消息", messageId = 10L)
        state.engineState = EngineState.Starting
        state.inputText = "你好，引擎启动中"
        state.quoteRef = quote

        state.sendCurrentMessage()
        runCurrent()

        assertEquals(0, api.sendCallCount)
        assertTrue(state.messages.isEmpty())
        assertEquals("你好，引擎启动中", state.inputText)
        assertEquals(quote, state.quoteRef)
        assertEquals(WalnutStrings.ZH_HANS.toastSendFailedEngineStarting, state.toastMessage)
        assertTrue(state.awaitingReplyChannels.isEmpty())
    }

    @Test
    fun sendWhileEngineOfflinePreservesDraftQuoteAndAddsNoFakeBubble() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val quote = QuoteRef(label = "引用", snippet = "历史消息", messageId = 11L)
        state.engineState = EngineState.Offline
        state.inputText = "离线测试消息"
        state.quoteRef = quote

        state.sendCurrentMessage()
        runCurrent()

        assertEquals(0, api.sendCallCount)
        assertTrue(state.messages.isEmpty())
        assertEquals("离线测试消息", state.inputText)
        assertEquals(quote, state.quoteRef)
        assertEquals(WalnutStrings.ZH_HANS.toastBackendDisconnected, state.toastMessage)
    }

    @Test
    fun sendWhileNeedsApiKeyPreservesDraftOpensSettingsAndAddsNoFakeBubble() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val quote = QuoteRef(label = "引用", snippet = "上下文", messageId = 12L)
        state.engineState = EngineState.NeedsApiKey
        state.inputText = "帮我查天气"
        state.quoteRef = quote

        state.sendCurrentMessage()
        runCurrent()

        assertEquals(0, api.sendCallCount)
        assertTrue(state.messages.isEmpty())
        assertEquals("帮我查天气", state.inputText)
        assertEquals(quote, state.quoteRef)
        assertTrue(state.autoOpenApiKeyEditor)
        assertEquals(Subpage.Settings, state.currentSubpage)
        assertEquals(WalnutStrings.ZH_HANS.toastApiKeyRequired, state.toastMessage)
    }

    @Test
    fun sendFailureTimeoutRestoresTextAttachmentsAndQuoteWithoutNegativeIdBubble() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        api.sendMessageHandler = { _, _, _, _ ->
            throw SocketTimeoutException("read timed out")
        }

        val composer = InlineMediaComposerController()
        composer.setText("请看这张图和文档 ")
        composer.insertImage(uri = "content://img/1", label = "截屏", dataBase64 = "abc")
        composer.insertFile(uri = "content://doc/1", name = "合同.pdf", sizeBytes = 2048L)
        val savedField = composer.fieldValue
        val savedAttachments = composer.attachments.toList()
        val segs = composer.exportSegments()
        val raw = composer.exportPlainText()
        val quote = QuoteRef(label = "摘要·买房", snippet = "首付预算 150 万", messageId = null)
        state.quoteRef = quote

        // Simulate ChatHomeScreen triggerSend clearing composer while Ready
        composer.clear()
        state.sendSegmentsMessage(
            segments = segs,
            rawText = raw,
            onRestoreDraft = {
                if (!composer.canSend) {
                    composer.restoreDraft(savedField, savedAttachments)
                }
            },
        )
        runCurrent()

        assertEquals(1, api.sendCallCount)
        assertTrue(state.messages.none { it.id < 0L })
        assertTrue(state.messages.isEmpty())
        assertEquals(savedField.text, composer.fieldValue.text)
        assertTrue(composer.fieldValue.text.contains(INLINE_OBJECT_CHAR))
        assertEquals(2, composer.attachments.size)
        assertEquals("合同.pdf", (composer.attachments[1] as MessageSegment.File).name)
        assertEquals(quote, state.quoteRef)
        assertEquals(WalnutStrings.ZH_HANS.toastSendFailedTimeout, state.toastMessage)
        assertTrue(state.awaitingReplyChannels.isEmpty())
    }

    @Test
    fun sendFailureHttp500RestoresDraftQuoteAndExplainsReason() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        api.sendMessageHandler = { _, _, _, _ ->
            throw WalnutApiException(statusCode = 500, code = "INTERNAL_ERROR", errorMessage = "SQLite busy")
        }

        val quote = QuoteRef(label = "引用", snippet = "上条回复", messageId = 88L)
        state.inputText = "继续总结"
        state.quoteRef = quote

        state.sendCurrentMessage()
        runCurrent()

        assertTrue(state.messages.isEmpty())
        assertEquals("继续总结", state.inputText)
        assertEquals(quote, state.quoteRef)
        assertEquals(EngineState.Ready, state.engineState)
        assertEquals(WalnutStrings.ZH_HANS.toastSendFailedServer(500, "SQLite busy"), state.toastMessage)
    }

    @Test
    fun sendFailureDisconnectTransitionsToOfflineAndRestoresDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        api.sendMessageHandler = { _, _, _, _ ->
            throw ConnectException("Connection refused")
        }

        state.inputText = "帮我记一下待办"
        state.sendCurrentMessage()
        runCurrent()

        assertTrue(state.messages.isEmpty())
        assertEquals("帮我记一下待办", state.inputText)
        assertEquals(EngineState.Offline, state.engineState)
        assertEquals(WalnutStrings.ZH_HANS.toastBackendDisconnected, state.toastMessage)
    }

    @Test
    fun sendFailureMissingCredentialTransitionsToNeedsApiKeyAndRestoresDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        api.sendMessageHandler = { _, _, _, _ ->
            throw WalnutApiException(412, "MISSING_CREDENTIAL", "No API Key")
        }

        state.inputText = "测试缺 Key"
        state.sendCurrentMessage()
        runCurrent()

        assertTrue(state.messages.isEmpty())
        assertEquals("测试缺 Key", state.inputText)
        assertEquals(EngineState.NeedsApiKey, state.engineState)
        assertTrue(state.autoOpenApiKeyEditor)
        assertEquals(Subpage.Settings, state.currentSubpage)
    }

    @Test
    fun sendSuccessPersistsRealPositiveIdMessageAndClearsDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        api.sendMessageHandler = { channelId, text, _, quoteId ->
            ServerMessageDto(
                id = 101L,
                channelId = channelId,
                role = "user",
                content = text,
                createdAt = 1734200000000L,
            )
        }

        state.inputText = "真实落盘测试"
        state.quoteRef = QuoteRef(label = "引用", snippet = "目标", messageId = 99L)
        state.sendCurrentMessage()
        runCurrent()

        assertEquals("", state.inputText)
        assertNull(state.quoteRef)
        assertEquals(1, state.messages.size)
        assertEquals(101L, state.messages[0].id)
        assertTrue(state.awaitingReplyChannels.containsKey("everything"))
    }

    // -------------------------------------------------------------------------
    // 2. Summary update / delete / pin failure rollback & delayed success toast
    // -------------------------------------------------------------------------

    @Test
    fun updateSummaryFailureRollsBackMultipleDebouncedEditsToBaseline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher, summaryDebounceMs = 50L)
        val original = sampleSummary(id = "s1", title = "最初标题", markdown = "最初内容")
        state.summaries.add(original)
        state.openSummary(original)

        api.updateSummaryHandler = { _, _, _, _ ->
            throw WalnutApiException(500, "ERR", "save failed")
        }

        state.updateSummary("s1", "中间标题", "中间内容")
        assertEquals(SummarySaveState.Saving, state.summarySaveState)
        advanceTimeBy(20L)
        runCurrent()
        // Second edit supersedes first before debounce fires
        state.updateSummary("s1", "最终失败标题", "最终失败内容")
        assertEquals("最终失败标题", state.summaries[0].title)
        assertEquals(0, api.updateSummaryCallCount)

        advanceTimeBy(60L)
        runCurrent()

        assertEquals(1, api.updateSummaryCallCount)
        // Rolled back all the way to original server baseline, not intermediate edit
        assertEquals("最初标题", state.summaries[0].title)
        assertEquals("最初内容", state.summaries[0].markdown)
        assertEquals("最初标题", state.expandedSummary?.title)
        assertEquals(SummarySaveState.Failed, state.summarySaveState)
        assertEquals(1, state.summaryRollbackSeq)
        assertEquals(WalnutStrings.ZH_HANS.toastSummaryUpdateFailed, state.toastMessage)
    }

    @Test
    fun updateSummarySuccessTransitionsFromSavingToSavedWithServerDto() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher, summaryDebounceMs = 40L)
        val original = sampleSummary(id = "s1", title = "旧标题", markdown = "旧内容")
        state.summaries.add(original)
        state.openSummary(original)

        api.updateSummaryHandler = { id, title, content, _ ->
            ServerSummaryDto(
                id = id,
                channelId = "everything",
                title = title ?: "",
                content = content ?: "",
                pinned = false,
                updatedBy = "user",
                updatedAt = 1734200000000L,
            )
        }

        state.updateSummary("s1", "新标题", "新内容")
        assertEquals(SummarySaveState.Saving, state.summarySaveState)
        advanceTimeBy(50L)
        runCurrent()

        assertEquals(SummarySaveState.Saved, state.summarySaveState)
        assertEquals("新标题", state.summaries[0].title)
        assertEquals("新内容", state.summaries[0].markdown)
        assertNull(state.toastMessage)
    }

    @Test
    fun deleteSummaryWaitsForBackendAndRollsBackOnFailureOrFalse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val s1 = sampleSummary(id = "s1", title = "不可丢弃")
        val s2 = sampleSummary(id = "s2", title = "第二条")
        state.summaries.addAll(listOf(s1, s2))
        state.openSummary(s1)

        val deferred = CompletableDeferred<Boolean>()
        api.deleteSummaryHandler = { deferred.await() }

        state.deleteSummary("s1")
        runCurrent()
        // Before backend responds, success toast MUST NOT appear yet
        assertNull(state.toastMessage)
        assertEquals(1, state.summaries.size)

        // Backend returns deleted=false -> must rollback and show failure toast
        deferred.complete(false)
        runCurrent()

        assertEquals(2, state.summaries.size)
        assertEquals("s1", state.summaries[0].id)
        assertEquals("s1", state.expandedSummary?.id)
        assertEquals(WalnutStrings.ZH_HANS.toastSummaryDeleteFailed, state.toastMessage)

        // Now backend succeeds with deleted=true
        state.toastMessage = null
        api.deleteSummaryHandler = { true }
        state.deleteSummary("s1")
        runCurrent()

        assertEquals(1, state.summaries.size)
        assertEquals("s2", state.summaries[0].id)
        assertNull(state.expandedSummary)
        assertEquals(WalnutStrings.ZH_HANS.toastSummaryDeleted, state.toastMessage)
    }

    @Test
    fun toggleSummaryPinWaitsForBackendAndRollsBackOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val s1 = sampleSummary(id = "s1", pinned = false)
        state.summaries.add(s1)
        state.openSummary(s1)

        val deferred = CompletableDeferred<ServerSummaryDto>()
        api.updateSummaryHandler = { _, _, _, _ -> deferred.await() }

        state.toggleSummaryPin("s1")
        runCurrent()
        // Never toast pinned before backend persists
        assertNull(state.toastMessage)
        assertTrue(state.summaries[0].pinned)

        // Backend fails -> rollback pinned to false & show failure toast
        deferred.completeExceptionally(ConnectException("offline"))
        runCurrent()

        assertFalse(state.summaries[0].pinned)
        assertEquals(false, state.expandedSummary?.pinned)
        assertEquals(WalnutStrings.ZH_HANS.toastSummaryPinFailed, state.toastMessage)

        // Now backend succeeds -> toast appears only after persistence
        state.toastMessage = null
        api.updateSummaryHandler = { id, _, _, pinned ->
            ServerSummaryDto(
                id = id,
                channelId = "everything",
                title = "原标题",
                content = "原正文内容",
                pinned = pinned ?: false,
                updatedBy = "user",
                updatedAt = 1734200000000L,
            )
        }
        state.toggleSummaryPin("s1")
        runCurrent()

        assertTrue(state.summaries[0].pinned)
        assertEquals(WalnutStrings.ZH_HANS.toastSummaryPinned, state.toastMessage)
    }

    // -------------------------------------------------------------------------
    // 3. Engine State Machine Transitions & Ambient Sync
    // -------------------------------------------------------------------------

    @Test
    fun resolveEngineStateFromBootstrapMapsUnconfiguredAndConfiguredProperly() {
        assertEquals(EngineState.NeedsApiKey, resolveEngineStateFromBootstrap("unconfigured", false))
        assertEquals(EngineState.NeedsApiKey, resolveEngineStateFromBootstrap("unconfigured", true))
        assertEquals(EngineState.NeedsApiKey, resolveEngineStateFromBootstrap("deepseek", false))
        assertEquals(EngineState.NeedsApiKey, resolveEngineStateFromBootstrap("local-demo", false))
        assertEquals(EngineState.Ready, resolveEngineStateFromBootstrap("deepseek", true))
    }

    @Test
    fun engineStateTransitionsFromStartingToOfflineWhenBootstrapExhaustsRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher, retryCount = 3, retryDelayMs = 20L)
        var attempts = 0
        api.bootstrapHandler = {
            attempts++
            throw ConnectException("starting")
        }

        state.startBackendSync()
        runCurrent()
        assertEquals(EngineState.Starting, state.engineState)
        assertTrue(state.messages.isEmpty())

        advanceTimeBy(100L)
        runCurrent()

        assertEquals(3, attempts)
        assertEquals(EngineState.Offline, state.engineState)
        assertTrue(state.messages.isEmpty())
    }

    @Test
    fun engineStateTransitionsAcrossNeedsApiKeyRestartReadyAndOfflineReconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher, retryCount = 2, retryDelayMs = 10L)

        // 1. Cold start -> NeedsApiKey
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "unconfigured",
                configured = false,
                provider = "deepseek-official",
                model = "",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = emptyList(),
                tasks = emptyList(),
                summaries = emptyList(),
            )
        }
        api.ambientStatusHandler = { ServerAmbientStatusDto(mode = "tactical", bucketCount = 4) }

        state.startBackendSync()
        runCurrent()

        assertEquals(EngineState.NeedsApiKey, state.engineState)
        assertTrue(state.isApiKeyMissing)
        assertEquals(4, state.ambientBucketCount)
        assertTrue(state.messages.isEmpty())

        // 2. User saves API key -> restartBackendSync -> Starting, ignores SSE disconnect during restart, then Ready
        val readyGate = CompletableDeferred<BootstrapPayload>()
        api.bootstrapHandler = { readyGate.await() }

        state.restartBackendSync()
        runCurrent()
        assertEquals(EngineState.Starting, state.engineState)

        state.handleSseDisconnected()
        assertEquals(EngineState.Starting, state.engineState)

        readyGate.complete(
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = listOf(
                    ServerMessageDto(id = 7L, channelId = "everything", role = "assistant", content = "已就绪", createdAt = 1000L),
                ),
                tasks = emptyList(),
                summaries = emptyList(),
            ),
        )
        runCurrent()

        assertEquals(EngineState.Ready, state.engineState)
        assertEquals(1, state.messages.size)
        assertEquals(7L, state.messages[0].id)

        // 3. Runtime disconnect -> Offline; SSE reconnect -> Ready
        state.handleSseDisconnected()
        assertEquals(EngineState.Offline, state.engineState)

        state.handleSseConnected()
        runCurrent()
        assertEquals(EngineState.Ready, state.engineState)
    }

    @Test
    fun todayUsageSyncsOnBootstrapFallsBackAndUpdatesViaSse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        api.usageHandler = { AppLinkUsage(date = "2026-12-15", tokensUsed = 1_500L, callsUsed = 2) }

        state.startBackendSync()
        runCurrent()

        assertEquals(1_500L, state.todayUsage.tokensUsed)
        assertEquals(2, state.todayUsage.callsUsed)

        // SSE usage.updated pushes live increment & breakdown
        api.sseOnEvent?.invoke(
            "usage.updated",
            JSONObject().put(
                "usage",
                JSONObject()
                    .put("date", "2026-12-15")
                    .put("tokensUsed", 12_500L)
                    .put("callsUsed", 4)
                    .put("inputTokens", 2_000L)
                    .put("outputTokens", 2_500L)
                    .put("cacheReadTokens", 8_000L)
                    .put("cacheWriteTokens", 0L)
                    .put("lastContextTokens", 64_000L)
                    .put("contextWindow", 128_000L),
            ),
        )
        runCurrent()
        assertEquals(12_500L, state.todayUsage.tokensUsed)
        assertEquals(4, state.todayUsage.callsUsed)
        assertEquals(10_000L, state.todayUsage.billedInputTokens)
        assertEquals(2_500L, state.todayUsage.outputTokens)
        assertEquals(0.8f, state.todayUsage.cacheHitRate!!, 1e-4f)
        assertEquals(0.5f, state.todayUsage.contextFraction!!, 1e-4f)

        // Fallback reader kicks in when /api/usage fails
        api.usageHandler = { throw ConnectException("offline") }
        state.refreshTodayUsage {
            AppLinkUsage(date = "2026-12-15", tokensUsed = 9_800L, callsUsed = 3)
        }
        runCurrent()
        assertEquals(9_800L, state.todayUsage.tokensUsed)
        assertEquals(3, state.todayUsage.callsUsed)
    }

    @Test
    fun balanceRefreshThrottlesHandlesErrorsAndPersistsThreshold() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 100_000L
        val fakeBalance = FakeBalanceClient()
        var currentKey = ""
        var savedThreshold: Double? = null
        val (state, _) = createState(
            this,
            dispatcher,
            balanceClient = fakeBalance,
            clockMs = { nowMs },
        )
        state.apiKeyProvider = { currentKey }
        state.persistLowBalanceThreshold = { savedThreshold = it }

        // Empty key -> NoKey without calling network
        state.refreshBalance()
        runCurrent()
        assertEquals(BalanceStatus.NoKey, state.balanceState.status)
        assertEquals(0, fakeBalance.callCount)

        // Key set -> fetches balance
        currentKey = "sk-test-123"
        fakeBalance.handler = {
            BalanceResult.Ok(DeepSeekBalance(currency = "CNY", total = 3.5, granted = 0.5, toppedUp = 3.0))
        }
        state.refreshBalance()
        runCurrent()
        assertEquals(BalanceStatus.Ok, state.balanceState.status)
        assertEquals(3.5, state.balanceState.balance!!.total, 1e-6)
        assertTrue(state.balanceState.isLow)
        assertTrue(state.balanceState.showLowBanner)
        assertEquals(1, fakeBalance.callCount)

        // Within 60s without force -> throttled
        nowMs += 30_000L
        state.refreshBalance()
        runCurrent()
        assertEquals(1, fakeBalance.callCount)

        // Transient Unavailable preserves previously loaded balance
        fakeBalance.handler = { BalanceResult.Unavailable }
        state.refreshBalance(force = true)
        runCurrent()
        assertEquals(2, fakeBalance.callCount)
        assertEquals(BalanceStatus.Ok, state.balanceState.status)
        assertEquals(3.5, state.balanceState.balance!!.total, 1e-6)

        // Dismiss banner hides banner until threshold changes
        state.dismissLowBalanceBanner()
        assertFalse(state.balanceState.showLowBanner)
        state.setLowBalanceThreshold(10.0)
        assertEquals(10.0, savedThreshold!!, 1e-6)
        assertTrue(state.balanceState.showLowBanner)

        // InvalidKey clears cached balance and reports InvalidKey
        fakeBalance.handler = { BalanceResult.InvalidKey }
        state.refreshBalance(force = true)
        runCurrent()
        assertEquals(BalanceStatus.InvalidKey, state.balanceState.status)
        assertNull(state.balanceState.balance)
    }

    @Test
    fun formatTokenCountAndPercentFormatCompactly() {
        assertEquals("0", formatTokenCount(0L))
        assertEquals("999", formatTokenCount(999L))
        assertEquals("1K", formatTokenCount(1_000L))
        assertEquals("1.5K", formatTokenCount(1_500L))
        assertEquals("1M", formatTokenCount(999_950L))
        assertEquals("1.25M", formatTokenCount(1_250_000L))

        assertEquals("0%", formatPercent(0f))
        assertEquals("<1%", formatPercent(0.004f))
        assertEquals("12%", formatPercent(0.124f))
        assertEquals("100%", formatPercent(1.2f))
    }

    @Test
    fun idempotentRetryReusesClientMessageIdAndSendLockDropsDuplicates() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        // 1. First attempt fails with timeout -> draft restored
        api.sendMessageHandler = { _, _, _, _ -> throw SocketTimeoutException("timeout") }
        state.inputText = "幂等重试内容"
        state.sendCurrentMessage()
        runCurrent()

        assertEquals(1, api.sendCallCount)
        assertEquals("幂等重试内容", state.inputText)
        val firstKey = api.recordedClientMessageIds[0]
        assertTrue(!firstKey.isNullOrBlank())

        // 2. Second attempt is in-flight -> duplicate sendCurrentMessage() must be ignored, and same key is reused
        val sendGate = CompletableDeferred<ServerMessageDto>()
        api.sendMessageHandler = { _, _, _, _ -> sendGate.await() }
        state.sendCurrentMessage()
        runCurrent()
        assertTrue(state.isSendingInChannel("everything"))
        assertEquals(2, api.sendCallCount)
        assertEquals(firstKey, api.recordedClientMessageIds[1])

        // Duplicate tap while sending
        state.inputText = "不小心多点了一次"
        state.sendCurrentMessage()
        runCurrent()
        assertEquals(2, api.sendCallCount)

        sendGate.complete(
            ServerMessageDto(id = 100L, channelId = "everything", role = "user", content = "幂等重试内容", createdAt = 1000L),
        )
        runCurrent()
        assertFalse(state.isSendingInChannel("everything"))

        // 3. Subsequent distinct message generates a fresh clientMessageId
        api.sendMessageHandler = { _, text, _, _ ->
            ServerMessageDto(id = 101L, channelId = "everything", role = "user", content = text, createdAt = 2000L)
        }
        state.sendCurrentMessage()
        runCurrent()
        assertEquals(3, api.sendCallCount)
        assertTrue(api.recordedClientMessageIds[2] != firstKey)
    }

    @Test
    fun attachmentSaveFailedRestoresDraftAndShowsAttachmentToast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        api.sendMessageHandler = { _, _, _, _ ->
            throw WalnutApiException(422, "ATTACHMENT_SAVE_FAILED", "disk full")
        }
        var restored = false
        state.sendSegmentsMessage(
            segments = listOf(MessageSegment.Text("附上截图"), MessageSegment.Image(id = "img-1", uri = "file:///bad.png")),
            rawText = "附上截图",
            onRestoreDraft = { restored = true },
        )
        runCurrent()

        assertTrue(restored)
        assertEquals(WalnutStrings.ZH_HANS.toastSendFailedAttachment("disk full"), state.toastMessage)
        assertTrue(state.messages.isEmpty())
    }

    @Test
    fun channelSwitchIsolatesDraftsAndRoutesFailureRestoreToSourceChannel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(
                    ServerChannelDto("everything", "Everything", "", isRoot = true),
                    ServerChannelDto("work", "Work", "", isRoot = false),
                ),
                messages = emptyList(),
                tasks = emptyList(),
                summaries = emptyList(),
            )
        }
        state.startBackendSync()
        runCurrent()

        // Compose draft + quote in Everything, switch to Work, draft stays isolated
        state.inputText = "大厅草稿"
        state.quoteRef = QuoteRef("引用卡", "内容", messageId = 5L)
        state.selectChannel("work")
        assertEquals("", state.inputText)
        assertNull(state.quoteRef)

        state.inputText = "工作草稿"
        state.selectChannel("everything")
        assertEquals("大厅草稿", state.inputText)
        assertEquals(5L, state.quoteRef?.messageId)

        // Start sending from Everything, switch to Work while request is suspended, then fail Everything send
        val failGate = CompletableDeferred<ServerMessageDto>()
        api.sendMessageHandler = { _, _, _, _ -> failGate.await() }
        state.sendCurrentMessage()
        runCurrent()

        state.selectChannel("work")
        assertEquals("工作草稿", state.inputText)

        failGate.completeExceptionally(SocketTimeoutException("slow"))
        runCurrent()

        // Active channel Work's draft must NOT be overwritten
        assertEquals("工作草稿", state.inputText)
        assertNull(state.quoteRef)

        // Switching back to Everything reveals its restored draft & quote
        state.selectChannel("everything")
        assertEquals("大厅草稿", state.inputText)
        assertEquals(5L, state.quoteRef?.messageId)
    }

    @Test
    fun upsertMessageInsertsAscendingAndBootstrapPreservesOlderHistoryWithRunningChannels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        // Simulate older paged message + higher-id SSE message, then out-of-order SSE message in the middle
        api.sseOnEvent?.invoke(
            "message.created",
            JSONObject().put(
                "message",
                JSONObject().put("id", 2L).put("channelId", "everything").put("role", "user").put("content", "很早").put("createdAt", 100L),
            ),
        )
        api.sseOnEvent?.invoke(
            "message.created",
            JSONObject().put(
                "message",
                JSONObject().put("id", 10L).put("channelId", "everything").put("role", "assistant").put("content", "较晚").put("createdAt", 300L),
            ),
        )
        api.sseOnEvent?.invoke(
            "message.created",
            JSONObject().put(
                "message",
                JSONObject().put("id", 5L).put("channelId", "everything").put("role", "user").put("content", "中间").put("createdAt", 200L),
            ),
        )
        runCurrent()
        assertEquals(listOf(2L, 5L, 10L), state.messages.map { it.id })

        // Reconnect bootstrap only carries tail [10L, 11L] + runningChannels = ["everything"]
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = listOf(
                    ServerMessageDto(id = 10L, channelId = "everything", role = "assistant", content = "较晚(更新)", createdAt = 300L),
                    ServerMessageDto(id = 11L, channelId = "everything", role = "user", content = "最新", createdAt = 400L),
                ),
                tasks = emptyList(),
                summaries = emptyList(),
                runningChannels = listOf("everything"),
            )
        }
        state.handleSseDisconnected()
        state.handleSseConnected()
        runCurrent()

        // Older paged messages (2L, 5L) preserved and list remains strictly sorted
        assertEquals(listOf(2L, 5L, 10L, 11L), state.messages.map { it.id })
        assertTrue(state.awaitingReplyChannels.containsKey("everything"))

        // Subsequent bootstrap with empty runningChannels clears awaiting state
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = emptyList(),
                tasks = emptyList(),
                summaries = emptyList(),
                runningChannels = emptyList(),
            )
        }
        state.handleSseDisconnected()
        state.handleSseConnected()
        runCurrent()
        assertFalse(state.awaitingReplyChannels.containsKey("everything"))
    }

    @Test
    fun channelTurnSseDrivesAwaitingReplyWithFiveMinuteCrashGuard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        api.sseOnEvent?.invoke(
            "channel.turn",
            JSONObject().put("channelId", "everything").put("status", "running"),
        )
        runCurrent()
        assertTrue(state.awaitingReplyChannels.containsKey("everything"))

        // Still awaiting after 60s (old 45s timeout removed in favor of 5-min crash guard)
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(state.awaitingReplyChannels.containsKey("everything"))

        // SSE idle clears immediately
        api.sseOnEvent?.invoke(
            "channel.turn",
            JSONObject().put("channelId", "everything").put("status", "idle"),
        )
        runCurrent()
        assertFalse(state.awaitingReplyChannels.containsKey("everything"))

        // Verify 300s crash guard eventually clears orphaned running turn if SSE dies silently
        api.sseOnEvent?.invoke(
            "channel.turn",
            JSONObject().put("channelId", "everything").put("status", "running"),
        )
        runCurrent()
        advanceTimeBy(300_001L)
        runCurrent()
        assertFalse(state.awaitingReplyChannels.containsKey("everything"))
    }

    @Test
    fun respondApprovalGuardsDoubleClickAndRollsBackWhenBothRequestsFail() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        val item1 = PendingApprovalItem(id = "app-1", title = "发短信")
        val item2 = PendingApprovalItem(id = "app-2", title = "查日历")
        state.pendingApprovals.addAll(listOf(item1, item2))

        val gate = CompletableDeferred<Boolean>()
        api.respondApprovalHandler = { _, _, _ -> gate.await() }
        api.fetchApprovalsHandler = { throw ConnectException("offline") }

        state.respondApproval("app-1", approved = true)
        state.respondApproval("app-1", approved = true) // double-click while in flight
        runCurrent()

        assertEquals(1, api.respondApprovalCallCount)
        assertEquals(listOf("app-2"), state.pendingApprovals.map { it.id })

        gate.completeExceptionally(ConnectException("network dropped"))
        runCurrent()

        assertEquals(1, api.fetchApprovalsCallCount)
        // Explicit snapshot rollback restores app-1 at original index 0 when both respond & fetchApprovals fail
        assertEquals(listOf("app-1", "app-2"), state.pendingApprovals.map { it.id })
    }

    @Test
    fun replyToTaskAndStopTaskInvokeCallbacksOnlyOnConfirmedOutcome() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        val okTask = ServerTaskDto(
            id = "task-1",
            channelId = "everything",
            title = "订票",
            brief = "",
            originMessage = "订票",
            status = "working",
            latestReport = "已收到补充",
            questionText = null,
            questionOptions = emptyList(),
            updatedAt = 1000L,
        )

        var replySucceeded = 0
        var replyFailed = 0
        api.replyToTaskHandler = { _, _ -> throw ConnectException("offline") }
        state.replyToTask("task-1", "选二等座", onSuccess = { replySucceeded++ }, onFailure = { replyFailed++ })
        runCurrent()
        assertEquals(0, replySucceeded)
        assertEquals(1, replyFailed)

        api.replyToTaskHandler = { _, _ -> okTask }
        state.replyToTask("task-1", "选二等座", onSuccess = { replySucceeded++ }, onFailure = { replyFailed++ })
        runCurrent()
        assertEquals(1, replySucceeded)
        assertEquals(1, replyFailed)

        var stopSucceeded = 0
        var stopFailed = 0
        api.stopTaskHandler = { _ -> throw ConnectException("offline") }
        state.stopTask("task-1", onSuccess = { stopSucceeded++ }, onFailure = { stopFailed++ })
        runCurrent()
        assertEquals(0, stopSucceeded)
        assertEquals(1, stopFailed)

        api.stopTaskHandler = { _ -> okTask.copy(status = "stopped") }
        state.stopTask("task-1", onSuccess = { stopSucceeded++ }, onFailure = { stopFailed++ })
        runCurrent()
        assertEquals(1, stopSucceeded)
        assertEquals(1, stopFailed)
    }

    @Test
    fun channelTurnMissingCredentialTransitionsEngineStateToNeedsApiKey() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()
        assertEquals(EngineState.Ready, state.engineState)

        api.sseOnEvent?.invoke(
            "channel.turn",
            JSONObject().put("channelId", "everything").put("status", "running"),
        )
        runCurrent()
        assertTrue(state.awaitingReplyChannels.containsKey("everything"))

        api.sseOnEvent?.invoke(
            "channel.turn",
            JSONObject()
                .put("channelId", "everything")
                .put("status", "error")
                .put("errorCode", "MISSING_CREDENTIAL"),
        )
        runCurrent()

        assertFalse(state.awaitingReplyChannels.containsKey("everything"))
        assertEquals(EngineState.NeedsApiKey, state.engineState)
        assertTrue(state.isApiKeyMissing)
        assertEquals(WalnutStrings.ZH_HANS.toastApiKeyRequired, state.toastMessage)
    }

    @Test
    fun rsiEventsStaySilentWithoutUserToast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()
        state.toastMessage = null

        api.sseOnEvent?.invoke("rsi.dream.finished", JSONObject())
        runCurrent()
        assertNull(state.toastMessage)

        api.sseOnEvent?.invoke("rsi.rollback", JSONObject())
        runCurrent()
        assertNull(state.toastMessage)
    }

    @Test
    fun taskHandbackShowsLocalizedToast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        state.currentStrings = WalnutStrings.EN
        api.sseOnEvent?.invoke("task.handback", JSONObject())
        runCurrent()
        assertEquals(WalnutStrings.EN.toastTaskHandback, state.toastMessage)
    }

    @Test
    fun rootChannelLocalizesDisplayNameWhilePreservingEverythingId() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, _) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()

        assertEquals("everything", state.channels[0].id)
        assertEquals(WalnutStrings.ZH_HANS.channelRootName, state.channels[0].name)
        assertEquals(WalnutStrings.ZH_HANS.channelRootName, state.channelNameOf("everything"))

        state.currentStrings = WalnutStrings.ZH_HANT
        assertEquals("everything", state.channels[0].id)
        assertEquals(WalnutStrings.ZH_HANT.channelRootName, state.channels[0].name)

        state.currentStrings = WalnutStrings.EN
        assertEquals("everything", state.channels[0].id)
        assertEquals("Everything", state.channels[0].name)
    }


    @Test
    fun userActionConnectCardParsesFieldsAndUpdatesAcrossBootstrapAndSseEvents() = runTest {
        // DTO parsing: user-action fields are kept; missing kind defaults to oauth
        val parsedLegacy = WalnutApiClient.parseConnectCard(
            JSONObject().put("id", "conn-legacy").put("appId", "canva").put("appName", "Canva").put("status", "pending"),
        )
        assertEquals("oauth", parsedLegacy.kind)

        val parsedUserAction = WalnutApiClient.parseConnectCard(
            JSONObject()
                .put("id", "conn-1").put("kind", "user-action").put("appId", "google-drive").put("appName", "Google Drive")
                .put("title", "需要你帮忙配一下 Google Drive")
                .put("purpose", "用来查看你的云盘文件")
                .put("instruction", "1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端")
                .put("actionLabel", "去配置")
                .put("url", "https://console.cloud.google.com/apis/credentials")
                .put("status", "pending"),
        )
        assertEquals("user-action", parsedUserAction.kind)
        assertEquals("需要你帮忙配一下 Google Drive", parsedUserAction.title)
        assertEquals("用来查看你的云盘文件", parsedUserAction.purpose)
        assertEquals("1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端", parsedUserAction.instruction)
        assertEquals("去配置", parsedUserAction.actionLabel)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = emptyList(),
                tasks = emptyList(),
                summaries = emptyList(),
                pendingConnects = listOf(
                    ServerConnectCardDto(
                        id = "conn-1",
                        kind = "user-action",
                        channelId = "everything",
                        appId = "google-drive",
                        appName = "Google Drive",
                        title = "需要你帮忙配一下 Google Drive",
                        purpose = "用来查看你的云盘文件",
                        instruction = "1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端",
                        actionLabel = "去配置",
                        url = "https://console.cloud.google.com/apis/credentials",
                        status = "pending",
                    ),
                ),
            )
        }
        state.startBackendSync()
        runCurrent()

        assertEquals(1, state.connectCards.size)
        val bootCard = state.connectCards[0]
        assertEquals("user-action", bootCard.kind)
        assertEquals("需要你帮忙配一下 Google Drive", bootCard.title)
        assertEquals("用来查看你的云盘文件", bootCard.purpose)
        assertEquals("1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端", bootCard.instruction)
        assertEquals("去配置", bootCard.actionLabel)

        // SSE resolved event keeps user-action fields and flips status to connected
        api.sseOnEvent?.invoke(
            "connect.resolved",
            JSONObject().put(
                "card",
                JSONObject()
                    .put("id", "conn-1").put("kind", "user-action").put("appId", "google-drive").put("appName", "Google Drive")
                    .put("title", "需要你帮忙配一下 Google Drive")
                    .put("purpose", "用来查看你的云盘文件")
                    .put("instruction", "1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端")
                    .put("actionLabel", "去配置")
                    .put("url", "https://console.cloud.google.com/apis/credentials")
                    .put("status", "connected"),
            ),
        )
        runCurrent()
        assertEquals(1, state.connectCards.size)
        assertEquals("connected", state.connectCards[0].status)
        assertEquals("user-action", state.connectCards[0].kind)
        assertEquals("1. 打开 Google Cloud 控制台\n2. 创建 OAuth 客户端", state.connectCards[0].instruction)
    }

    @Test
    fun cachedChatRestoresSynchronouslyBeforeFirstFrame() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, _) = createState(this, dispatcher)
        val cache = JSONObject()
            .put(
                "channels",
                JSONArray().put(
                    JSONObject()
                        .put("id", "everything")
                        .put("name", "Everything")
                        .put("description", "")
                        .put("isRoot", true),
                ),
            )
            .put(
                "messagesByChannel",
                JSONObject().put(
                    "everything",
                    JSONArray().put(
                        JSONObject()
                            .put("id", 11)
                            .put("channelId", "everything")
                            .put("role", "assistant")
                            .put("content", "缓存消息")
                            .put("createdAt", 3000L),
                    ),
                ),
            )
        state.chatCacheLoader = { cache }
        state.chatCacheWriter = {}

        state.restoreCachedChatSync()

        assertEquals(EngineState.Starting, state.engineState)
        assertEquals("everything", state.activeChannelId)
        assertEquals(listOf(11L), state.visibleMessages.map { it.id })
        assertEquals("缓存消息", (state.visibleMessages[0] as ChatMessage.AiPlain).text)
    }

    @Test
    fun cachedChatRestoresImmediatelyWhileEngineStillStarting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        api.bootstrapHandler = { throw ConnectException("engine not ready") }
        val cache = JSONObject()
            .put(
                "channels",
                JSONArray().put(
                    JSONObject()
                        .put("id", "everything")
                        .put("name", "Everything")
                        .put("description", "")
                        .put("isRoot", true),
                ),
            )
            .put(
                "messagesByChannel",
                JSONObject().put(
                    "everything",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", 1)
                                .put("channelId", "everything")
                                .put("role", "user")
                                .put("content", "旧消息一")
                                .put("createdAt", 1000L),
                        )
                        .put(
                            JSONObject()
                                .put("id", 2)
                                .put("channelId", "everything")
                                .put("role", "assistant")
                                .put("content", "旧消息二")
                                .put("createdAt", 2000L),
                        ),
                ),
            )
        state.chatCacheLoader = { cache }
        state.chatCacheWriter = {}

        state.startBackendSync()
        runCurrent()

        assertEquals(EngineState.Starting, state.engineState)
        assertEquals("everything", state.activeChannelId)
        assertEquals(listOf(1L, 2L), state.visibleMessages.map { it.id })
        assertEquals("旧消息一", (state.visibleMessages[0] as ChatMessage.User).text)
        assertEquals("旧消息二", (state.visibleMessages[1] as ChatMessage.AiPlain).text)
    }

    @Test
    fun freshSyncDropsStaleCachedMessagesAndUpdatesCache() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        fun rawMessage(id: Long, content: String) = JSONObject()
            .put("id", id)
            .put("channelId", "everything")
            .put("role", "assistant")
            .put("content", content)
            .put("createdAt", id * 1000L)
        val cache = JSONObject()
            .put(
                "channels",
                JSONArray().put(
                    JSONObject()
                        .put("id", "everything")
                        .put("name", "Everything")
                        .put("description", "")
                        .put("isRoot", true),
                ),
            )
            .put(
                "messagesByChannel",
                JSONObject().put(
                    "everything",
                    JSONArray().put(rawMessage(5, "旧内容")).put(rawMessage(6, "已删除")),
                ),
            )
        val fresh5 = rawMessage(5, "新内容")
        val fresh7 = rawMessage(7, "最新")
        api.bootstrapHandler = {
            BootstrapPayload(
                mode = "deepseek",
                configured = true,
                provider = "deepseek-official",
                model = "deepseek-chat",
                channels = listOf(ServerChannelDto("everything", "Everything", "", isRoot = true)),
                messages = listOf(
                    ServerMessageDto(5, "everything", "assistant", "新内容", 5000L, raw = fresh5),
                    ServerMessageDto(7, "everything", "assistant", "最新", 7000L, raw = fresh7),
                ),
                tasks = emptyList(),
                summaries = emptyList(),
            )
        }
        var savedText: String? = null
        state.chatCacheLoader = { cache }
        state.chatCacheWriter = { savedText = it }

        state.startBackendSync()
        runCurrent()

        assertEquals(listOf(5L, 7L), state.visibleMessages.map { it.id })
        assertEquals("新内容", (state.visibleMessages[0] as ChatMessage.AiPlain).text)
        advanceTimeBy(350)
        runCurrent()
        val savedIds = JSONObject(savedText!!)
            .getJSONObject("messagesByChannel")
            .getJSONArray("everything")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getLong("id") } }
        assertEquals(listOf(5L, 7L), savedIds)
    }

    @Test
    fun replyToDecisionCreatesReceiptWithQuestionAndAnswer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.engineState = EngineState.Ready
        state.activeTasks.add(
            ActiveTaskItem(
                id = "task-1",
                channelId = "everything",
                title = "订餐厅",
                rawStatus = "needs_input",
                statusLabel = "待处理",
                tone = TaskTone.Amber,
                questionText = "这两家更想订哪一家？",
                questionOptions = listOf("A 川菜", "B 粤菜"),
            ),
        )
        api.replyToTaskHandler = { _, _ ->
            ServerTaskDto(
                id = "task-1",
                channelId = "everything",
                title = "订餐厅",
                brief = "",
                originMessage = "",
                status = "working",
                latestReport = "",
                questionText = null,
                questionOptions = emptyList(),
                updatedAt = 1000L,
            )
        }
        var ok = false
        state.replyToTask("task-1", "B 粤菜", onSuccess = { ok = true })
        runCurrent()
        assertTrue(ok)
        val receipt = state.receipts.single()
        assertEquals("这两家更想订哪一家？", receipt.subject)
        assertEquals("B 粤菜", receipt.result)
        assertEquals(ReceiptAction.OpenTask, receipt.actionKind)
        assertEquals("task-1", receipt.actionRef)
        // Receipt joins the chat flow after the messages.
        assertEquals(1, state.visibleChatFlow.count { it is ChatFlowEntry.Receipt })
    }

    @Test
    fun connectSkipRemovesPendingCardAndLeavesReceipt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.connectCards.add(
            ConnectCardItem(
                id = "c-1",
                taskId = "task-1",
                channelId = "everything",
                appId = "gdrive",
                appName = "Google Drive",
                title = "配置 Google Drive",
                url = "https://example.com/oauth",
                status = "pending",
            ),
        )
        api.respondConnectHandler = { _, _, _ -> true }
        state.respondConnect("c-1", action = "skip")
        runCurrent()
        assertTrue(state.visiblePendingConnectCards.isEmpty())
        val receipt = state.receipts.single()
        assertEquals("connect_c-1", receipt.id)
        assertEquals(ReceiptTone.Muted, receipt.tone)
        assertEquals("配置 Google Drive", receipt.subject)
        assertEquals(WalnutStrings.ZH_HANS.chatReceiptConnectSkipped, receipt.result)
        assertEquals(ReceiptAction.ReopenConnect, receipt.actionKind)
    }

    @Test
    fun connectResolvedEventCreatesConnectedReceipt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.startBackendSync()
        runCurrent()
        api.sseOnEvent?.invoke(
            "connect.resolved",
            JSONObject().put(
                "card",
                JSONObject()
                    .put("id", "c-2")
                    .put("taskId", "task-9")
                    .put("channelId", "everything")
                    .put("appName", "Google Drive")
                    .put("title", "配置 Google Drive")
                    .put("status", "connected")
                    .put("accountLabel", "mingrui@example.com"),
            ),
        )
        runCurrent()
        val receipt = state.receipts.single()
        assertEquals(ReceiptTone.Ok, receipt.tone)
        assertEquals("✓", receipt.icon)
        assertEquals(WalnutStrings.ZH_HANS.chatReceiptConnectedAccount("mingrui@example.com"), receipt.result)
        assertEquals(ReceiptAction.OpenTask, receipt.actionKind)
        assertEquals("task-9", receipt.actionRef)
    }

    @Test
    fun respondApprovalSuccessCreatesReceiptWithCommandSummary() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.pendingApprovals.add(
            PendingApprovalItem(
                id = "app-1",
                taskId = "task-3",
                channelId = "everything",
                title = "运行测试命令",
                argsPreview = "npm test -- --runInBand\nline 2",
            ),
        )
        api.respondApprovalHandler = { _, _, _ -> true }
        state.respondApproval("app-1", approved = true)
        runCurrent()
        val receipt = state.receipts.single()
        assertEquals(ReceiptTone.Ok, receipt.tone)
        assertEquals("运行测试命令", receipt.subject)
        assertEquals("已允许 · npm test -- --runInBand", receipt.result)
        assertEquals(ReceiptAction.OpenTask, receipt.actionKind)
    }

    @Test
    fun stopChannelReplyClearsPendingBubbleAndLeavesStoppedReceipt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (state, api) = createState(this, dispatcher)
        state.currentStrings = WalnutStrings.ZH_HANS
        state.engineState = EngineState.Ready
        state.messages.add(
            ChatMessage.User(
                id = 1L,
                channelId = "everything",
                time = "16:12",
                text = "查明天上海天气",
                timestampMs = 1_000L,
            ),
        )
        state.awaitingReplyChannels["everything"] = 2_000L
        var stoppedChannel = ""
        api.stopChannelReplyHandler = { cid ->
            stoppedChannel = cid
            true
        }
        state.stopChannelReply("everything")
        runCurrent()
        assertEquals("everything", stoppedChannel)
        assertFalse(state.awaitingReplyChannels.containsKey("everything"))
        assertFalse(state.isStoppingChannel("everything"))
        val receipt = state.receipts.single()
        assertEquals(ReceiptTone.Muted, receipt.tone)
        assertEquals("■", receipt.icon)
        assertEquals("查明天上海天气", receipt.subject)
        assertEquals(WalnutStrings.ZH_HANS.chatReceiptReplyStopped, receipt.result)
        assertEquals(ReceiptAction.ResendLast, receipt.actionKind)
        assertEquals("everything", receipt.actionRef)
    }
}
