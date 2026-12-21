package ai.walnut.app.sandbox

import ai.walnut.app.phone.PhoneBridgeServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Verifies `/sandbox/status`, `/sandbox/prepare`, `/sandbox/workspace`, `/sandbox/exec`,
 * and `/sandbox/export` routes mounted on the existing authenticated `127.0.0.1` [PhoneBridgeServer].
 */
class WalnutSandboxBridgeTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: PhoneBridgeServer
    private lateinit var dirs: SandboxDirs
    private lateinit var state: SandboxState
    private val recordedCalls = mutableListOf<Map<String, Any?>>()

    @Before
    fun setUp() {
        dirs = SandboxDirs(
            root = File(tmp.root, "files/sandbox"),
            tmp = File(tmp.root, "cache/proot-tmp"),
            nativeDir = File(tmp.root, "lib"),
            gate = NioFdSys.gate,
            tree = SandboxTree(),
        )
        // Create fake rootfs /bin/sh so SandboxState reads Ready once Done is marked.
        File(dirs.rootfs, "bin").mkdirs()
        File(dirs.rootfs, "bin/sh").writeText("#!/bin/sh\n")
        state = SandboxState(dirs, File(tmp.root, "files/sandbox-settings.json")) { listOf("arm64-v8a") }
        state.markStep(InstallStep.Done, BundledRuntime.VERSION)

        val exportsDir = File(tmp.root, "downloads/Walnut").apply { mkdirs() }
        val sandbox = AndroidSandbox(
            dirs = dirs,
            currentStatus = { state.status.value },
            dnsServers = { listOf("1.1.1.1") },
            exporter = { gated, saveAs ->
                val outFile = File(exportsDir, saveAs)
                val bytes = gated.input().readBytes()
                outFile.writeBytes(bytes)
                SharedFile(
                    name = saveAs,
                    size = bytes.size.toLong(),
                    savedAs = "Download/Walnut/$saveAs",
                    uri = outFile.toURI().toString(),
                    sha256 = Sha256.ofFile(outFile),
                )
            },
            // Intercept ProcessBuilder in JVM test to execute `/bin/sh -c <cmd>` inside the real host `/work` dir.
            processStarter = { pb ->
                val rawCmd = pb.command()
                val shIdx = rawCmd.indexOf("/bin/sh")
                val shellCmd = if (shIdx >= 0) rawCmd.subList(shIdx, rawCmd.size) else listOf("/bin/sh", "-c", "echo ok")
                val netIdx = rawCmd.indexOf("--net")
                val netMode = if (netIdx >= 0 && netIdx + 1 < rawCmd.size) rawCmd[netIdx + 1] else "off"
                val wsBind = rawCmd.firstOrNull { it.endsWith(":/work") }?.removeSuffix(":/work")
                recordedCalls += mapOf(
                    "net" to netMode,
                    "wsBind" to wsBind,
                    "shellCmd" to shellCmd,
                    "workspace" to pb.environment()["WALNUT_WORKSPACE"],
                )
                ProcessBuilder(shellCmd)
                    .directory(wsBind?.let(::File) ?: tmp.root)
                    .start()
            },
        )

        val sandboxEnv = WalnutSandboxEnv(
            sandbox = sandbox,
            state = state,
            triggerPrepare = {},
        )
        server = PhoneBridgeServer(sandboxEnv)
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun request(method: String, path: String, body: JSONObject? = null, token: String? = server.token): Pair<Int, JSONObject> {
        val conn = (URL("${server.baseUrl}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 10_000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        if (body != null) {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        return code to JSONObject(text)
    }

    @Test
    fun requiresBearerAuthOnSandboxRoutes() {
        val (noAuthCode, noAuthBody) = request("GET", "/sandbox/status", token = null)
        assertEquals(401, noAuthCode)
        assertFalse(noAuthBody.getBoolean("ok"))

        val (wrongAuthCode, _) = request("GET", "/sandbox/status", token = "wrong-token")
        assertEquals(401, wrongAuthCode)
    }

    @Test
    fun statusWorkspaceExecAndExportWorkEndToEnd() {
        val (stCode, stJson) = request("GET", "/sandbox/status")
        assertEquals(200, stCode)
        assertTrue(stJson.getBoolean("ok"))
        assertEquals("android-mika-linux", stJson.getString("kind"))
        assertEquals("ready", stJson.getString("state"))
        assertTrue(stJson.getBoolean("ready"))
        assertEquals(BundledRuntime.ALPINE_VERSION, stJson.getString("alpineVersion"))

        val (wsCode, wsJson) = request("GET", "/sandbox/workspace?key=task_alpha")
        assertEquals(200, wsCode)
        assertTrue(wsJson.getBoolean("ok"))
        assertEquals("task_alpha", wsJson.getString("workspaceKey"))
        assertEquals("/work", wsJson.getString("sandboxPath"))
        val hostPath = File(wsJson.getString("hostPath"))
        assertTrue("Expected workspace /work dir to be created", hostPath.isDirectory)
        assertTrue(hostPath.absolutePath.endsWith("sandbox/workspaces/task_alpha/work"))

        val (execCode, execJson) = request(
            "POST",
            "/sandbox/exec",
            JSONObject()
                .put("workspaceKey", "task_alpha")
                .put("command", "echo hello-walnut > out.txt && echo ok-stdout && echo warn-stderr >&2"),
        )
        assertEquals(200, execCode)
        assertTrue(execJson.getBoolean("ok"))
        assertEquals(0, execJson.getInt("exitCode"))
        assertEquals("ok-stdout\n", execJson.getString("stdout"))
        assertEquals("warn-stderr\n", execJson.getString("stderr"))
        assertFalse("default network must be off", execJson.getBoolean("network"))
        assertEquals("off", recordedCalls.last()["net"])
        assertEquals("task_alpha", recordedCalls.last()["workspace"])

        val (expCode, expJson) = request(
            "POST",
            "/sandbox/export",
            JSONObject()
                .put("workspaceKey", "task_alpha")
                .put("relativePath", "out.txt")
                .put("name", "result.txt"),
        )
        assertEquals(200, expCode)
        assertTrue(expJson.getBoolean("ok"))
        assertEquals("Download/Walnut/result.txt", expJson.getString("savedAs"))
        assertEquals("hello-walnut\n", File(tmp.root, "downloads/Walnut/result.txt").readText())

        // Path traversal on export is rejected with 400
        val (badCode, badJson) = request(
            "POST",
            "/sandbox/export",
            JSONObject()
                .put("workspaceKey", "task_alpha")
                .put("relativePath", "../../etc/passwd"),
        )
        assertEquals(400, badCode)
        assertFalse(badJson.getBoolean("ok"))
        assertEquals("path_outside_workspace", badJson.getString("error"))
    }
}
