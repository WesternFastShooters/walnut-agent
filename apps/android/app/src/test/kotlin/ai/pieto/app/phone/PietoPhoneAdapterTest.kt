package ai.pieto.app.phone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PietoPhoneAdapterTest {
    @Test
    fun canonicalToolNameMapsPrefixedAndRawDshGoNames() {
        val pairs = listOf(
            "phone_apps" to PhoneToolCatalog.APPS,
            "apps" to PhoneToolCatalog.APPS,
            "phone_open" to PhoneToolCatalog.OPEN,
            "phone_intent" to PhoneToolCatalog.INTENT,
            "phone_calendar_list" to PhoneToolCatalog.CALENDAR_LIST,
            "phone_notify" to PhoneToolCatalog.NOTIFY,
            "notify" to PhoneToolCatalog.NOTIFY,
            "phone_clipboard" to PhoneToolCatalog.CLIPBOARD,
            "clipboard" to PhoneToolCatalog.CLIPBOARD,
            "phone_screen" to PhoneToolCatalog.SCREEN,
            "phone_collect" to PhoneToolCatalog.COLLECT,
            "collect" to PhoneToolCatalog.COLLECT,
            "phone_tap" to PhoneToolCatalog.TAP,
            "phone_type" to PhoneToolCatalog.TYPE,
            "phone_scroll" to PhoneToolCatalog.SCROLL,
            "phone_key" to PhoneToolCatalog.KEY,
            "phone_tap_xy" to PhoneToolCatalog.TAP_XY,
            "tap_xy" to PhoneToolCatalog.TAP_XY,
            "phone_run" to PhoneToolCatalog.RUN,
            "phone_handoff" to PhoneToolCatalog.HANDOFF,
            "phone_android_shell" to PhoneToolCatalog.ANDROID_SHELL,
            "android_shell" to PhoneToolCatalog.ANDROID_SHELL,
            "phone_photos_recent" to "photos_recent",
            "photos_recent" to "photos_recent",
            "phone_photo_view" to "photo_view",
            "photo_view" to "photo_view",
        )
        for ((input, expected) in pairs) {
            assertEquals(expected, PhoneBridgeServer.canonicalToolName(input))
        }
    }

    @Test
    fun normalizeArgsBridgesLegacyAliasesAndCanonicalDshGoSchemas() {
        val screenCompact = PhoneBridgeServer.normalizeArgsForCore(
            PhoneToolCatalog.SCREEN,
            JSONObject().put("detail", "compact").put("image", true),
        )
        assertEquals(false, screenCompact["detail"])
        assertEquals(true, screenCompact["image"])

        val screenFull = PhoneBridgeServer.normalizeArgsForCore(
            PhoneToolCatalog.SCREEN,
            JSONObject().put("detail", "full").put("background", true),
        )
        assertEquals(true, screenFull["detail"])
        assertEquals(true, screenFull["background"])

        val intentArgs = PhoneBridgeServer.normalizeArgsForCore(
            PhoneToolCatalog.INTENT,
            JSONObject()
                .put("kind", "alarm")
                .put("hour", 7)
                .put("minute", 30)
                .put("title", "早起"),
        )
        assertEquals("早起", intentArgs["message"])
        assertEquals(7L, intentArgs["hour"])

        val runArgs = PhoneBridgeServer.normalizeArgsForCore(
            PhoneToolCatalog.RUN,
            JSONObject().put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("do", "tap").put("on", "提交").put("expect", "成功"))
                    .put(
                        JSONObject()
                            .put("do", "tap")
                            .put("on", JSONObject().put("text", "确定").put("role", "按钮"))
                            .put("expect", JSONObject().put("exists", JSONObject().put("text", "已完成"))),
                    ),
            ),
            latestScreenId = "s2",
            zone = ZoneId.of("Asia/Shanghai"),
        )
        @Suppress("UNCHECKED_CAST")
        val steps = runArgs["steps"] as List<Map<String, Any?>>
        assertEquals(2, steps.size)
        assertEquals(mapOf("text" to "提交"), steps[0]["on"])
        assertEquals(mapOf("exists" to mapOf("text" to "成功")), steps[0]["expect"])
        assertEquals(mapOf("text" to "确定", "role" to "按钮"), steps[1]["on"])
        assertEquals(mapOf("exists" to mapOf("text" to "已完成")), steps[1]["expect"])
    }

    @Test
    fun bubbleGateConfirmHandoffAndAbortFlow() {
        val gate = PietoBubbleGate()
        gate.activeTaskId = "task-1"
        val pool = Executors.newSingleThreadExecutor()
        try {
            val confirmFuture = pool.submit<Decision> {
                gate.confirm(
                    ConfirmRequest(
                        sentence = "在「微信」点击「确认支付」",
                        appLabel = "微信",
                        packageName = "com.tencent.mm",
                        firstInApp = false,
                        timeoutMs = 5_000L,
                    ),
                )
            }
            var prompt: PendingConfirmation? = null
            repeat(50) {
                prompt = gate.currentPendingConfirmation("task-1")
                if (prompt != null) return@repeat
                Thread.sleep(20)
            }
            assertNotNull(prompt)
            assertEquals("微信", prompt!!.appName)
            assertTrue(gate.resolveConfirmation("task-1", prompt!!.promptId, allow = true, waiveApp = true))
            assertEquals(Decision.ALLOW_APP_FOR_TASK, confirmFuture.get(3, TimeUnit.SECONDS))
            assertNull(gate.currentPendingConfirmation("task-1"))

            val handoffFuture = pool.submit<HandoffResult> {
                gate.handoff("请输入支付密码", 5_000L, HandoffCause.SECRET)
            }
            var reason: String? = null
            repeat(50) {
                reason = gate.currentHandoffReason("task-1")
                if (reason != null) return@repeat
                Thread.sleep(20)
            }
            assertTrue(reason!!.contains("请输入支付密码"))
            assertTrue(gate.resolveHandoff("task-1", note = "已输入"))
            assertEquals(HandoffResult.CONTINUE, handoffFuture.get(3, TimeUnit.SECONDS))
            assertEquals("已输入", gate.consumeHandoffNote("task-1"))

            val abortFuture = pool.submit<Decision> {
                gate.confirm(
                    ConfirmRequest(
                        sentence = "删除全部数据",
                        appLabel = "测试",
                        packageName = "com.example.test",
                        firstInApp = true,
                        timeoutMs = 5_000L,
                    ),
                )
            }
            repeat(50) {
                if (gate.currentPendingConfirmation("task-1") != null) return@repeat
                Thread.sleep(20)
            }
            gate.abortTask("task-1", "user_stop")
            assertEquals(Decision.STOP, abortFuture.get(3, TimeUnit.SECONDS))
            assertTrue(gate.isAborted("task-1"))
            gate.clearAborted("task-1")
            assertFalse(gate.isAborted("task-1"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun androidShellWiringThroughPhoneCoreRespectsBubbleGateConfirmation() {
        val gate = PietoBubbleGate()
        gate.activeTaskId = "shell-task-1"
        val executed = mutableListOf<String>()

        val fakeEnv = object : PhoneEnv {
            override val installedPackage = "ai.pieto.app"
            override fun enabled() = true
            override fun policies() = PhonePolicies()
            override fun isLocked() = false
            override fun gate(): UserGate = gate
            override fun driver(screen: PhoneScreen): PhoneDriver? = null
            override fun a11yState() = A11yState.CONNECTED
            override fun backgroundUnavailable() = "unavailable"
            override fun system(): SystemApi = object : SystemApi {
                override fun apps() = emptyList<AppEntry>()
                override fun isInstalled(pkg: String) = false
                override fun prepareLaunch(app: AppEntry): Either<String, SystemLaunch> = Either.Left("stub")
                override fun prepareUrl(url: String): Either<String, SystemLaunch> = Either.Left("stub")
                override fun prepareIntent(spec: IntentSpec, selectedApp: AppEntry?): Either<String, SystemLaunch> = Either.Left("stub")
                override fun launch(plan: SystemLaunch, dispatch: PhoneTasks.SystemDispatch) = SysResult(false, "stub")
                override fun notify(title: String, text: String) = SysResult(false, "stub")
                override fun clipboardSet(text: String) = SysResult(false, "stub")
                override fun clipboardGet() = SysResult(false, "stub")
            }
            override fun androidShell(): PhoneShellExecutor = PhoneShellExecutor { _, command, _, _, confirm ->
                val decision = confirm("shizuku", 2000)
                PhoneAndroidShell.confirmationError(decision)?.let { code ->
                    return@PhoneShellExecutor PhoneAndroidShell.failure(code) + mapOf("backend" to "shizuku", "uid" to 2000)
                }
                executed += command
                linkedMapOf(
                    "started" to true,
                    "backend" to "shizuku",
                    "uid" to 2000,
                    "exitCode" to 0,
                    "stdout" to "hello-from-android-shell\n",
                    "stderr" to "",
                    "timedOut" to false,
                    "cancelled" to false,
                    "truncated" to false,
                    "errorCode" to null,
                )
            }
            override fun zone(): ZoneId = ZoneId.of("UTC")
            override fun notifyFix(kind: String) {}
        }

        val tasks = PhoneTasks()
        val worker = SerialWorker("test-shell")
        val core = PhoneCore(fakeEnv, tasks, ActionLog(), worker)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val callFuture = pool.submit<ToolOutput> {
                core.call(PhoneToolCatalog.ANDROID_SHELL, mapOf("command" to "echo hi", "timeout_ms" to 5000))
            }
            var prompt: PendingConfirmation? = null
            repeat(80) {
                prompt = gate.currentPendingConfirmation("shell-task-1")
                if (prompt != null) return@repeat
                Thread.sleep(20)
            }
            assertNotNull("Expected confirmation prompt for android_shell", prompt)
            assertTrue(prompt!!.reason.contains("echo hi"))
            assertTrue(gate.resolveConfirmation("shell-task-1", prompt!!.promptId, allow = true, waiveApp = false))

            val out = callFuture.get(5, TimeUnit.SECONDS)
            assertFalse(out.isError)
            assertEquals(listOf("echo hi"), executed)
            assertTrue(out.text.contains("hello-from-android-shell"))

            // Second call denied by user must not execute command
            val denyFuture = pool.submit<ToolOutput> {
                core.call(PhoneToolCatalog.ANDROID_SHELL, mapOf("command" to "rm -rf /tmp/x"))
            }
            prompt = null
            repeat(80) {
                prompt = gate.currentPendingConfirmation("shell-task-1")
                if (prompt != null) return@repeat
                Thread.sleep(20)
            }
            assertNotNull(prompt)
            assertTrue(gate.resolveConfirmation("shell-task-1", prompt!!.promptId, allow = false, waiveApp = false))
            val deniedOut = denyFuture.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("echo hi"), executed)
            assertTrue(deniedOut.text.contains("confirmationDenied"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun previewTapPublishesVirtualDisplayFramesMonotonically() {
        val tap = PietoPreviewTap()
        assertEquals(0L, tap.currentSeq())
        assertNull(tap.latestFrame())

        val jpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte())
        val seq1 = tap.publishJpeg(jpeg1)
        assertEquals(1L, seq1)
        val frame1 = tap.latestFrame()
        assertNotNull(frame1)
        assertEquals(1L, frame1!!.first)
        assertEquals(jpeg1.toList(), frame1.second.toList())

        val jpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x02, 0xFF.toByte(), 0xD9.toByte())
        val seq2 = tap.publishJpeg(jpeg2)
        assertEquals(2L, seq2)
        assertEquals(2L, tap.latestFrame()!!.first)
    }
}
