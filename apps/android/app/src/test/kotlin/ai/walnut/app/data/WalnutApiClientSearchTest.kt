package ai.walnut.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class WalnutApiClientSearchTest {
    private fun startOneShotHttpServer(responseBody: String): Pair<ServerSocket, () -> String> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        var requestLine = ""
        val worker = thread(start = true) {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                requestLine = reader.readLine().orEmpty()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val bytes = responseBody.toByteArray(Charsets.UTF_8)
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(headers.toByteArray(Charsets.US_ASCII))
                    write(bytes)
                    flush()
                }
            }
        }
        return server to {
            worker.join(2000)
            requestLine
        }
    }

    @Test
    fun searchMessagesSendsQueryAndParsesMatches() = runBlocking {
        val body = """
            {
              "matches": [
                {
                  "id": 42,
                  "channelId": "house",
                  "channelName": "买房看房",
                  "role": "user",
                  "content": "这套房子的首付和贷款方案对比",
                  "createdAt": 1734160000000
                },
                {
                  "id": 15,
                  "channelId": "everything",
                  "channelName": "Everything",
                  "role": "assistant",
                  "content": "已整理贷款利率对比表",
                  "createdAt": 1734150000000
                }
              ]
            }
        """.trimIndent()
        val (server, getRequestLine) = startOneShotHttpServer(body)
        try {
            val client = WalnutApiClient(baseUrl = "http://127.0.0.1:${server.localPort}")
            val hits = client.searchMessages(query = "贷款 对比", limit = 25)
            val reqLine = getRequestLine()

            assertTrue("Expected GET /api/messages/search, got: $reqLine", reqLine.startsWith("GET /api/messages/search?"))
            assertTrue("Expected q param, got: $reqLine", reqLine.contains("q="))
            assertTrue("Expected limit=25, got: $reqLine", reqLine.contains("limit=25"))
            assertEquals(2, hits.size)
            assertEquals(42L, hits[0].id)
            assertEquals("house", hits[0].channelId)
            assertEquals("买房看房", hits[0].channelName)
            assertEquals("user", hits[0].role)
            assertEquals("这套房子的首付和贷款方案对比", hits[0].content)
            assertEquals(15L, hits[1].id)

            // Blank query returns empty without hitting server
            val emptyHits = client.searchMessages(query = "   ")
            assertTrue(emptyHits.isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun fetchChannelMessagesSendsBeforeIdAndParsesMessages() = runBlocking {
        val body = """
            {
              "messages": [
                {
                  "id": 10,
                  "channelId": "house",
                  "role": "user",
                  "content": "历史消息10",
                  "createdAt": 1734100000000,
                  "meta": null
                }
              ]
            }
        """.trimIndent()
        val (server, getRequestLine) = startOneShotHttpServer(body)
        try {
            val client = WalnutApiClient(baseUrl = "http://127.0.0.1:${server.localPort}")
            val page = client.fetchChannelMessages(channelId = "house", beforeId = 50L, limit = 100)
            val reqLine = getRequestLine()

            assertTrue(
                "Expected GET /api/channels/house/messages?limit=100&beforeId=50, got: $reqLine",
                reqLine.startsWith("GET /api/channels/house/messages?limit=100&beforeId=50 "),
            )
            assertEquals(1, page.size)
            assertEquals(10L, page[0].id)
            assertEquals("历史消息10", page[0].content)
        } finally {
            server.close()
        }
    }
}
