package ai.walnut.app.data

import ai.walnut.app.i18n.WalnutStrings
import ai.walnut.app.runtime.WalnutRuntimeController
import ai.walnut.app.settings.AppLinkUsage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class ServerChannelDto(
    val id: String,
    val name: String,
    val description: String,
    val isRoot: Boolean,
)

sealed class MessageSegmentDto {
    abstract fun toJson(): JSONObject

    data class Text(val text: String) : MessageSegmentDto() {
        override fun toJson(): JSONObject = JSONObject()
            .put("type", "text")
            .put("text", text)
    }

    data class Image(
        val id: String,
        val uri: String,
        val mimeType: String = "image/jpeg",
        val label: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val dataBase64: String? = null,
        val attachmentId: String? = null,
        val storedPath: String? = null,
    ) : MessageSegmentDto() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "image")
            if (id.isNotBlank()) put("id", id)
            if (uri.isNotBlank()) put("uri", uri)
            if (mimeType.isNotBlank()) put("mimeType", mimeType)
            if (label.isNotBlank()) put("label", label)
            if (width > 0) put("width", width)
            if (height > 0) put("height", height)
            if (!dataBase64.isNullOrBlank()) put("dataBase64", dataBase64)
            if (!attachmentId.isNullOrBlank()) put("attachmentId", attachmentId)
            if (!storedPath.isNullOrBlank()) put("storedPath", storedPath)
        }
    }

    data class File(
        val id: String,
        val uri: String,
        val name: String,
        val mimeType: String = "application/octet-stream",
        val sizeBytes: Long = 0L,
        val dataBase64: String? = null,
        val attachmentId: String? = null,
        val storedPath: String? = null,
    ) : MessageSegmentDto() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "file")
            if (id.isNotBlank()) put("id", id)
            if (uri.isNotBlank()) put("uri", uri)
            if (name.isNotBlank()) put("name", name)
            if (mimeType.isNotBlank()) put("mimeType", mimeType)
            if (sizeBytes >= 0L) put("sizeBytes", sizeBytes)
            if (!dataBase64.isNullOrBlank()) put("dataBase64", dataBase64)
            if (!attachmentId.isNullOrBlank()) put("attachmentId", attachmentId)
            if (!storedPath.isNullOrBlank()) put("storedPath", storedPath)
        }
    }
}

data class ServerMessageMetaDto(
    val cardType: String? = null,
    val taskId: String? = null,
    val replyToMessageId: Long? = null,
    val fromTaskId: String? = null,
    val dispatchedTaskId: String? = null,
    val dispatchedTaskTitle: String? = null,
    val taskTitle: String? = null,
    val taskState: String? = null,
    val delivery: String? = null,
    val errorCode: String? = null,
    val errorDetail: String? = null,
    val retryable: Boolean? = null,
    val actionHint: String? = null,
    val agentId: String? = null,
    val agentKind: String? = null,
    val source: String? = null,
    val cueId: String? = null,
    val headline: String? = null,
    val segments: List<MessageSegmentDto> = emptyList(),
    val artifacts: List<String> = emptyList(),
)

data class ServerMessageDto(
    val id: Long,
    val channelId: String,
    val role: String,
    val content: String,
    val createdAt: Long,
    val meta: ServerMessageMetaDto = ServerMessageMetaDto(),
    val raw: JSONObject? = null,
)

data class ServerMessageSearchMatchDto(
    val id: Long,
    val channelId: String,
    val channelName: String,
    val role: String,
    val content: String,
    val createdAt: Long,
)

data class TaskChecklistItemDto(
    val content: String,
    val status: String = "pending",
)

data class ServerTaskDto(
    val id: String,
    val channelId: String,
    val title: String,
    val brief: String,
    val originMessage: String,
    val status: String,
    val latestReport: String,
    val questionText: String?,
    val questionOptions: List<String>,
    val updatedAt: Long,
    val cardType: String? = null,
    val checklist: List<TaskChecklistItemDto> = emptyList(),
    val defaultOption: String? = null,
)

data class ServerMemoryDto(
    val id: Long,
    val content: String,
    val kind: String = "fact",
    val source: String = "user",
    val status: String = "active",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class ServerRsiRunDto(
    val id: Long,
    val trigger: String = "",
    val status: String = "",
    val phase: String = "",
    val startedAt: Long = 0L,
    val finishedAt: Long? = null,
)

data class ServerRsiStatusDto(
    val enabled: Boolean = false,
    val lastDreamAt: Long? = null,
    val pendingDrafts: Int = 0,
    val memoriesSummary: String = "",
    val appNotesSummary: String = "",
    val skillCount: Int = 0,
    val runs: List<ServerRsiRunDto> = emptyList(),
)

data class ServerRsiDreamResultDto(
    val ok: Boolean = true,
    val started: Boolean = false,
    val reason: String? = null,
    val runId: Long? = null,
    val status: String? = null,
)

data class ServerAmbientStatusDto(
    val mode: String? = null,
    val bucketCount: Int? = null,
    val socialSessionId: String? = null,
    val qwenConnection: String? = null,
    val degradedReason: String? = null,
    val consentGranted: Boolean? = null,
    val qwenConfigured: Boolean? = null,
    val audioSeconds: Double? = null,
)

data class QwenTestResult(
    val ok: Boolean = false,
    val code: String? = null,
    val error: String? = null,
    val model: String? = null,
    val region: String? = null,
    val sessionId: String? = null,
)

data class ServerSummaryDto(
    val id: String,
    val channelId: String,
    val title: String,
    val content: String,
    val pinned: Boolean,
    val updatedBy: String,
    val updatedAt: Long,
)

data class ServerApprovalDto(
    val id: String,
    val sessionId: String = "",
    val taskId: String? = null,
    val channelId: String? = null,
    val title: String = "",
    val description: String = "",
    val toolName: String = "",
    val reason: String = "",
    val argsPreview: String = "",
    val status: String = "pending",
    val createdAt: Long = 0L,
)

data class PhonePendingPromptDto(
    val promptId: String,
    val action: String,
    val target: String,
    val appName: String,
    val packageName: String,
    val reason: String,
    val createdAt: Long = 0L,
)

data class PhoneStepDto(
    val id: String,
    val tool: String,
    val summary: String,
    val status: String,
    val timestamp: Long = 0L,
)

data class PhoneLiveStateDto(
    val taskId: String,
    val cardType: String = "phone_live",
    val status: String = "idle",
    val screenMode: String = "main",
    val appName: String = "",
    val packageName: String = "",
    val currentAction: String = "",
    val steps: List<PhoneStepDto> = emptyList(),
    val frameSeq: Long = 0L,
    val pendingPrompt: PhonePendingPromptDto? = null,
    val handoffReason: String? = null,
    val updatedAt: Long = 0L,
)

data class PhoneFrameResult(
    val bytes: ByteArray,
    val frameSeq: Long,
    val contentType: String = "image/jpeg",
)

data class ServerScheduleDto(
    val id: String,
    val kind: String,
    val title: String,
    val prompt: String,
    val status: String,
    val scheduledAt: String,
    val time: String? = null,
    val timeZone: String? = null,
    val weekdays: List<Int> = emptyList(),
    val everySeconds: Int? = null,
    val expression: String? = null,
    val rrule: String? = null,
    val channelId: String = "everything",
    val channelName: String = "",
    val lastDeliveredAt: String? = null,
    val executionActive: Boolean = false,
)

data class ServerConnectCardDto(
    val id: String,
    val kind: String = "oauth",
    val taskId: String? = null,
    val channelId: String? = null,
    val appId: String = "",
    val appName: String = "",
    val title: String = "",
    val purpose: String = "",
    val instruction: String = "",
    val actionLabel: String = "",
    val url: String? = null,
    val code: String? = null,
    val status: String = "pending",
    val accountLabel: String? = null,
    val reason: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
)

data class RuntimeInfo(
    val mode: String,
    val configured: Boolean,
    val provider: String,
    val model: String,
)

data class ChannelsPayload(
    val channels: List<ServerChannelDto>,
    val runningChannels: List<String> = emptyList(),
)

data class ChannelMessagesPage(
    val messages: List<ServerMessageDto>,
    val hasMore: Boolean = false,
)

data class TasksPage(
    val tasks: List<ServerTaskDto>,
    val attentionCount: Int = 0,
    val nextCursor: String? = null,
)

data class SummariesPage(
    val summaries: List<ServerSummaryDto>,
    val nextCursor: String? = null,
)

data class EngineInfo(
    val skillsCount: Int = 0,
    val mcpServers: List<String> = emptyList(),
)

class WalnutApiException(
    val statusCode: Int,
    val code: String?,
    val errorMessage: String,
) : IllegalStateException("HTTP $statusCode${if (!code.isNullOrBlank()) " [$code]" else ""}: $errorMessage")

open class WalnutApiClient(
    val baseUrl: String = DEFAULT_BASE_URL,
    private val tokenProvider: () -> String = { WalnutRuntimeController.apiToken() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectTimeoutMs: Int = 4000,
    private val readTimeoutMs: Int = 30000,
) {
    private val normalizedBaseUrl: String
        get() = baseUrl.trimEnd('/')

    private fun HttpURLConnection.applyAuthHeader() {
        val token = tokenProvider().trim()
        if (token.isNotEmpty()) {
            setRequestProperty("Authorization", "Bearer $token")
        }
    }

    fun attachmentUrl(attachmentId: String): String {
        val encodedId = URLEncoder.encode(attachmentId.trim(), "UTF-8")
        return "$normalizedBaseUrl/api/attachments/$encodedId"
    }

    open fun downloadAttachmentToFile(attachmentId: String, targetFile: File): Boolean {
        val cleanId = attachmentId.trim()
        if (cleanId.isEmpty()) return false
        val parent = targetFile.parentFile ?: return false
        parent.mkdirs()
        val conn = (URL(attachmentUrl(cleanId)).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs.coerceAtMost(15000)
            applyAuthHeader()
        }
        val tmp = File(parent, "${targetFile.name}.tmp.${System.nanoTime()}")
        return try {
            if (conn.responseCode !in 200..299) return false
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                return false
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            true
        } catch (_: Throwable) {
            tmp.delete()
            false
        } finally {
            conn.disconnect()
        }
    }

    private fun requestJson(method: String, path: String, body: JSONObject? = null): JSONObject {
        val conn = (URL("$normalizedBaseUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            applyAuthHeader()
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body.toString())
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val parsed = runCatching { if (text.isBlank()) null else JSONObject(text) }.getOrNull()
                val errCode = parsed?.optString("code", "")?.takeIf { it.isNotBlank() }
                val errMsg = parsed?.optString("error", "")?.takeIf { it.isNotBlank() } ?: text
                throw WalnutApiException(
                    statusCode = code,
                    code = errCode,
                    errorMessage = errMsg,
                )
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    open suspend fun fetchRuntime(): RuntimeInfo = withContext(ioDispatcher) {
        val json = requestJson("GET", "/api/runtime")
        val mode = json.optString("mode", "unconfigured")
        RuntimeInfo(
            mode = mode,
            configured = json.optBoolean("configured", mode != "unconfigured"),
            provider = json.optString("provider", ""),
            model = json.optString("model", ""),
        )
    }

    open suspend fun fetchChannels(): ChannelsPayload = withContext(ioDispatcher) {
        val json = requestJson("GET", "/api/channels")
        ChannelsPayload(
            channels = parseChannels(json.optJSONArray("channels")),
            runningChannels = parseStringList(json.optJSONArray("runningChannels")),
        )
    }

    open suspend fun fetchTasks(
        channelId: String? = null,
        limit: Int = 20,
        cursor: String? = null,
        statuses: List<String> = emptyList(),
    ): TasksPage = withContext(ioDispatcher) {
        val params = mutableListOf("limit=${limit.coerceIn(1, 100)}")
        if (!channelId.isNullOrBlank()) params.add("channelId=${URLEncoder.encode(channelId, "UTF-8")}")
        if (!cursor.isNullOrBlank()) params.add("cursor=${URLEncoder.encode(cursor, "UTF-8")}")
        if (statuses.isNotEmpty()) params.add("status=${URLEncoder.encode(statuses.joinToString(","), "UTF-8")}")
        val json = requestJson("GET", "/api/tasks?${params.joinToString("&")}")
        TasksPage(
            tasks = parseTasks(json.optJSONArray("tasks")),
            attentionCount = json.optInt("attentionCount", 0),
            nextCursor = json.optString("nextCursor", "").takeIf { it.isNotBlank() },
        )
    }

    open suspend fun fetchSummaries(
        channelId: String? = null,
        limit: Int = 20,
        cursor: String? = null,
    ): SummariesPage = withContext(ioDispatcher) {
        val params = mutableListOf("limit=${limit.coerceIn(1, 100)}")
        if (!channelId.isNullOrBlank()) params.add("channelId=${URLEncoder.encode(channelId, "UTF-8")}")
        if (!cursor.isNullOrBlank()) params.add("cursor=${URLEncoder.encode(cursor, "UTF-8")}")
        val json = requestJson("GET", "/api/summaries?${params.joinToString("&")}")
        SummariesPage(
            summaries = parseSummaries(json.optJSONArray("summaries")),
            nextCursor = json.optString("nextCursor", "").takeIf { it.isNotBlank() },
        )
    }

    open suspend fun fetchEngineInfo(): EngineInfo = withContext(ioDispatcher) {
        val json = requestJson("GET", "/api/settings/engine-info")
        val servers = mutableListOf<String>()
        val arr = json.optJSONArray("mcpServers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val name = arr.optString(i, "").ifBlank { arr.optJSONObject(i)?.optString("name", "") ?: "" }
                if (name.isNotBlank()) servers.add(name)
            }
        }
        EngineInfo(
            skillsCount = json.optInt("skillsCount", 0),
            mcpServers = servers,
        )
    }

    open suspend fun createChannel(name: String, description: String): Pair<ServerChannelDto, ServerMessageDto?> =
        withContext(ioDispatcher) {
            val res = requestJson(
                "POST",
                "/api/channels",
                JSONObject().put("name", name).put("description", description),
            )
            val ch = parseChannel(res.getJSONObject("channel"))
            val welcome = res.optJSONObject("welcome")?.let { parseMessage(it) }
            ch to welcome
        }

    open suspend fun sendMessage(
        channelId: String,
        text: String,
        segments: List<MessageSegmentDto> = emptyList(),
        quoteMessageId: Long? = null,
        clientMessageId: String? = null,
    ): ServerMessageDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(channelId, "UTF-8")
        val payload = JSONObject()
            .put("text", text)
            .put("mode", "followup")
        if (!clientMessageId.isNullOrBlank()) {
            payload.put("clientMessageId", clientMessageId)
        }
        if (segments.isNotEmpty()) {
            val arr = JSONArray()
            segments.forEach { arr.put(it.toJson()) }
            payload.put("segments", arr)
        }
        if (quoteMessageId != null && quoteMessageId > 0L) {
            payload.put("quoteMessageId", quoteMessageId)
            payload.put("replyToMessageId", quoteMessageId)
        }
        val res = requestJson(
            "POST",
            "/api/channels/$encoded/messages",
            payload,
        )
        parseMessage(res.getJSONObject("userMessage"))
    }

    open suspend fun searchMessages(
        query: String,
        channelId: String? = null,
        limit: Int = 30,
    ): List<ServerMessageSearchMatchDto> = withContext(ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val params = mutableListOf(
            "q=${URLEncoder.encode(trimmed, "UTF-8")}",
            "limit=${limit.coerceIn(1, 50)}",
        )
        if (!channelId.isNullOrBlank()) {
            params.add("channelId=${URLEncoder.encode(channelId, "UTF-8")}")
        }
        val res = requestJson("GET", "/api/messages/search?${params.joinToString("&")}")
        parseSearchMatches(res.optJSONArray("matches"))
    }

    open suspend fun fetchChannelMessagesPage(
        channelId: String,
        beforeId: Long? = null,
        limit: Int = 50,
    ): ChannelMessagesPage = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(channelId, "UTF-8")
        val params = mutableListOf("limit=${limit.coerceIn(1, 100)}")
        if (beforeId != null && beforeId > 0L) {
            params.add("beforeId=$beforeId")
        }
        val res = requestJson("GET", "/api/channels/$encoded/messages?${params.joinToString("&")}")
        ChannelMessagesPage(
            messages = parseMessages(res.optJSONArray("messages")),
            hasMore = res.optBoolean("hasMore", false),
        )
    }

    open suspend fun fetchChannelMessages(
        channelId: String,
        beforeId: Long? = null,
        limit: Int = 50,
    ): List<ServerMessageDto> = fetchChannelMessagesPage(channelId, beforeId, limit).messages

    open suspend fun fetchAmbientStatus(): ServerAmbientStatusDto = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/ambient/status")
        parseAmbientStatus(res)
    }

    open suspend fun setAmbientMode(mode: String, localModelReady: Boolean? = null): ServerAmbientStatusDto =
        withContext(ioDispatcher) {
            val body = JSONObject().put("mode", mode)
            if (localModelReady != null) body.put("localModelReady", localModelReady)
            val res = requestJson("POST", "/api/ambient/mode", body)
            parseAmbientStatus(res)
        }

    open suspend fun setConsent(key: String, version: Int, granted: Boolean): Boolean = withContext(ioDispatcher) {
        val res = requestJson(
            "POST",
            "/api/consents",
            JSONObject()
                .put("key", key)
                .put("version", version)
                .put("granted", granted),
        )
        res.optBoolean("ok", true)
    }

    open suspend fun testQwenConnection(
        apiKey: String,
        region: String,
        workspaceId: String,
        model: String,
    ): QwenTestResult = withContext(ioDispatcher) {
        try {
            val res = requestJson(
                "POST",
                "/api/models/qwen/test",
                JSONObject()
                    .put("apiKey", apiKey)
                    .put("region", region)
                    .put("workspaceId", workspaceId)
                    .put("model", model),
            )
            QwenTestResult(
                ok = res.optBoolean("ok", true),
                code = res.optString("code", "").ifBlank { null },
                error = res.optString("error", "").ifBlank { null },
                model = res.optString("model", "").ifBlank { null },
                region = res.optString("region", "").ifBlank { null },
                sessionId = res.optString("sessionId", "").ifBlank { null },
            )
        } catch (e: WalnutApiException) {
            QwenTestResult(ok = false, code = e.code, error = e.errorMessage)
        } catch (t: Throwable) {
            QwenTestResult(ok = false, code = "ENGINE_UNAVAILABLE", error = t.message ?: "无法连接引擎")
        }
    }

    open suspend fun testDoubaoConnection(
        apiKey: String,
        model: String,
    ): QwenTestResult = withContext(ioDispatcher) {
        try {
            val res = requestJson(
                "POST",
                "/api/models/doubao/test",
                JSONObject()
                    .put("apiKey", apiKey)
                    .put("model", model),
            )
            QwenTestResult(
                ok = res.optBoolean("ok", true),
                code = res.optString("code", "").ifBlank { null },
                error = res.optString("error", "").ifBlank { null },
                model = res.optString("model", "").ifBlank { null },
                sessionId = res.optString("sessionId", "").ifBlank { null },
            )
        } catch (e: WalnutApiException) {
            QwenTestResult(ok = false, code = e.code, error = e.errorMessage)
        } catch (t: Throwable) {
            QwenTestResult(ok = false, code = "ENGINE_UNAVAILABLE", error = t.message ?: "无法连接引擎")
        }
    }

    open suspend fun fetchUsage(): AppLinkUsage = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/usage")
        parseUsage(res.optJSONObject("usage") ?: res)
    }

    open suspend fun getPhoneState(taskId: String): PhoneLiveStateDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson("GET", "/api/tasks/$encoded/phone/state")
        val stateObj = res.optJSONObject("state") ?: res
        parsePhoneLiveState(stateObj)
    }

    open suspend fun getPhoneFrame(taskId: String): PhoneFrameResult? = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val conn = (URL("$normalizedBaseUrl/api/tasks/$encoded/phone/frame").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 5000
            setRequestProperty("Accept", "image/jpeg, image/*")
            applyAuthHeader()
        }
        try {
            val code = conn.responseCode
            if (code == 404 || code !in 200..299) {
                return@withContext null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return@withContext null
            val seq = conn.getHeaderField("X-Frame-Seq")?.toLongOrNull() ?: 0L
            val contentType = conn.contentType ?: "image/jpeg"
            PhoneFrameResult(bytes = bytes, frameSeq = seq, contentType = contentType)
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    open suspend fun stopPhone(taskId: String, reason: String = "user_stop"): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val body = JSONObject().put("reason", reason)
        val res = requestJson("POST", "/api/tasks/$encoded/phone/stop", body)
        res.optBoolean("ok", true)
    }

    open suspend fun createTask(channelId: String, title: String, originMessage: String): ServerTaskDto =
        withContext(ioDispatcher) {
            val res = requestJson(
                "POST",
                "/api/tasks",
                JSONObject()
                    .put("channelId", channelId)
                    .put("title", title)
                    .put("originMessage", originMessage),
            )
            parseTask(res.getJSONObject("task"))
        }

    open suspend fun replyToTask(taskId: String, text: String): ServerTaskDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson(
            "POST",
            "/api/tasks/$encoded/reply",
            JSONObject().put("text", text),
        )
        parseTask(res.getJSONObject("task"))
    }

    open suspend fun stopTask(taskId: String): ServerTaskDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson("POST", "/api/tasks/$encoded/stop", JSONObject())
        parseTask(res.getJSONObject("task"))
    }

    open suspend fun resumeTask(taskId: String): ServerTaskDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson("POST", "/api/tasks/$encoded/resume", JSONObject())
        parseTask(res.getJSONObject("task"))
    }

    open suspend fun fetchSchedules(): List<ServerScheduleDto> = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/schedules?limit=100")
        parseSchedules(res.optJSONArray("schedules"))
    }

    open suspend fun pauseSchedule(scheduleId: String): ServerScheduleDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(scheduleId, "UTF-8")
        val res = requestJson("POST", "/api/schedules/$encoded/pause", JSONObject())
        parseSchedule(res.getJSONObject("schedule"))
    }

    open suspend fun resumeSchedule(scheduleId: String): ServerScheduleDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(scheduleId, "UTF-8")
        val res = requestJson("POST", "/api/schedules/$encoded/resume", JSONObject())
        parseSchedule(res.getJSONObject("schedule"))
    }

    open suspend fun runSchedule(scheduleId: String): ServerScheduleDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(scheduleId, "UTF-8")
        val res = requestJson("POST", "/api/schedules/$encoded/run", JSONObject())
        parseSchedule(res.getJSONObject("schedule"))
    }

    open suspend fun deleteSchedule(scheduleId: String): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(scheduleId, "UTF-8")
        val res = requestJson("DELETE", "/api/schedules/$encoded")
        res.optBoolean("deleted", true)
    }

    open suspend fun createSummary(channelId: String, title: String, content: String, pinned: Boolean): ServerSummaryDto =
        withContext(ioDispatcher) {
            val res = requestJson(
                "POST",
                "/api/summaries",
                JSONObject()
                    .put("channelId", channelId)
                    .put("title", title)
                    .put("content", content)
                    .put("pinned", pinned),
            )
            parseSummary(res.getJSONObject("summary"))
        }

    open suspend fun updateSummary(
        id: String,
        title: String? = null,
        content: String? = null,
        pinned: Boolean? = null,
    ): ServerSummaryDto = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val payload = JSONObject()
        if (title != null) payload.put("title", title)
        if (content != null) payload.put("content", content)
        if (pinned != null) payload.put("pinned", pinned)
        val res = requestJson("PATCH", "/api/summaries/$encoded", payload)
        parseSummary(res.getJSONObject("summary"))
    }

    open suspend fun deleteSummary(id: String): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val res = requestJson("DELETE", "/api/summaries/$encoded")
        res.optBoolean("deleted", false)
    }

    open suspend fun fetchApprovals(): List<ServerApprovalDto> = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/approvals")
        parseApprovals(res.optJSONArray("approvals"))
    }

    open suspend fun respondApproval(
        approvalId: String,
        approved: Boolean,
        note: String = "",
    ): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(approvalId, "UTF-8")
        val body = JSONObject().put("approved", approved)
        if (note.isNotBlank()) body.put("note", note)
        val res = requestJson("POST", "/api/approvals/$encoded/respond", body)
        res.optBoolean("ok", true)
    }

    open suspend fun fetchPendingConnects(): List<ServerConnectCardDto> = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/connect/pending")
        parseConnectCards(res.optJSONArray("connects"))
    }

    open suspend fun stopChannelReply(channelId: String): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(channelId, "UTF-8")
        val res = requestJson("POST", "/api/channels/$encoded/stop", JSONObject())
        res.optBoolean("stopped", false)
    }

    open suspend fun respondConnect(
        connectId: String,
        action: String,
        value: String = "",
    ): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(connectId, "UTF-8")
        val body = JSONObject().put("action", action)
        if (value.isNotBlank()) body.put("value", value)
        val res = requestJson("POST", "/api/connect/$encoded/respond", body)
        res.optBoolean("ok", true)
    }

    open suspend fun fetchMemories(): List<ServerMemoryDto> = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/memories")
        parseMemories(res.optJSONArray("memories"))
    }

    open suspend fun addMemory(content: String, category: String = "fact"): ServerMemoryDto? =
        withContext(ioDispatcher) {
            val payload = JSONObject()
                .put("content", content)
                .put("category", category)
            val res = requestJson("POST", "/api/memories", payload)
            res.optJSONObject("memory")?.let { parseMemory(it) }
        }

    open suspend fun deleteMemory(id: String): Boolean = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val res = requestJson("DELETE", "/api/memories/$encoded")
        res.optBoolean("removed", false)
    }

    open suspend fun fetchRsiStatus(): ServerRsiStatusDto = withContext(ioDispatcher) {
        val res = requestJson("GET", "/api/rsi/status")
        parseRsiStatus(res)
    }

    open suspend fun triggerRsiDream(): ServerRsiDreamResultDto = withContext(ioDispatcher) {
        val res = requestJson("POST", "/api/rsi/dream", JSONObject())
        parseRsiDreamResult(res)
    }

    /**
     * 持续监听 walnut-runtime 的 SSE 事件流（断线自动重连）。
     */
    open suspend fun listenEvents(
        onConnected: () -> Unit,
        onDisconnected: () -> Unit,
        onEvent: (eventType: String, payload: JSONObject) -> Unit,
    ) = withContext(ioDispatcher) {
        while (currentCoroutineContext().isActive) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$normalizedBaseUrl/api/events").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 0 // long-lived SSE stream
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    applyAuthHeader()
                }
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("SSE HTTP ${conn.responseCode}")
                }
                onConnected()
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    var eventName = "message"
                    val dataLines = StringBuilder()
                    while (currentCoroutineContext().isActive) {
                        val line = reader.readLine() ?: break
                        when {
                            line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                if (dataLines.isNotEmpty()) dataLines.append('\n')
                                dataLines.append(line.removePrefix("data:").trim())
                            }
                            line.isEmpty() -> {
                                if (dataLines.isNotEmpty()) {
                                    val raw = dataLines.toString()
                                    dataLines.setLength(0)
                                    val json = runCatching { JSONObject(raw) }.getOrNull()
                                    if (json != null) {
                                        onEvent(eventName, json)
                                    }
                                    eventName = "message"
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                onDisconnected()
            } finally {
                runCatching { conn?.disconnect() }
            }
            delay(2500)
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:8787"

        private fun optNullableString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return obj.optString(key, "").trim().ifEmpty { null }
        }

        private fun optNullablePositiveLong(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.optLong(key, -1L)
            return if (v > 0L) v else null
        }

        fun parseChannel(obj: JSONObject): ServerChannelDto = ServerChannelDto(
            id = obj.getString("id"),
            name = obj.getString("name"),
            description = obj.optString("description", ""),
            isRoot = obj.isNull("parentId") || obj.optString("id") == "everything",
        )

        fun parseStringList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "")
                    if (v.isNotEmpty()) add(v)
                }
            }
        }

        fun parseChannels(arr: JSONArray?): List<ServerChannelDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseChannel(arr.getJSONObject(it)) }
        }

        fun parseSegments(arr: JSONArray?): List<MessageSegmentDto> {
            if (arr == null) return emptyList()
            val out = ArrayList<MessageSegmentDto>(arr.length())
            for (i in 0 until arr.length()) {
                val seg = arr.optJSONObject(i) ?: continue
                when (seg.optString("type", "").trim().lowercase(Locale.ROOT)) {
                    "text" -> {
                        val text = seg.optString("text", "")
                        if (text.isNotEmpty()) out.add(MessageSegmentDto.Text(text))
                    }
                    "image" -> {
                        out.add(
                            MessageSegmentDto.Image(
                                id = seg.optString("id", "img-$i"),
                                uri = seg.optString("uri", ""),
                                mimeType = seg.optString("mimeType", "image/jpeg").ifBlank { "image/jpeg" },
                                label = seg.optString("label", ""),
                                width = seg.optInt("width", 0),
                                height = seg.optInt("height", 0),
                                dataBase64 = optNullableString(seg, "dataBase64"),
                                attachmentId = optNullableString(seg, "attachmentId"),
                                storedPath = optNullableString(seg, "storedPath"),
                            ),
                        )
                    }
                    "file" -> {
                        out.add(
                            MessageSegmentDto.File(
                                id = seg.optString("id", "file-$i"),
                                uri = seg.optString("uri", ""),
                                name = seg.optString("name", ""),
                                mimeType = seg.optString("mimeType", "application/octet-stream")
                                    .ifBlank { "application/octet-stream" },
                                sizeBytes = seg.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                                dataBase64 = optNullableString(seg, "dataBase64"),
                                attachmentId = optNullableString(seg, "attachmentId"),
                                storedPath = optNullableString(seg, "storedPath"),
                            ),
                        )
                    }
                }
            }
            return out
        }

        fun parseMessageMeta(raw: Any?): ServerMessageMetaDto {
            val obj = when (raw) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            } ?: return ServerMessageMetaDto()

            val artifacts = mutableListOf<String>()
            val artArr = obj.optJSONArray("artifacts")
            if (artArr != null) {
                for (i in 0 until artArr.length()) {
                    val v = artArr.optString(i, "").trim()
                    if (v.isNotEmpty()) artifacts.add(v)
                }
            }

            return ServerMessageMetaDto(
                cardType = optNullableString(obj, "cardType"),
                taskId = optNullableString(obj, "taskId"),
                replyToMessageId = optNullablePositiveLong(obj, "replyToMessageId"),
                fromTaskId = optNullableString(obj, "fromTaskId"),
                dispatchedTaskId = optNullableString(obj, "dispatchedTaskId"),
                dispatchedTaskTitle = optNullableString(obj, "dispatchedTaskTitle"),
                taskTitle = optNullableString(obj, "taskTitle"),
                taskState = optNullableString(obj, "taskState"),
                delivery = optNullableString(obj, "delivery"),
                errorCode = optNullableString(obj, "errorCode"),
                errorDetail = optNullableString(obj, "errorDetail"),
                retryable = if (obj.has("retryable") && !obj.isNull("retryable")) obj.optBoolean("retryable") else null,
                actionHint = optNullableString(obj, "actionHint"),
                agentId = optNullableString(obj, "agentId"),
                agentKind = optNullableString(obj, "agentKind"),
                source = optNullableString(obj, "source"),
                cueId = optNullableString(obj, "cueId"),
                headline = optNullableString(obj, "headline"),
                segments = parseSegments(obj.optJSONArray("segments")),
                artifacts = artifacts,
            )
        }

        fun parseMessage(obj: JSONObject): ServerMessageDto {
            val metaRaw = if (obj.has("meta") && !obj.isNull("meta")) obj.opt("meta") else null
            return ServerMessageDto(
                id = obj.getLong("id"),
                channelId = obj.getString("channelId"),
                role = obj.getString("role"),
                content = obj.optString("content", ""),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                meta = parseMessageMeta(metaRaw),
                raw = obj,
            )
        }

        fun parseMessages(arr: JSONArray?): List<ServerMessageDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseMessage(arr.getJSONObject(it)) }
        }

        fun parseSearchMatch(obj: JSONObject): ServerMessageSearchMatchDto = ServerMessageSearchMatchDto(
            id = obj.getLong("id"),
            channelId = obj.getString("channelId"),
            channelName = obj.optString("channelName", ""),
            role = obj.optString("role", "assistant"),
            content = obj.optString("content", ""),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
        )

        fun parseSearchMatches(arr: JSONArray?): List<ServerMessageSearchMatchDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { parseSearchMatch(it) }
            }
        }

        fun parsePhoneLiveState(obj: JSONObject): PhoneLiveStateDto {
            val steps = mutableListOf<PhoneStepDto>()
            val stepsArr = obj.optJSONArray("steps")
            if (stepsArr != null) {
                for (i in 0 until stepsArr.length()) {
                    val s = stepsArr.optJSONObject(i) ?: continue
                    steps.add(
                        PhoneStepDto(
                            id = s.optString("id", "step-$i"),
                            tool = s.optString("tool", ""),
                            summary = s.optString("summary", ""),
                            status = s.optString("status", "done"),
                            timestamp = s.optLong("timestamp", 0L),
                        ),
                    )
                }
            }

            val promptObj = if (!obj.isNull("pendingPrompt")) obj.optJSONObject("pendingPrompt") else null
            val pendingPrompt = promptObj?.let { p ->
                PhonePendingPromptDto(
                    promptId = p.optString("promptId", p.optString("id", "")),
                    action = p.optString("action", ""),
                    target = p.optString("target", ""),
                    appName = p.optString("appName", ""),
                    packageName = p.optString("packageName", ""),
                    reason = p.optString("reason", ""),
                    createdAt = p.optLong("createdAt", 0L),
                )
            }

            return PhoneLiveStateDto(
                taskId = obj.optString("taskId", ""),
                cardType = obj.optString("cardType", "phone_live").ifBlank { "phone_live" },
                status = obj.optString("status", "idle").ifBlank { "idle" },
                screenMode = obj.optString("screenMode", "main").ifBlank { "main" },
                appName = obj.optString("appName", ""),
                packageName = obj.optString("packageName", ""),
                currentAction = obj.optString("currentAction", ""),
                steps = steps,
                frameSeq = obj.optLong("frameSeq", 0L),
                pendingPrompt = pendingPrompt,
                handoffReason = optNullableString(obj, "handoffReason"),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
            )
        }

        fun parseTask(obj: JSONObject): ServerTaskDto {
            val qObj = obj.optJSONObject("question")
            val opts = mutableListOf<String>()
            val optsArr = qObj?.optJSONArray("options")
            if (optsArr != null) {
                for (i in 0 until optsArr.length()) opts.add(optsArr.optString(i))
            }
            val checklist = mutableListOf<TaskChecklistItemDto>()
            val checklistArr = obj.optJSONArray("checklist") ?: obj.optJSONArray("todos")
            if (checklistArr != null) {
                for (i in 0 until checklistArr.length()) {
                    val item = checklistArr.optJSONObject(i) ?: continue
                    val content = item.optString("content", "").trim()
                    if (content.isNotEmpty()) {
                        checklist.add(
                            TaskChecklistItemDto(
                                content = content,
                                status = item.optString("status", "pending").ifBlank { "pending" },
                            ),
                        )
                    }
                }
            }
            val defaultOption = qObj?.let { optNullableString(it, "defaultOption") }
                ?: optNullableString(obj, "defaultOption")
            return ServerTaskDto(
                id = obj.getString("id"),
                channelId = obj.getString("channelId"),
                title = obj.getString("title"),
                brief = obj.optString("brief", ""),
                originMessage = obj.optString("originMessage", ""),
                status = obj.optString("status", "working"),
                latestReport = obj.optString("latestReport", ""),
                questionText = qObj?.optString("text")?.takeIf { it.isNotBlank() },
                questionOptions = opts,
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                cardType = optNullableString(obj, "cardType"),
                checklist = checklist,
                defaultOption = defaultOption,
            )
        }

        fun parseTasks(arr: JSONArray?): List<ServerTaskDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseTask(arr.getJSONObject(it)) }
        }

        fun parseSchedule(obj: JSONObject): ServerScheduleDto {
            val weekdaysArr = obj.optJSONArray("weekdays")
            val weekdays = if (weekdaysArr != null) {
                (0 until weekdaysArr.length()).mapNotNull { i ->
                    weekdaysArr.optInt(i, -1).takeIf { it in 1..7 }
                }
            } else {
                emptyList()
            }
            val lastDeliveryObj = obj.optJSONObject("lastDelivery")
            return ServerScheduleDto(
                id = obj.optString("id", ""),
                kind = obj.optString("kind", ""),
                title = obj.optString("title", ""),
                prompt = obj.optString("prompt", ""),
                status = obj.optString("status", "active").ifBlank { "active" },
                scheduledAt = obj.optString("scheduledAt", ""),
                time = optNullableString(obj, "time"),
                timeZone = optNullableString(obj, "timeZone"),
                weekdays = weekdays,
                everySeconds = if (obj.has("everySeconds") && !obj.isNull("everySeconds")) obj.optInt("everySeconds") else null,
                expression = optNullableString(obj, "expression"),
                rrule = optNullableString(obj, "rrule"),
                channelId = obj.optString("channelId", "everything").ifBlank { "everything" },
                channelName = obj.optString("channelName", ""),
                lastDeliveredAt = lastDeliveryObj?.let { optNullableString(it, "deliveredAt") },
                executionActive = obj.optBoolean("executionActive", false),
            )
        }

        fun parseSchedules(arr: JSONArray?): List<ServerScheduleDto> {
            if (arr == null) return emptyList()
            val out = ArrayList<ServerScheduleDto>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = parseSchedule(item)
                if (parsed.id.isNotBlank()) out.add(parsed)
            }
            return out
        }

        fun parseSummary(obj: JSONObject): ServerSummaryDto = ServerSummaryDto(
            id = obj.getString("id"),
            channelId = obj.optString("channelId", "everything").ifBlank { "everything" },
            title = obj.optString("title", ""),
            content = obj.optString("content", ""),
            pinned = obj.optBoolean("pinned", false),
            updatedBy = obj.optString("updatedBy", "agent"),
            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
        )

        fun parseSummaries(arr: JSONArray?): List<ServerSummaryDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseSummary(arr.getJSONObject(it)) }
        }

        fun parseApproval(obj: JSONObject): ServerApprovalDto = ServerApprovalDto(
            id = obj.optString("id", ""),
            sessionId = obj.optString("sessionId", ""),
            taskId = optNullableString(obj, "taskId"),
            channelId = optNullableString(obj, "channelId"),
            title = obj.optString("title", ""),
            description = obj.optString("description", ""),
            toolName = obj.optString("toolName", ""),
            reason = obj.optString("reason", ""),
            argsPreview = obj.optString("argsPreview", ""),
            status = obj.optString("status", "pending").ifBlank { "pending" },
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
        )

        fun parseApprovals(arr: JSONArray?): List<ServerApprovalDto> {
            if (arr == null) return emptyList()
            val out = ArrayList<ServerApprovalDto>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = parseApproval(item)
                if (parsed.id.isNotBlank()) out.add(parsed)
            }
            return out
        }

        fun parseConnectCard(obj: JSONObject): ServerConnectCardDto {
            val accountObj = obj.optJSONObject("account")
            val label = accountObj?.let { optNullableString(it, "label") }
                ?: optNullableString(obj, "accountLabel")
            return ServerConnectCardDto(
                id = obj.optString("id", ""),
                kind = obj.optString("kind", "").ifBlank { "oauth" },
                taskId = optNullableString(obj, "taskId"),
                channelId = optNullableString(obj, "channelId"),
                appId = obj.optString("appId", ""),
                appName = obj.optString("appName", ""),
                title = obj.optString("title", ""),
                purpose = obj.optString("purpose", ""),
                instruction = obj.optString("instruction", ""),
                actionLabel = obj.optString("actionLabel", ""),
                url = optNullableString(obj, "url"),
                code = optNullableString(obj, "code"),
                status = obj.optString("status", "pending").ifBlank { "pending" },
                accountLabel = label,
                reason = obj.optString("reason", ""),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                expiresAt = obj.optLong("expiresAt", 0L),
            )
        }

        fun parseConnectCards(arr: JSONArray?): List<ServerConnectCardDto> {
            if (arr == null) return emptyList()
            val out = ArrayList<ServerConnectCardDto>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = parseConnectCard(item)
                if (parsed.id.isNotBlank()) out.add(parsed)
            }
            return out
        }

        fun parseAmbientStatus(obj: JSONObject): ServerAmbientStatusDto {
            val statusObj = obj.optJSONObject("status") ?: obj
            val rawMode = statusObj.optString("mode", "").trim().ifEmpty { null }
            val bucketCount = if (statusObj.has("bucketCount") && !statusObj.isNull("bucketCount")) {
                statusObj.optInt("bucketCount", 0).coerceAtLeast(0)
            } else {
                null
            }
            return ServerAmbientStatusDto(
                mode = rawMode,
                bucketCount = bucketCount,
                socialSessionId = statusObj.optString("socialSessionId", "").ifBlank { null },
                qwenConnection = statusObj.optString("qwenConnection", "").ifBlank { null },
                degradedReason = statusObj.optString("degradedReason", "").ifBlank { null },
                consentGranted = if (statusObj.has("consentGranted") && !statusObj.isNull("consentGranted")) statusObj.optBoolean("consentGranted") else null,
                qwenConfigured = if (statusObj.has("qwenConfigured") && !statusObj.isNull("qwenConfigured")) statusObj.optBoolean("qwenConfigured") else null,
                audioSeconds = if (statusObj.has("audioSeconds") && !statusObj.isNull("audioSeconds")) statusObj.optDouble("audioSeconds", 0.0).takeIf { it.isFinite() } else null,
            )
        }

        fun parseUsage(obj: JSONObject): AppLinkUsage = AppLinkUsage(
            date = obj.optString("date", ""),
            tokensUsed = obj.optLong("tokensUsed", obj.optLong("tokens", 0L)).coerceAtLeast(0L),
            callsUsed = obj.optInt("callsUsed", obj.optInt("calls", 0)).coerceAtLeast(0),
            inputTokens = obj.optLong("inputTokens", 0L).coerceAtLeast(0L),
            outputTokens = obj.optLong("outputTokens", 0L).coerceAtLeast(0L),
            cacheReadTokens = obj.optLong("cacheReadTokens", 0L).coerceAtLeast(0L),
            cacheWriteTokens = obj.optLong("cacheWriteTokens", 0L).coerceAtLeast(0L),
            lastContextTokens = obj.optLong("lastContextTokens", 0L).coerceAtLeast(0L),
            contextWindow = obj.optLong("contextWindow", 0L).coerceAtLeast(0L),
        )

        fun parseMemory(obj: JSONObject): ServerMemoryDto = ServerMemoryDto(
            id = obj.optLong("id", 0L),
            content = obj.optString("content", ""),
            kind = obj.optString("kind", "fact").ifBlank { "fact" },
            source = obj.optString("source", "user").ifBlank { "user" },
            status = obj.optString("status", "active").ifBlank { "active" },
            createdAt = obj.optLong("createdAt", 0L),
            updatedAt = obj.optLong("updatedAt", 0L),
        )

        fun parseMemories(arr: JSONArray?): List<ServerMemoryDto> {
            if (arr == null) return emptyList()
            val out = ArrayList<ServerMemoryDto>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val parsed = parseMemory(item)
                if (parsed.content.isNotBlank()) out.add(parsed)
            }
            return out
        }

        fun parseRsiStatus(obj: JSONObject): ServerRsiStatusDto {
            val runs = mutableListOf<ServerRsiRunDto>()
            val runsArr = obj.optJSONArray("runs")
            if (runsArr != null) {
                for (i in 0 until runsArr.length()) {
                    val r = runsArr.optJSONObject(i) ?: continue
                    runs.add(
                        ServerRsiRunDto(
                            id = r.optLong("id", 0L),
                            trigger = r.optString("trigger", ""),
                            status = r.optString("status", ""),
                            phase = r.optString("phase", ""),
                            startedAt = r.optLong("startedAt", 0L),
                            finishedAt = optNullablePositiveLong(r, "finishedAt"),
                        ),
                    )
                }
            }
            val skillsArr = obj.optJSONArray("skills")
            return ServerRsiStatusDto(
                enabled = obj.optBoolean("enabled", false),
                lastDreamAt = optNullablePositiveLong(obj, "lastDreamAt"),
                pendingDrafts = obj.optInt("pendingDrafts", 0).coerceAtLeast(0),
                memoriesSummary = obj.optString("memories", ""),
                appNotesSummary = obj.optString("appNotes", ""),
                skillCount = skillsArr?.length() ?: 0,
                runs = runs,
            )
        }

        fun parseRsiDreamResult(obj: JSONObject): ServerRsiDreamResultDto {
            val resultObj = obj.optJSONObject("result") ?: obj
            return ServerRsiDreamResultDto(
                ok = obj.optBoolean("ok", true),
                started = resultObj.optBoolean("started", false),
                reason = optNullableString(resultObj, "reason"),
                runId = optNullablePositiveLong(resultObj, "runId"),
                status = optNullableString(resultObj, "status"),
            )
        }

        fun formatShortTime(ts: Long, strings: WalnutStrings = WalnutStrings.ZH_HANS): String {
            if (ts <= 0L) return strings.justNow
            val now = System.currentTimeMillis()
            val diff = now - ts
            if (diff in 0 until 60_000L) return strings.justNow
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            return fmt.format(Date(ts))
        }

        fun formatTimeDivider(ts: Long, strings: WalnutStrings = WalnutStrings.ZH_HANS): String {
            if (ts <= 0L) return strings.justNow
            val nowCal = Calendar.getInstance()
            val msgCal = Calendar.getInstance().apply { timeInMillis = ts }
            val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

            val sameYear = nowCal.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR)
            val nowDay = nowCal.get(Calendar.DAY_OF_YEAR)
            val msgDay = msgCal.get(Calendar.DAY_OF_YEAR)

            return when {
                sameYear && nowDay == msgDay -> strings.todayAt(hm)
                sameYear && nowDay - msgDay == 1 -> strings.yesterdayAt(hm)
                sameYear -> strings.monthDayAt(msgCal.get(Calendar.MONTH) + 1, msgCal.get(Calendar.DAY_OF_MONTH), hm)
                else -> strings.yearMonthDayAt(
                    msgCal.get(Calendar.YEAR),
                    msgCal.get(Calendar.MONTH) + 1,
                    msgCal.get(Calendar.DAY_OF_MONTH),
                    hm,
                )
            }
        }

        fun isDifferentDay(ts1: Long, ts2: Long): Boolean {
            val c1 = Calendar.getInstance().apply { timeInMillis = ts1 }
            val c2 = Calendar.getInstance().apply { timeInMillis = ts2 }
            return c1.get(Calendar.YEAR) != c2.get(Calendar.YEAR) ||
                c1.get(Calendar.DAY_OF_YEAR) != c2.get(Calendar.DAY_OF_YEAR)
        }

        fun extractLocalDate(ts: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate {
            val millis = if (ts > 0L) ts else System.currentTimeMillis()
            return Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        }
    }
}
