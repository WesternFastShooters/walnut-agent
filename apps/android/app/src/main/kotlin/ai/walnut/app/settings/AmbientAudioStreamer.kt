package ai.walnut.app.settings

import ai.walnut.app.runtime.WalnutRuntimeController
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Base64

/** PCM 16k 单声道 16bit 小端编码与 20-40ms 分帧工具（纯 JVM 可测）。 */
object PcmFrameCodec {
    fun floatToPcm16Le(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1f, 1f)
            val value = (clamped * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (value and 0xFF).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 按 20ms 一帧切分：16k 采样率时每帧 320 个采样点 = 640 字节。 */
    fun frameSizeBytes(sampleRate: Int, frameMs: Int = 20): Int {
        val sr = sampleRate.coerceAtLeast(8000)
        val samples = (sr * frameMs) / 1000
        return (samples * 2).coerceAtLeast(2)
    }

    fun chunkFrames(pcm: ByteArray, frameBytes: Int): List<ByteArray> {
        if (pcm.isEmpty()) return emptyList()
        val size = frameBytes.coerceAtLeast(2)
        val out = ArrayList<ByteArray>((pcm.size + size - 1) / size)
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + size, pcm.size)
            out.add(pcm.copyOfRange(offset, end))
            offset = end
        }
        return out
    }
}

/**
 * 极简本地 WebSocket 客户端：把门控放行的旁人 PCM 音频持续上行到机内引擎
 * `ws://127.0.0.1:8787/api/ambient/audio?sessionId=...`。
 * 只使用 Android 自带 Socket，不引入额外依赖。
 */
class AmbientAudioStreamer(
    private val tokenProvider: () -> String = { WalnutRuntimeController.apiToken() },
    private val statusUrlProvider: () -> String = { WalnutEventForwarder.resolveEngineEndpoint("/api/ambient/status") },
    private val hostProvider: () -> String = { "127.0.0.1" },
    private val portProvider: () -> Int = { 8787 },
) {
    private val lock = Any()
    private val writeLock = Any()
    private val random = SecureRandom()
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var connected = false
    @Volatile
    private var lastError: String = ""

    fun isConnected(): Boolean = connected && socket?.isClosed == false

    fun lastError(): String = lastError

    /** 确保连接到引擎；若未连接则先查询当前社交会话 ID 再握手。 */
    fun ensureConnected(): Boolean {
        synchronized(this) {
            if (isConnected()) return true
            closeQuietly()
            val sessionId = fetchCurrentSessionId()
            val path = if (sessionId.isNotBlank()) {
                "/api/ambient/audio?sessionId=${java.net.URLEncoder.encode(sessionId, "UTF-8")}"
            } else {
                "/api/ambient/audio"
            }
            return try {
                val host = hostProvider()
                val port = portProvider()
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 1500)
                s.soTimeout = 0
                val keyBytes = ByteArray(16).also { random.nextBytes(it) }
                val key = Base64.getEncoder().encodeToString(keyBytes)
                val token = tokenProvider().trim()
                val request = buildString {
                    append("GET $path HTTP/1.1\r\n")
                    append("Host: $host:$port\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: $key\r\n")
                    append("Sec-WebSocket-Version: 13\r\n")
                    if (token.isNotEmpty()) append("Authorization: Bearer $token\r\n")
                    append("\r\n")
                }
                s.getOutputStream().apply {
                    write(request.toByteArray(Charsets.UTF_8))
                    flush()
                }
                val input = BufferedInputStream(s.getInputStream())
                val header = readHttpHeader(input)
                val statusLine = header.lineSequence().firstOrNull().orEmpty()
                if (!statusLine.contains(" 101 ")) {
                    lastError = "WebSocket handshake failed: ${statusLine.take(80)}"
                    Log.w(TAG, "ambient audio ws handshake failed: ${statusLine.take(120)}")
                    runCatching { s.close() }
                    return false
                }
                socket = s
                connected = true
                lastError = ""
                Log.i(TAG, "ambient audio ws connected host=$host port=$port session=${sessionId.ifBlank { "-" }}")
                startReader(s, input)
                true
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                runCatching { Log.w(TAG, "ambient audio ws connect failed: ${t.message}") }
                closeQuietly()
                false
            }
        }
    }

    private fun readHttpHeader(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        var matched = 0
        val endPattern = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (true) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            if (b.toByte() == endPattern[matched]) {
                matched += 1
                if (matched == endPattern.size) break
            } else {
                matched = if (b.toByte() == endPattern[0]) 1 else 0
            }
            if (out.size() > 8192) break
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun fetchCurrentSessionId(): String {
        return runCatching {
            val conn = (URL(statusUrlProvider()).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1200
                readTimeout = 1500
                setRequestProperty("Accept", "application/json")
                val token = tokenProvider().trim()
                if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching ""
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(text)
                val statusObj = root.optJSONObject("status") ?: root
                statusObj.optString("socialSessionId", "").trim()
            } finally {
                conn.disconnect()
            }
        }.getOrDefault("")
    }

    private fun startReader(s: Socket, input: BufferedInputStream) {
        Thread({
            try {
                while (connected) {
                    val b0 = input.read()
                    if (b0 < 0) break
                    val b1 = input.read()
                    if (b1 < 0) break
                    val opcode = b0 and 0x0F
                    val masked = (b1 and 0x80) != 0
                    var len = b1 and 0x7F
                    if (len == 126) {
                        val hi = input.read()
                        val lo = input.read()
                        if (hi < 0 || lo < 0) break
                        len = (hi shl 8) or lo
                    } else if (len == 127) {
                        var big = 0L
                        repeat(8) {
                            val b = input.read()
                            if (b < 0) throw IllegalStateException("eof")
                            big = (big shl 8) or b.toLong()
                        }
                        if (big > 1024L * 1024L) break
                        len = big.toInt()
                    }
                    val mask = if (masked) {
                        val m = ByteArray(4)
                        var got = 0
                        while (got < 4) {
                            val n = input.read(m, got, 4 - got)
                            if (n < 0) throw IllegalStateException("eof")
                            got += n
                        }
                        m
                    } else null
                    val payload = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(payload, read, len - read)
                        if (n < 0) throw IllegalStateException("eof")
                        read += n
                    }
                    if (mask != null) {
                        for (i in 0 until len) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                    when (opcode) {
                        0x8 -> {
                            connected = false
                            break
                        }
                        0x9 -> sendFrame(0xA, payload)
                        else -> Unit
                    }
                }
            } catch (_: Throwable) {
                // 连接断开由下次 ensureConnected 重连
            } finally {
                val wasConnected = connected
                connected = false
                runCatching { s.close() }
                if (wasConnected) Log.i(TAG, "ambient audio ws closed")
            }
        }, "walnut-ambient-audio-reader").apply { isDaemon = true }.start()
    }

    /** 发送文本控制帧（audio.start / audio.pause / audio.stop / ping / speaker.marker）。 */
    fun sendControl(json: JSONObject): Boolean {
        if (!isConnected()) return false
        return sendFrame(0x1, json.toString().toByteArray(Charsets.UTF_8))
    }

    /** 在音频流中插入说话人变化标记；先于对应音频帧发出，让引擎知道接下来是谁在说。 */
    fun sendSpeakerMarker(speaker: String, label: String? = null): Boolean {
        if (!ensureConnected()) return false
        val msg = JSONObject()
            .put("type", "speaker.marker")
            .put("speaker", speaker)
        if (!label.isNullOrBlank()) msg.put("label", label)
        return sendControl(msg)
    }

    /** 把一段已确认是旁人的音频按 20ms 一帧、接近实时地持续上行。 */
    fun sendPcm(samples: FloatArray, sampleRate: Int, frameMs: Int = 20): Boolean {
        if (samples.isEmpty()) return false
        if (!ensureConnected()) return false
        val pcm = PcmFrameCodec.floatToPcm16Le(samples)
        val frames = PcmFrameCodec.chunkFrames(pcm, PcmFrameCodec.frameSizeBytes(sampleRate, frameMs))
        val startNs = System.nanoTime()
        frames.forEachIndexed { index, frame ->
            if (!isConnected()) return false
            val targetNs = startNs + index.toLong() * frameMs * 1_000_000L
            val waitMs = (targetNs - System.nanoTime()) / 1_000_000L
            if (waitMs > 1L) runCatching { Thread.sleep(waitMs) }
            if (!isConnected()) return false
            if (!sendFrame(0x2, frame)) return false
        }
        return true
    }

    /**
     * 立即把一段已确认是旁人的音频按 20ms 一帧连续上行，不做实时节流。
     * 用于流式门控的 pre-roll 补发和实时帧上行。
     */
    fun sendPcmNow(samples: FloatArray, sampleRate: Int, frameMs: Int = 20): Boolean {
        if (samples.isEmpty()) return false
        if (!ensureConnected()) return false
        val pcm = PcmFrameCodec.floatToPcm16Le(samples)
        val frames = PcmFrameCodec.chunkFrames(pcm, PcmFrameCodec.frameSizeBytes(sampleRate, frameMs))
        for (frame in frames) {
            if (!isConnected()) return false
            if (!sendFrame(0x2, frame)) return false
        }
        return true
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        synchronized(writeLock) {
            val s = socket ?: return false
            if (s.isClosed || !connected) return false
            return try {
                val out = s.getOutputStream()
                val len = payload.size
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                when {
                    len < 126 -> header.write(0x80 or len)
                    len < 65536 -> {
                        header.write(0x80 or 126)
                        header.write((len shr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        val longLen = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((longLen shr shift) and 0xFF).toInt())
                        }
                    }
                }
                val mask = ByteArray(4).also { random.nextBytes(it) }
                header.write(mask)
                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
                out.write(header.toByteArray())
                out.write(masked)
                out.flush()
                true
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                connected = false
                runCatching { s.close() }
                false
            }
        }
    }

    fun close() {
        val s = socket
        if (s != null && connected) {
            runCatching { sendFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())) }
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        connected = false
        socket?.let { runCatching { it.close() } }
        socket = null
    }

    companion object {
        private const val TAG = "AmbientAudioStreamer"

        /** 从引擎状态接口返回的 JSON 文本里取当前模式/会话（供测试与诊断）。 */
        fun parseStatusForTest(jsonText: String): Pair<String, String> {
            return runCatching {
                val root = JSONObject(jsonText)
                val status = root.optJSONObject("status") ?: root
                val mode = status.optString("mode", "")
                val sid = status.optString("socialSessionId", "")
                mode to sid
            }.getOrDefault("" to "")
        }

        fun parseHostPort(baseUrl: String, fallbackHost: String = "127.0.0.1", fallbackPort: Int = 8787): Pair<String, Int> {
            return runCatching {
                val uri = URI(baseUrl)
                val h = uri.host?.ifBlank { fallbackHost } ?: fallbackHost
                val p = if (uri.port > 0) uri.port else fallbackPort
                h to p
            }.getOrDefault(fallbackHost to fallbackPort)
        }
    }
}
