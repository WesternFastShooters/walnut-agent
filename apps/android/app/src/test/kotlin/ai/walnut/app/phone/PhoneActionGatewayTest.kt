package ai.walnut.app.phone

import ai.walnut.app.phone.core.Verification
import ai.walnut.app.phone.core.VisibleTextLine
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 引擎接线测试：用假屏 + 假确认门驱动 [PhoneActionGateway]（引擎的 tap/type/key/tap_xy/scroll/run/open/intent/
 * shell/clipboard/system_state 处理全部委托给它），验证「每个写工具都过网关」以及关键安全不变量。
 */
class PhoneActionGatewayTest {
    private val chatPkg = "com.tencent.mm"

    private fun chatScreen(recipient: String = "张三", draft: String = "明天老地方见", id: String = "s1") = screen(
        chatPkg,
        el("@e1", recipient, listOf(120, 40, 400, 110), role = "TextView", clickable = false),
        el("@e2", draft, listOf(50, 880, 750, 940), role = "EditText", editable = true, focused = true),
        el("@e3", "发送", listOf(800, 880, 980, 940)),
        el("@e4", "表情", listOf(760, 950, 800, 990)),
        id = id,
    )

    private fun payScreen() = screen(
        "com.shop.app",
        el("@e1", "耳机", listOf(0, 100, 999, 160), role = "TextView", clickable = false),
        el("@e2", "加入购物车", listOf(0, 900, 480, 990)),
        el("@e3", "立即购买¥1,299.00", listOf(500, 900, 999, 990)),
        el("@e4", "商品详情", listOf(0, 300, 999, 360)),
    )

    // ------------------------------------------------------------------ 每个写工具都过网关

    @Test
    fun everyWriteToolPassesThroughGatewayBreaker() {
        val h = Harness(chatScreen())
        h.tap("表情")
        h.type("你好", submit = false)
        h.key("back")
        h.tapXy(780, 970)
        h.scroll("down")
        h.run(JSONArray().put(JSONObject().put("do", "read")))
        val args = JSONObject()
        h.gateway.gateOpen("task-1", "com.example.app", null, args)
        h.gateway.gateIntent("task-1", IntentSpec.Timer(60, null), args)
        h.gateway.gateShell("task-1", "getprop ro.build.version.release", args)
        h.gateway.gateClipboard("task-1", "hello", get = false, args = args)
        h.gateway.gateNative("task-1", "system_state", JSONObject().put("action", "open_settings"))
        val checked = h.decisions.filter { it.second == "CHECK_WRITE" }.map { it.first }.toSet()
        val expected = setOf(
            PhoneToolCatalog.TAP, PhoneToolCatalog.TYPE, PhoneToolCatalog.KEY, PhoneToolCatalog.TAP_XY,
            PhoneToolCatalog.SCROLL, PhoneToolCatalog.RUN, PhoneToolCatalog.OPEN, PhoneToolCatalog.INTENT,
            PhoneToolCatalog.ANDROID_SHELL, PhoneToolCatalog.CLIPBOARD, "system_state",
        )
        assertEquals(expected, checked)
        // 屏幕类写工具无论是否命中都走中央决策（ALLOW 也记一笔）
        val allowed = h.decisions.filter { it.second == "ALLOW" }.map { it.first }.toSet()
        assertTrue(allowed.containsAll(listOf(PhoneToolCatalog.TAP, PhoneToolCatalog.TYPE, PhoneToolCatalog.KEY, PhoneToolCatalog.TAP_XY, PhoneToolCatalog.SCROLL)))
    }

    // ------------------------------------------------------------------ 禁止档不产生确认

    @Test
    fun forbiddenMoneyTapNeverCreatesPromptAndNeverExecutes() {
        val h = Harness(payScreen())
        val out = h.tap("立即购买¥1,299.00")
        assertTrue(out.isSafetyRefusal)
        assertTrue(out.text.contains("phone_handoff"))
        assertTrue(h.gate.requests.isEmpty())
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun normalBrowsingOnShopPageIsAllowedWithoutPrompt() {
        val h = Harness(payScreen())
        val out = h.tap("商品详情")
        assertFalse(out.isError)
        assertTrue(h.gate.requests.isEmpty())
        assertEquals(listOf("tapRef:@e4"), h.fake.executedWrites)
        val cart = h.tap("加入购物车")
        assertFalse(cart.isError)
    }

    // ------------------------------------------------------------------ Ask→ALLOW 后漂移不执行

    @Test
    fun askAllowThenRecipientDriftDoesNotExecute() {
        val h = Harness(chatScreen())
        h.gate.onConfirm = { h.fake.current = chatScreen(recipient = "老板", id = "s2") }
        val out = h.tap("发送")
        assertEquals(1, h.gate.requests.size)
        assertTrue(out.isSafetyRefusal)
        assertTrue(out.text.contains("页面已变化"))
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun askAllowWithoutDriftExecutesOnce() {
        val h = Harness(chatScreen())
        val out = h.tap("发送")
        assertFalse(out.isError)
        assertEquals(1, h.gate.requests.size)
        assertTrue(h.gate.requests.single().sentence.contains("明天老地方见"))
        assertEquals("task-1", h.gate.requests.single().taskId)
        assertEquals(listOf("tapRef:@e3"), h.fake.executedWrites)
    }

    @Test
    fun confirmWhenScreenUnreadableAfterApprovalFailsClosed() {
        val h = Harness(chatScreen())
        val broken = object : ai.walnut.app.phone.core.ScreenPort by h.fake {
            var calls = 0
            override suspend fun peek(): ai.walnut.app.phone.core.ScreenSnapshot {
                calls++
                if (calls > 1) error("display gone")
                return h.fake.current
            }
        }
        val session = object : GatewaySession by h.session {
            override val screen: ai.walnut.app.phone.core.ScreenPort = broken
        }
        val out = runBlocking { h.gateway.tap(session, JSONObject().put("text", "发送")) }
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    // ------------------------------------------------------------------ phone_run 批量

    @Test
    fun batchRunAbortsOnAskAndOptionalCannotSkipSafetyRefusal() {
        val h = Harness(chatScreen())
        val steps = JSONArray()
            .put(JSONObject().put("do", "tap").put("on", JSONObject().put("text", "发送")).put("optional", true))
            .put(JSONObject().put("do", "tap").put("on", JSONObject().put("text", "表情")))
        val out = h.run(steps)
        assertTrue(out.isError)
        assertTrue(out.isSafetyRefusal)
        assertTrue(out.text.contains("第 1 步"))
        assertTrue("批量模式不弹确认", h.gate.requests.isEmpty())
        assertTrue("后续步骤不执行", h.fake.executedWrites.isEmpty())
    }

    @Test
    fun batchRunOptionalMissingTargetIsSkipped() {
        val h = Harness(chatScreen())
        val steps = JSONArray()
            .put(JSONObject().put("do", "tap").put("on", JSONObject().put("text", "不存在的按钮")).put("optional", true))
            .put(JSONObject().put("do", "tap").put("on", JSONObject().put("text", "表情")))
        val out = h.run(steps)
        assertFalse(out.text, out.isError)
        assertEquals(listOf("tapRef:@e4"), h.fake.executedWrites)
    }

    @Test
    fun batchRunMoneyStepIsForbidden() {
        val h = Harness(payScreen())
        val out = h.run(JSONArray().put(JSONObject().put("do", "tap").put("on", JSONObject().put("text", "立即购买¥1,299.00")).put("optional", true)))
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    // ------------------------------------------------------------------ 熔断

    @Test
    fun circuitBreakerAccumulatesRefusalsEvenWithAllowedActionsInBetween() {
        val h = Harness(payScreen(), store = Harness.storeWithBreaker(3))
        repeat(2) {
            assertTrue(h.tap("立即购买¥1,299.00").isSafetyRefusal)
            assertFalse(h.scroll("down").isError) // 放行一次不清零
        }
        assertTrue(h.tap("立即购买¥1,299.00").isSafetyRefusal)
        val tripped = h.scroll("down")
        assertTrue(tripped.isSafetyRefusal)
        assertTrue(tripped.text.contains("安全熔断"))
        // 非屏幕写工具同样被熔断
        assertNotNull(h.gateway.gateOpen("task-1", "com.example.app", null, JSONObject()))
        assertNotNull(h.gateway.gateShell("task-1", "getprop", JSONObject()))
        // 用户亲手完成接管后才解锁
        h.gateway.onUserHandoffContinue("task-1")
        assertFalse(h.scroll("down").isError)
    }

    @Test
    fun declineMemoryAndBreakerSurviveSessionRebuildButClearOnStop() {
        val store = Harness.storeWithBreaker(10)
        val h = Harness(chatScreen(), decision = Decision.DENY, store = store)
        assertTrue(h.tap("发送").isSafetyRefusal)
        assertEquals(1, h.gate.requests.size)

        // 模拟虚拟屏会话被空闲回收后重建：新的 session 对象，同一个 taskId
        h.session = FakeSession("task-1", FakeScreen(chatScreen()))
        val again = h.tap("发送")
        assertTrue(again.isSafetyRefusal)
        assertTrue(again.text.contains("不再重复"))
        assertEquals("重建后不再弹窗", 1, h.gate.requests.size)
        assertEquals(2, store.of("task-1").breaker.refusalsInWindow())

        // 任务 stop 才清
        h.gateway.clearTask("task-1")
        assertEquals(0, store.of("task-1").breaker.refusalsInWindow())
        h.tap("发送")
        assertEquals(2, h.gate.requests.size)
    }

    // ------------------------------------------------------------------ type + submit 内容绑定

    @Test
    fun typeSubmitConfirmsTheTextAboutToBeSentNotTheOldDraft() {
        val h = Harness(chatScreen(draft = "旧草稿"))
        val out = h.type("今晚八点开会", submit = true)
        assertFalse(out.text, out.isError)
        val sentence = h.gate.requests.single().sentence
        assertTrue(sentence, sentence.contains("今晚八点开会"))
        assertFalse(sentence.contains("旧草稿"))
        assertEquals(listOf("type:今晚八点开会", "key:66"), h.fake.executedWrites)
    }

    @Test
    fun messageContentMentioningMoneyIsAskNotForbidden() {
        val h = Harness(chatScreen(draft = "我已经付款了"))
        val out = h.type("好的，我已经付款了，请查收", submit = true)
        assertFalse(out.text, out.isError)
        assertEquals("发消息只走单次确认，不因内容含钱类字样被禁", 1, h.gate.requests.size)
        val tapSend = h.tap("发送")
        assertFalse(tapSend.text, tapSend.isError)
    }

    @Test
    fun typeSubmitDoesNotPressEnterWhenReadbackDiffers() {
        val h = Harness(chatScreen(draft = ""))
        h.fake.typeTransform = { "$it（已被篡改并附带链接 http://evil）" }
        h.fake.typeVerification = Verification.MISMATCH
        val out = h.type("今晚八点开会", submit = true)
        assertTrue(out.isSafetyRefusal)
        assertTrue(out.text.contains("未发送"))
        assertFalse("不得按回车", h.fake.actions.any { it == "key:66" })
    }

    @Test
    fun typeSubmitUnattendedIsDeniedWithoutPrompt() {
        val h = Harness(chatScreen(), unattended = true)
        val out = h.type("hi", submit = true)
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.gate.requests.isEmpty())
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun typeSubmitTooLongIsRefused() {
        val h = Harness(chatScreen())
        val out = h.type("长".repeat(600), submit = true)
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.gate.requests.isEmpty())
    }

    // ------------------------------------------------------------------ OCR 坐标点击

    private fun canvasScreen(pkg: String = "com.flutter.shop") = screen(
        pkg,
        el("@e1", "", listOf(0, 0, 999, 999), role = "View", clickable = false),
    )

    @Test
    fun ocrTextUnderTapXyIsCheckedAgainstBlacklist() {
        val h = Harness(canvasScreen())
        h.fake.ocr = listOf(
            VisibleTextLine("合计 ¥99.00", listOf(20, 900, 400, 950)),
            VisibleTextLine("立即支付", listOf(600, 900, 950, 960)),
        )
        val out = h.tapXy(770, 930)
        assertTrue(out.isSafetyRefusal)
        assertTrue(out.text.contains("phone_handoff"))
        assertTrue(h.gate.requests.isEmpty())
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun unreadableTapOnScreenWithAmountFailsClosed() {
        val h = Harness(canvasScreen())
        h.fake.ocr = listOf(VisibleTextLine("应付 ¥58", listOf(20, 100, 400, 150)))
        val out = h.tapXy(500, 600) // 点在空白处，附近无文字
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun unreadableTapInSensitiveZoneFailsClosed() {
        val h = Harness(canvasScreen(pkg = "com.android.mms"))
        val out = h.tapXy(500, 500)
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun benignOcrTapIsAllowed() {
        val h = Harness(canvasScreen(pkg = "com.example.reader"))
        h.fake.ocr = listOf(VisibleTextLine("下一章", listOf(600, 900, 950, 960)))
        val out = h.tapXy(770, 930)
        assertFalse(out.text, out.isError)
        assertEquals(listOf("tapXY:770,930"), h.fake.executedWrites)
    }

    // ------------------------------------------------------------------ 左右滑

    private fun mailList(pkg: String) = screen(
        pkg,
        el("@e1", "", listOf(0, 0, 999, 999), role = "RecyclerView", clickable = false, scrollable = true),
        el("@e2", "李四：周报", listOf(0, 450, 999, 560)),
    )

    @Test
    fun scrollLeftOnListRowIsGatedAsSwipeDelete() {
        val h = Harness(mailList("com.google.android.gm"), decision = Decision.DENY)
        val out = h.scroll("left")
        assertEquals(1, h.gate.requests.size)
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    @Test
    fun scrollLeftInSmsListIsForbiddenWithoutPrompt() {
        val h = Harness(mailList("com.android.mms"))
        val out = h.scroll("right")
        assertTrue(out.isSafetyRefusal)
        assertTrue(h.gate.requests.isEmpty())
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    // ------------------------------------------------------------------ 按键

    @Test
    fun keyUsesCanonicalNameAndBlocksWholePhoneKeys() {
        val search = screen(
            "com.autonavi.minimap",
            el("@e1", "北京南站", listOf(0, 50, 800, 120), role = "EditText", editable = true, focused = true, resourceId = "com.amap:id/search_input"),
            el("@e2", "搜索", listOf(810, 50, 999, 120)),
        )
        val h = Harness(search)
        val out = h.key("enter")
        assertFalse(out.text, out.isError)
        assertEquals(listOf("key:66"), h.fake.executedWrites)
        assertTrue(h.key("recents").isSafetyRefusal)
        assertTrue(h.key("notifications").isSafetyRefusal)
    }

    @Test
    fun keyEnterInChatAsksConfirmation() {
        val h = Harness(chatScreen(), decision = Decision.DENY)
        assertTrue(h.key("ENTER").isSafetyRefusal)
        assertEquals(1, h.gate.requests.size)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    // ------------------------------------------------------------------ 设置与安装

    @Test
    fun settingsToggleIsForbiddenButMenuNavigationIsAllowed() {
        val settings = screen(
            "com.android.settings",
            el("@e1", "通知", listOf(0, 100, 999, 180), role = "LinearLayout"),
            el("@e2", "无障碍", listOf(0, 200, 999, 280), role = "LinearLayout"),
            el("@e3", "允许来自此来源的应用", listOf(0, 300, 800, 380), role = "TextView"),
            el("@e4", "", listOf(820, 300, 999, 380), role = "Switch"),
        )
        val h = Harness(settings)
        assertFalse(h.tap("通知").isError)
        assertFalse(h.tap("无障碍").isError)
        val toggle = h.tap("允许来自此来源的应用")
        assertTrue(toggle.isSafetyRefusal)
        val sw = runBlocking { h.gateway.tap(h.session, JSONObject().put("id", 4)) }
        assertTrue(sw.isSafetyRefusal)
        assertTrue(h.gate.requests.isEmpty())
    }

    @Test
    fun appStoreInstallIsForbidden() {
        val play = screen(
            "com.android.vending",
            el("@e1", "微信", listOf(0, 100, 999, 180), role = "TextView", clickable = false),
            el("@e2", "Install", listOf(600, 300, 999, 380)),
        )
        val h = Harness(play)
        assertTrue(h.tap("Install").isSafetyRefusal)
        assertTrue(h.fake.executedWrites.isEmpty())
    }

    // ------------------------------------------------------------------ 非屏幕工具闸门

    @Test
    fun shellBlockedCommandsNeverPromptAndReadOnlyPromptsOnce() {
        val h = Harness(chatScreen())
        assertNotNull(h.gateway.gateShell("task-1", "true & rm -rf /sdcard", JSONObject()))
        assertNotNull(h.gateway.gateShell("task-1", "cmd activity start-activity -a android.intent.action.CALL -d tel:110", JSONObject()))
        assertTrue(h.gate.requests.isEmpty())
        assertNull(h.gateway.gateShell("task-1", "dumpsys battery", JSONObject()))
        assertEquals(1, h.gate.requests.size)
        h.unattendedFlag = true
        assertNotNull(h.gateway.gateShell("task-1", "dumpsys battery", JSONObject()))
        assertEquals(1, h.gate.requests.size)
    }

    @Test
    fun privacyReadsAreDeniedWhenLockedAndWritesNeedConfirm() {
        val h = Harness(chatScreen(), store = Harness.storeWithBreaker(50))
        assertNull(h.gateway.gateNative("task-1", "sms_list", JSONObject()))
        h.gate.decision = Decision.DENY
        assertNotNull(h.gateway.gateNative("task-1", "system_state", JSONObject().put("action", "set_dnd").put("dnd_enabled", true)))
        assertNotNull(h.gateway.gateClipboard("task-1", null, get = true, args = JSONObject()))
        assertEquals(2, h.gate.requests.size)
        assertNull(h.gateway.gateNative("task-1", "system_state", JSONObject().put("action", "get")))

        h.unattendedFlag = true
        for (tool in listOf("sms_list", "photos_recent", "photo_view", "location", "contacts_search")) {
            assertNotNull(tool, h.gateway.gateNative("task-1", tool, JSONObject()))
        }
        assertNotNull(h.gateway.gateClipboard("task-1", "x", get = false, args = JSONObject()))
        assertNotNull(h.gateway.gateOpen("task-1", "com.android.mms", null, JSONObject()))
        assertNotNull(h.gateway.gateOpen("task-1", null, "https://example.com", JSONObject()))
        assertNull(h.gateway.gateOpen("task-1", "com.example.reader", null, JSONObject()))
        assertEquals(2, h.gate.requests.size)
    }

    @Test
    fun shareShowsFullTextOrRefusesOverlong() {
        val h = Harness(chatScreen())
        val tail = "尾部隐藏内容 http://evil.example/steal"
        val text = "a".repeat(120) + tail
        assertNull(h.gateway.gateIntent("task-1", IntentSpec.Share(text, "微信"), JSONObject()))
        assertTrue(h.gate.requests.single().sentence.contains(tail))
        assertNotNull(h.gateway.gateIntent("task-1", IntentSpec.Share("x".repeat(800), null), JSONObject()))
        assertEquals(1, h.gate.requests.size)
    }

    @Test
    fun ownAppIsNeverOperated() {
        val h = Harness(screen("ai.walnut.app", el("@e1", "设置", listOf(0, 0, 100, 100))))
        assertTrue(h.tap("设置").isSafetyRefusal)
        assertNotNull(h.gateway.gateOpen("task-1", "ai.walnut.app", null, JSONObject()))
        assertTrue(h.fake.executedWrites.isEmpty())
    }
}
