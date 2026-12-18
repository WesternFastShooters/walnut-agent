package ai.pieto.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.concurrent.thread

class PietoApiClientContractTest {
    private data class RecordedRequest(
        val requestLine: String,
        val headers: Map<String, String>,
        val body: String = "",
    )

    private fun startHttpServer(
        statusLine: String = "HTTP/1.1 200 OK",
        contentType: String = "application/json; charset=utf-8",
        bodyBytes: ByteArray = "{}".toByteArray(Charsets.UTF_8),
        hangBeforeResponseMs: Long = 0L,
    ): Pair<ServerSocket, () -> RecordedRequest> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        var recorded = RecordedRequest("", emptyMap())
        val worker = thread(start = true) {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine().orEmpty()
                val headers = mutableMapOf<String, String>()
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim()
                        headers[k] = v
                        if (k == "content-length") {
                            contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                }
                var bodyText = ""
                if (contentLength > 0) {
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    bodyText = String(buf, 0, read)
                }
                recorded = RecordedRequest(reqLine, headers, bodyText)
                if (hangBeforeResponseMs > 0L) {
                    Thread.sleep(hangBeforeResponseMs)
                }
                val respHeaders = "$statusLine\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                runCatching {
                    socket.getOutputStream().apply {
                        write(respHeaders.toByteArray(Charsets.US_ASCII))
                        write(bodyBytes)
                        flush()
                    }
                }
            }
        }
        return server to {
            worker.join(3000)
            recorded
        }
    }

    @Test
    fun fetchAmbientStatusUsesClientBaseUrlAndAuthHeader() = runBlocking {
        val body = """{"status":{"mode":"tactical","bucketCount":7}}""".toByteArray(Charsets.UTF_8)
        val (server, getReq) = startHttpServer(bodyBytes = body)
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}/",
                tokenProvider = { "secret-tok" },
            )
            val status = client.fetchAmbientStatus()
            val req = getReq()
            assertTrue(req.requestLine.startsWith("GET /api/ambient/status "))
            assertEquals("Bearer secret-tok", req.headers["authorization"])
            assertEquals("tactical", status.mode)
            assertEquals(7, status.bucketCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun downloadAttachmentToFileReusesClientBaseUrlAndWritesBytes() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
        val (server, getReq) = startHttpServer(
            contentType = "application/octet-stream",
            bodyBytes = payload,
        )
        val tempDir = Files.createTempDirectory("pieto-att-test").toFile()
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "att-token" },
            )
            assertEquals(
                "http://127.0.0.1:${server.localPort}/api/attachments/sha256%3Aabc",
                client.attachmentUrl("sha256:abc"),
            )
            val target = File(tempDir, "sample.bin")
            val ok = client.downloadAttachmentToFile("sha256:abc", target)
            val req = getReq()

            assertTrue(ok)
            assertTrue(target.exists())
            assertArrayEquals(payload, target.readBytes())
            assertTrue(req.requestLine.startsWith("GET /api/attachments/sha256%3Aabc "))
            assertEquals("Bearer att-token", req.headers["authorization"])
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun downloadAttachmentToFileReturnsFalseOn404WithoutCreatingFile() {
        val (server, _) = startHttpServer(
            statusLine = "HTTP/1.1 404 Not Found",
            bodyBytes = """{"error":"Not found"}""".toByteArray(Charsets.UTF_8),
        )
        val tempDir = Files.createTempDirectory("pieto-att-404").toFile()
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "att-token" },
            )
            val target = File(tempDir, "missing.bin")
            val ok = client.downloadAttachmentToFile("missing", target)
            assertFalse(ok)
            assertFalse(target.exists())
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun sendMessageThrowsPietoApiExceptionOnHttp500() = runBlocking {
        val (server, _) = startHttpServer(
            statusLine = "HTTP/1.1 500 Internal Server Error",
            bodyBytes = """{"code":"INTERNAL_ERROR","error":"db write failed"}""".toByteArray(Charsets.UTF_8),
        )
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "tok" },
            )
            var thrown: PietoApiException? = null
            try {
                client.sendMessage("everything", "hello")
            } catch (e: PietoApiException) {
                thrown = e
            }
            assertEquals(500, thrown?.statusCode)
            assertEquals("INTERNAL_ERROR", thrown?.code)
            assertEquals("db write failed", thrown?.errorMessage)
        } finally {
            server.close()
        }
    }

    @Test
    fun sendMessageThrowsSocketTimeoutOnReadTimeout() = runBlocking {
        val (server, _) = startHttpServer(hangBeforeResponseMs = 600L)
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "tok" },
                connectTimeoutMs = 500,
                readTimeoutMs = 120,
            )
            var timedOut = false
            try {
                client.sendMessage("everything", "hello")
            } catch (_: SocketTimeoutException) {
                timedOut = true
            }
            assertTrue(timedOut)
        } finally {
            server.close()
        }
    }

    @Test
    fun sendMessageIncludesClientMessageIdInJsonBody() = runBlocking {
        val respJson = """
            {"userMessage":{"id":42,"channelId":"everything","role":"user","content":"hello","createdAt":1000}}
        """.trimIndent()
        val (server, awaitRecorded) = startHttpServer(
            statusLine = "HTTP/1.1 202 Accepted",
            bodyBytes = respJson.toByteArray(Charsets.UTF_8),
        )
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "tok" },
            )
            val dto = client.sendMessage(
                channelId = "everything",
                text = "hello",
                clientMessageId = "cm-contract-123",
            )
            val rec = awaitRecorded()
            assertEquals(42L, dto.id)
            assertTrue(rec.body.contains("\"clientMessageId\":\"cm-contract-123\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun fetchBootstrapParsesRunningChannelsArray() = runBlocking {
        val bootJson = """
            {
              "runtime":{"mode":"deepseek","configured":true,"provider":"deepseek-official","model":"deepseek-chat"},
              "channels":[{"id":"everything","name":"Everything","description":"","isRoot":true}],
              "messagesByChannel":{"everything":[]},
              "tasks":[],
              "summaries":[],
              "approvals":[],
              "runningChannels":["everything","work"]
            }
        """.trimIndent()
        val (server, awaitRecorded) = startHttpServer(
            bodyBytes = bootJson.toByteArray(Charsets.UTF_8),
        )
        try {
            val client = PietoApiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                tokenProvider = { "tok" },
            )
            val payload = client.fetchBootstrap()
            awaitRecorded()
            assertEquals(listOf("everything", "work"), payload.runningChannels)
        } finally {
            server.close()
        }
    }
}
