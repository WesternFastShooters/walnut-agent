package ai.pieto.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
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
        val label: String = "图片",
        val width: Int = 0,
        val height: Int = 0,
        val dataBase64: String? = null,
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
        }
    }

    data class File(
        val id: String,
        val uri: String,
        val name: String,
        val mimeType: String = "application/octet-stream",
        val sizeBytes: Long = 0L,
    ) : MessageSegmentDto() {
        override fun toJson(): JSONObject = JSONObject().apply {
            put("type", "file")
            if (id.isNotBlank()) put("id", id)
            if (uri.isNotBlank()) put("uri", uri)
            if (name.isNotBlank()) put("name", name)
            if (mimeType.isNotBlank()) put("mimeType", mimeType)
            if (sizeBytes >= 0L) put("sizeBytes", sizeBytes)
        }
    }
}

data class ServerMessageMetaDto(
    val cardType: String? = null,
    val taskId: String? = null,
    val replyToMessageId: Long? = null,
    val fromTaskId: String? = null,
    val taskTitle: String? = null,
    val delivery: String? = null,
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

data class BootstrapPayload(
    val mode: String,
    val provider: String,
    val model: String,
    val channels: List<ServerChannelDto>,
    val messages: List<ServerMessageDto>,
    val tasks: List<ServerTaskDto>,
    val summaries: List<ServerSummaryDto>,
    val approvals: List<ServerApprovalDto> = emptyList(),
)

class PietoApiClient(
    val baseUrl: String = "http://127.0.0.1:8787",
) {
    private fun requestJson(method: String, path: String, body: JSONObject? = null): JSONObject {
        val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 10000
            setRequestProperty("Accept", "application/json")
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
                throw IllegalStateException("HTTP $code: $text")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun fetchBootstrap(): BootstrapPayload = withContext(Dispatchers.IO) {
        val json = requestJson("GET", "/api/bootstrap")
        val runtime = json.optJSONObject("runtime") ?: JSONObject()
        val channels = parseChannels(json.optJSONArray("channels"))
        val messagesByChannel = json.optJSONObject("messagesByChannel") ?: JSONObject()
        val allMsgs = mutableListOf<ServerMessageDto>()
        for (ch in channels) {
            allMsgs.addAll(parseMessages(messagesByChannel.optJSONArray(ch.id)))
        }
        allMsgs.sortBy { it.id }

        BootstrapPayload(
            mode = runtime.optString("mode", "local-demo"),
            provider = runtime.optString("provider", ""),
            model = runtime.optString("model", ""),
            channels = channels,
            messages = allMsgs,
            tasks = parseTasks(json.optJSONArray("tasks")),
            summaries = parseSummaries(json.optJSONArray("summaries")),
            approvals = parseApprovals(json.optJSONArray("approvals")),
        )
    }

    suspend fun createChannel(name: String, description: String): Pair<ServerChannelDto, ServerMessageDto?> =
        withContext(Dispatchers.IO) {
            val res = requestJson(
                "POST",
                "/api/channels",
                JSONObject().put("name", name).put("description", description),
            )
            val ch = parseChannel(res.getJSONObject("channel"))
            val welcome = res.optJSONObject("welcome")?.let { parseMessage(it) }
            ch to welcome
        }

    suspend fun sendMessage(
        channelId: String,
        text: String,
        segments: List<MessageSegmentDto> = emptyList(),
        quoteMessageId: Long? = null,
    ): ServerMessageDto = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(channelId, "UTF-8")
        val payload = JSONObject()
            .put("text", text)
            .put("mode", "followup")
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

    suspend fun getPhoneState(taskId: String): PhoneLiveStateDto = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson("GET", "/api/tasks/$encoded/phone/state")
        val stateObj = res.optJSONObject("state") ?: res
        parsePhoneLiveState(stateObj)
    }

    suspend fun getPhoneFrame(taskId: String): PhoneFrameResult? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val conn = (URL("$baseUrl/api/tasks/$encoded/phone/frame").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 5000
            setRequestProperty("Accept", "image/jpeg, image/*")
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

    suspend fun confirmPhone(
        taskId: String,
        promptId: String?,
        allow: Boolean,
        waiveApp: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val body = JSONObject()
            .put("allow", allow)
            .put("waiveApp", waiveApp)
        if (!promptId.isNullOrBlank()) {
            body.put("promptId", promptId)
        }
        val res = requestJson("POST", "/api/tasks/$encoded/phone/confirm", body)
        res.optBoolean("ok", true)
    }

    suspend fun resumePhone(taskId: String, note: String = ""): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val body = JSONObject().put("note", note)
        val res = requestJson("POST", "/api/tasks/$encoded/phone/resume", body)
        res.optBoolean("ok", true)
    }

    suspend fun stopPhone(taskId: String, reason: String = "user_stop"): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val body = JSONObject().put("reason", reason)
        val res = requestJson("POST", "/api/tasks/$encoded/phone/stop", body)
        res.optBoolean("ok", true)
    }

    suspend fun createTask(channelId: String, title: String, originMessage: String): ServerTaskDto =
        withContext(Dispatchers.IO) {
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

    suspend fun replyToTask(taskId: String, text: String): ServerTaskDto = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson(
            "POST",
            "/api/tasks/$encoded/reply",
            JSONObject().put("text", text),
        )
        parseTask(res.getJSONObject("task"))
    }

    suspend fun stopTask(taskId: String): ServerTaskDto = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(taskId, "UTF-8")
        val res = requestJson("POST", "/api/tasks/$encoded/stop", JSONObject())
        parseTask(res.getJSONObject("task"))
    }

    suspend fun createSummary(channelId: String, title: String, content: String, pinned: Boolean): ServerSummaryDto =
        withContext(Dispatchers.IO) {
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

    suspend fun updateSummary(
        id: String,
        title: String? = null,
        content: String? = null,
        pinned: Boolean? = null,
    ): ServerSummaryDto = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val payload = JSONObject()
        if (title != null) payload.put("title", title)
        if (content != null) payload.put("content", content)
        if (pinned != null) payload.put("pinned", pinned)
        val res = requestJson("PATCH", "/api/summaries/$encoded", payload)
        parseSummary(res.getJSONObject("summary"))
    }

    suspend fun deleteSummary(id: String): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val res = requestJson("DELETE", "/api/summaries/$encoded")
        res.optBoolean("deleted", false)
    }

    suspend fun fetchApprovals(): List<ServerApprovalDto> = withContext(Dispatchers.IO) {
        val res = requestJson("GET", "/api/approvals")
        parseApprovals(res.optJSONArray("approvals"))
    }

    suspend fun respondApproval(
        approvalId: String,
        approved: Boolean,
        note: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(approvalId, "UTF-8")
        val body = JSONObject().put("approved", approved)
        if (note.isNotBlank()) body.put("note", note)
        val res = requestJson("POST", "/api/approvals/$encoded/respond", body)
        res.optBoolean("ok", true)
    }

    /**
     * 持续监听 pieto-runtime 的 SSE 事件流（断线自动重连）。
     */
    suspend fun listenEvents(
        onConnected: () -> Unit,
        onDisconnected: () -> Unit,
        onEvent: (eventType: String, payload: JSONObject) -> Unit,
    ) = withContext(Dispatchers.IO) {
        while (currentCoroutineContext().isActive) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$baseUrl/api/events").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 0 // long-lived SSE stream
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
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
                                label = seg.optString("label", "图片").ifBlank { "图片" },
                                width = seg.optInt("width", 0),
                                height = seg.optInt("height", 0),
                                dataBase64 = optNullableString(seg, "dataBase64"),
                            ),
                        )
                    }
                    "file" -> {
                        out.add(
                            MessageSegmentDto.File(
                                id = seg.optString("id", "file-$i"),
                                uri = seg.optString("uri", ""),
                                name = seg.optString("name", "文件").ifBlank { "文件" },
                                mimeType = seg.optString("mimeType", "application/octet-stream")
                                    .ifBlank { "application/octet-stream" },
                                sizeBytes = seg.optLong("sizeBytes", 0L).coerceAtLeast(0L),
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
                taskTitle = optNullableString(obj, "taskTitle"),
                delivery = optNullableString(obj, "delivery"),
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
            )
        }

        fun parseMessages(arr: JSONArray?): List<ServerMessageDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseMessage(arr.getJSONObject(it)) }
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
            )
        }

        fun parseTasks(arr: JSONArray?): List<ServerTaskDto> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { parseTask(arr.getJSONObject(it)) }
        }

        fun parseSummary(obj: JSONObject): ServerSummaryDto = ServerSummaryDto(
            id = obj.getString("id"),
            channelId = obj.optString("channelId", "everything").ifBlank { "everything" },
            title = obj.optString("title", "无标题摘要"),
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

        fun formatShortTime(ts: Long): String {
            if (ts <= 0L) return "刚刚"
            val now = System.currentTimeMillis()
            val diff = now - ts
            if (diff in 0 until 60_000L) return "刚刚"
            val fmt = SimpleDateFormat("HH:mm", Locale.CHINA)
            return fmt.format(Date(ts))
        }

        fun formatTimeDivider(ts: Long): String {
            if (ts <= 0L) return "刚刚"
            val nowCal = Calendar.getInstance()
            val msgCal = Calendar.getInstance().apply { timeInMillis = ts }
            val hm = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts))

            val sameYear = nowCal.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR)
            val nowDay = nowCal.get(Calendar.DAY_OF_YEAR)
            val msgDay = msgCal.get(Calendar.DAY_OF_YEAR)

            return when {
                sameYear && nowDay == msgDay -> "今天 $hm"
                sameYear && nowDay - msgDay == 1 -> "昨天 $hm"
                sameYear -> "${msgCal.get(Calendar.MONTH) + 1}月${msgCal.get(Calendar.DAY_OF_MONTH)}日 $hm"
                else -> "${msgCal.get(Calendar.YEAR)}年${msgCal.get(Calendar.MONTH) + 1}月${msgCal.get(Calendar.DAY_OF_MONTH)}日 $hm"
            }
        }

        fun isDifferentDay(ts1: Long, ts2: Long): Boolean {
            val c1 = Calendar.getInstance().apply { timeInMillis = ts1 }
            val c2 = Calendar.getInstance().apply { timeInMillis = ts2 }
            return c1.get(Calendar.YEAR) != c2.get(Calendar.YEAR) ||
                c1.get(Calendar.DAY_OF_YEAR) != c2.get(Calendar.DAY_OF_YEAR)
        }

        fun extractDayOfMonth(ts: Long): Int {
            val cal = Calendar.getInstance()
            cal.timeInMillis = if (ts > 0L) ts else System.currentTimeMillis()
            return cal.get(Calendar.DAY_OF_MONTH)
        }
    }
}
