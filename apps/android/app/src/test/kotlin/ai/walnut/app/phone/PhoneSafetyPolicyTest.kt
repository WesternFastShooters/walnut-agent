package ai.walnut.app.phone

import ai.walnut.app.phone.core.ActionRisk
import ai.walnut.app.phone.core.ApprovalDecision
import ai.walnut.app.phone.core.AssessedRisk
import ai.walnut.app.phone.core.GateTarget
import ai.walnut.app.phone.core.HighRiskCategory
import ai.walnut.app.phone.core.IrrevAction
import ai.walnut.app.phone.core.Irreversible
import ai.walnut.app.phone.core.IrreversibleDetector
import ai.walnut.app.phone.core.PhoneApprovalPolicy
import ai.walnut.app.phone.core.PhoneHighRiskBlacklist
import ai.walnut.app.phone.core.PhoneRiskJudge
import ai.walnut.app.phone.core.RunAttendance
import ai.walnut.app.phone.core.ScreenSnapshot
import ai.walnut.app.phone.core.SensitiveAppRegistry
import ai.walnut.app.phone.core.SensitiveAppZone
import ai.walnut.app.phone.core.SessionSafetyGuard
import ai.walnut.app.phone.core.UiElement
import ai.walnut.app.phone.core.extractPayableAmount
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhoneSafetyPolicyTest {
    private fun el(
        ref: String,
        name: String,
        role: String = "button",
        bounds: List<Int> = listOf(100, 200, 300, 280),
        clickable: Boolean = true,
        editable: Boolean = false,
        scrollable: Boolean = false,
        hint: Boolean = false,
        resourceId: String? = null,
    ) = UiElement(
        ref = ref,
        role = role,
        name = name,
        centerX = (bounds[0] + bounds[2]) / 2,
        centerY = (bounds[1] + bounds[3]) / 2,
        bounds = bounds,
        resourceId = resourceId,
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        hint = hint,
    )

    private fun snap(
        pkg: String = "com.shop.app",
        elements: List<UiElement>,
        id: String = "s1",
    ) = ScreenSnapshot(
        snapshotId = id,
        packageName = pkg,
        elements = elements,
        width = 1080,
        height = 2400,
    )

    @Test
    fun payAlwaysForbidsAiAndRequiresHandoffWhenAttendedAndDeniesWhenUnattended() {
        val hit = Irreversible(IrrevAction.pay, "立即支付")
        val screen = snap(
            pkg = "com.eg.android.AlipayGphone",
            elements = listOf(
                el("@e1", "合计 ¥88", role = "text", clickable = false, bounds = listOf(50, 1800, 500, 1860)),
                el("@e2", "立即支付", bounds = listOf(600, 1900, 950, 2000)),
            ),
        )
        val risk = PhoneRiskJudge.assess(hit, screen)
        assertEquals(ActionRisk.Irreversible, risk.level)
        assertTrue(risk.payment)

        assertEquals(
            ApprovalDecision.ForbidHandoff,
            PhoneApprovalPolicy.decide(hit, risk, RunAttendance.Attended),
        )
        assertEquals(
            ApprovalDecision.DenyUnattended,
            PhoneApprovalPolicy.decide(hit, risk, RunAttendance.Unattended),
        )
    }

    @Test
    fun orderAndTransactionActionsStrictlyForbidAiAndRequireHandoff() {
        val screen = snap(
            elements = listOf(
                el("@e1", "耳机店", role = "text", clickable = false, bounds = listOf(0, 0, 999, 80)),
                el("@e2", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e3", "提交订单", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        for (label in listOf("提交订单", "立即购买", "结算", "取消订单", "退款")) {
            val hit = Irreversible(IrrevAction.order, label)
            val risk = PhoneRiskJudge.assess(hit, screen)
            assertEquals(ActionRisk.Irreversible, risk.level)
            assertTrue(risk.payment)
            val blackHit = PhoneHighRiskBlacklist.matchScreenAction(hit, label, null, screen)
            assertNotNull(blackHit)
            assertEquals(HighRiskCategory.MONEY_ORDER, blackHit!!.category)
            assertEquals(
                ApprovalDecision.ForbidHandoff,
                PhoneApprovalPolicy.decide(hit, risk, RunAttendance.Attended, blackHit),
            )
            assertEquals(
                ApprovalDecision.DenyUnattended,
                PhoneApprovalPolicy.decide(hit, risk, RunAttendance.Unattended, blackHit),
            )
        }
    }

    @Test
    fun sendAndSubmitAllowWithoutAskingEvenWithSalaryRange() {
        val jobScreen = snap(
            pkg = "com.jobs.app",
            elements = listOf(
                el("@e1", "Android 开发工程师", role = "text", clickable = false, bounds = listOf(0, 0, 999, 80)),
                el("@e2", "150-200元/天", role = "text", clickable = false, bounds = listOf(0, 200, 999, 260)),
                el("@e3", "立即沟通", bounds = listOf(600, 900, 990, 990)),
                el("@e4", "发送", bounds = listOf(800, 800, 990, 880)),
            ),
        )
        val submitHit = IrreversibleDetector.classify(
            GateTarget.Tap,
            JSONObject().put("ref", "@e3").put("snapshotId", "s1"),
            jobScreen,
            jobScreen,
        )!!
        assertEquals(IrrevAction.submit, submitHit.action)
        val submitRisk = PhoneRiskJudge.assess(submitHit, jobScreen)
        assertFalse(submitRisk.payment)
        assertEquals(ApprovalDecision.Ask, PhoneApprovalPolicy.decide(submitHit, submitRisk, RunAttendance.Attended))
        assertEquals(ApprovalDecision.DenyUnattended, PhoneApprovalPolicy.decide(submitHit, submitRisk, RunAttendance.Unattended))

        val sendHit = Irreversible(IrrevAction.send, "发送")
        val sendRisk = PhoneRiskJudge.assess(sendHit, jobScreen)
        assertFalse(sendRisk.payment)
        assertEquals(ApprovalDecision.Ask, PhoneApprovalPolicy.decide(sendHit, sendRisk, RunAttendance.Attended))
        assertEquals(ApprovalDecision.DenyUnattended, PhoneApprovalPolicy.decide(sendHit, sendRisk, RunAttendance.Unattended))

        val benignRisk = PhoneRiskJudge.assess(null, jobScreen)
        assertEquals(ApprovalDecision.Allow, PhoneApprovalPolicy.decide(null, benignRisk, RunAttendance.Attended))
    }

    @Test
    fun deleteDependsOnPayableContextAndAttendance() {
        val hit = Irreversible(IrrevAction.delete, "删除")
        val plainScreen = snap(
            pkg = "com.chat.app",
            elements = listOf(el("@e1", "删除")),
        )
        val plainRisk = PhoneRiskJudge.assess(hit, plainScreen)
        assertEquals(ActionRisk.Irreversible, plainRisk.level)
        assertFalse(plainRisk.payment)
        assertEquals(ApprovalDecision.Ask, PhoneApprovalPolicy.decide(hit, plainRisk, RunAttendance.Attended))
        assertEquals(ApprovalDecision.DenyUnattended, PhoneApprovalPolicy.decide(hit, plainRisk, RunAttendance.Unattended))

        val payableScreen = snap(
            elements = listOf(
                el("@e1", "合计 ¥99", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "删除", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        val payableRisk = PhoneRiskJudge.assess(hit, payableScreen)
        assertTrue(payableRisk.payment)
        val payableBlack = PhoneHighRiskBlacklist.matchScreenAction(hit, "删除", null, payableScreen)
        assertNotNull(payableBlack)
        assertEquals(ApprovalDecision.ForbidHandoff, PhoneApprovalPolicy.decide(hit, payableRisk, RunAttendance.Attended, payableBlack))
        assertEquals(ApprovalDecision.DenyUnattended, PhoneApprovalPolicy.decide(hit, payableRisk, RunAttendance.Unattended, payableBlack))
    }

    @Test
    fun financialContractBlacklistStrictlyForbidsAndRequiresHandoff() {
        val screen = snap(
            pkg = "com.wallet.app",
            elements = listOf(el("@e1", "开通免密支付")),
        )
        for (label in listOf("开通免密支付", "绑定银行卡", "申请借款", "自动续费", "先用后付", "subscribe now")) {
            val blackHit = PhoneHighRiskBlacklist.matchScreenAction(null, label, null, screen)
            assertNotNull("Expected blacklist hit for $label", blackHit)
            assertEquals(HighRiskCategory.FINANCIAL_CONTRACT, blackHit!!.category)
            val risk = PhoneRiskJudge.assess(null, screen)
            assertEquals(
                ApprovalDecision.ForbidHandoff,
                PhoneApprovalPolicy.decide(null, risk, RunAttendance.Attended, blackHit),
            )
            assertEquals(
                ApprovalDecision.DenyUnattended,
                PhoneApprovalPolicy.decide(null, risk, RunAttendance.Unattended, blackHit),
            )
        }
    }

    @Test
    fun accountSecurityBlacklistStrictlyForbidsAndSkipsStatusLabels() {
        val screen = snap(pkg = "com.account.app", elements = emptyList())
        for (label in listOf("注销账号", "修改支付密码", "人脸识别", "实名认证", "恢复出厂设置", "delete account", "factory reset")) {
            val blackHit = PhoneHighRiskBlacklist.matchScreenAction(null, label, null, screen)
            assertNotNull("Expected security blacklist hit for $label", blackHit)
            assertEquals(HighRiskCategory.ACCOUNT_SECURITY, blackHit!!.category)
            assertEquals(
                ApprovalDecision.ForbidHandoff,
                PhoneApprovalPolicy.decide(null, PhoneRiskJudge.assess(null, screen), RunAttendance.Attended, blackHit),
            )
        }

        // Status-only labels should NOT trigger false positives
        assertNull(PhoneHighRiskBlacklist.matchScreenAction(null, "已实名认证", null, screen))
        assertNull(PhoneHighRiskBlacklist.matchScreenAction(null, "已开通免密", null, screen))
    }

    @Test
    fun paymentSheetBlocksForwardActionsWhileAllowingSafeDismiss() {
        val paySheet = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e1", "收银台", role = "text", clickable = false, bounds = listOf(0, 100, 500, 160)),
                el("@e2", "支付宝", role = "text", clickable = false, bounds = listOf(0, 500, 500, 560)),
                el("@e3", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e4", "下一步", bounds = listOf(600, 900, 990, 990)),
                el("@e5", "返回", bounds = listOf(20, 40, 140, 120)),
            ),
        )
        val forwardHit = PhoneHighRiskBlacklist.matchScreenAction(null, "下一步", null, paySheet)
        assertNotNull(forwardHit)
        assertEquals(HighRiskCategory.MONEY_PAYMENT, forwardHit!!.category)
        assertEquals(
            ApprovalDecision.ForbidHandoff,
            PhoneApprovalPolicy.decide(null, PhoneRiskJudge.assess(null, paySheet), RunAttendance.Attended, forwardHit),
        )

        assertNull(PhoneHighRiskBlacklist.matchScreenAction(null, "返回", null, paySheet))
        assertNull(PhoneHighRiskBlacklist.matchScreenAction(null, "取消", null, paySheet))

        val guidance = PhoneHighRiskBlacklist.formatHandoffGuidance(forwardHit, "商城")
        assertTrue(guidance.contains("phone_handoff"))
        assertTrue(guidance.contains(HighRiskCategory.MONEY_PAYMENT.displayName))
        assertTrue(guidance.contains("下一步"))
        assertTrue(guidance.contains("¥25"))
    }

    @Test
    fun explicitAskToolsRespectAttendance() {
        val risk = AssessedRisk(ActionRisk.Irreversible, explicitAsk = true)
        assertEquals(ApprovalDecision.Ask, PhoneApprovalPolicy.decide(null, risk, RunAttendance.Attended))
        assertEquals(ApprovalDecision.DenyUnattended, PhoneApprovalPolicy.decide(null, risk, RunAttendance.Unattended))
    }

    @Test
    fun declinedMemoryScopesToActionAndPackageAndClearsOnReset() {
        val guard = SessionSafetyGuard()
        assertFalse(guard.isDeclined(IrrevAction.order, "com.shop"))

        guard.recordDeclined(IrrevAction.order, "com.shop")
        assertTrue(guard.isDeclined(IrrevAction.order, "com.shop"))
        assertFalse(guard.isDeclined(IrrevAction.order, "com.other"))
        assertFalse(guard.isDeclined(IrrevAction.delete, "com.shop"))

        guard.reset()
        assertFalse(guard.isDeclined(IrrevAction.order, "com.shop"))
    }

    @Test
    fun extractPayableAmountReadsTotalAndIgnoresDiscountsAndInputs() {
        val screen1 = snap(
            elements = listOf(
                el("@e1", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "优惠 ¥10", role = "text", clickable = false, bounds = listOf(0, 700, 500, 760)),
                el("@e3", "满25减3", role = "text", clickable = false, bounds = listOf(0, 600, 500, 660)),
                el("@e4", "-¥5", role = "text", clickable = false, bounds = listOf(0, 650, 500, 690)),
                el("@e5", "¥999", role = "edit", clickable = true, editable = true, bounds = listOf(0, 400, 500, 460)),
                el("@e6", "¥888", role = "text", clickable = false, hint = true, bounds = listOf(0, 300, 500, 360)),
            ),
        )
        val amt1 = extractPayableAmount(screen1)
        assertNotNull(amt1)
        assertEquals(0, BigDecimal("25").compareTo(amt1!!.value))
        assertEquals("¥25", amt1.rawText)

        val screen2 = snap(
            elements = listOf(
                el("@e1", "实付 128.50元", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "运费 ¥12", role = "text", clickable = false, bounds = listOf(0, 720, 500, 780)),
            ),
        )
        val amt2 = extractPayableAmount(screen2)
        assertNotNull(amt2)
        assertEquals(0, BigDecimal("128.50").compareTo(amt2!!.value))

        val discountOnlyScreen = snap(
            elements = listOf(
                el("@e1", "优惠 ¥10", role = "text", clickable = false, bounds = listOf(0, 700, 500, 760)),
                el("@e2", "-¥5", role = "text", clickable = false, bounds = listOf(0, 650, 500, 690)),
            ),
        )
        assertNull(extractPayableAmount(discountOnlyScreen))
    }

    @Test
    fun verifyAfterApprovalDetectsDriftAndPayment() {
        val guard = SessionSafetyGuard()
        val hit = Irreversible(IrrevAction.order, "提交订单")
        val initialScreen = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e1", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "提交订单", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        val binding = guard.captureBinding("com.shop.app", hit, initialScreen)

        // Matching screen -> Ok
        assertEquals(SessionSafetyGuard.VerifyResult.Ok, guard.verifyAfterApproval(binding, initialScreen))

        // App switched -> Mismatch
        val switchedScreen = initialScreen.copy(packageName = "com.other.app")
        assertTrue(guard.verifyAfterApproval(binding, switchedScreen) is SessionSafetyGuard.VerifyResult.Mismatch)

        // Amount changed -> Mismatch
        val changedAmountScreen = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e1", "合计 ¥250", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "提交订单", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        assertTrue(guard.verifyAfterApproval(binding, changedAmountScreen) is SessionSafetyGuard.VerifyResult.Mismatch)

        // Amount disappeared -> Mismatch
        val noAmountScreen = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e2", "提交订单", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        assertTrue(guard.verifyAfterApproval(binding, noAmountScreen) is SessionSafetyGuard.VerifyResult.Mismatch)

        // Button disappeared -> Mismatch
        val noButtonScreen = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e1", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e2", "返回首页", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        assertTrue(guard.verifyAfterApproval(binding, noButtonScreen) is SessionSafetyGuard.VerifyResult.Mismatch)

        // Entered payment sheet -> PaymentDetected
        val paySheetScreen = snap(
            pkg = "com.shop.app",
            elements = listOf(
                el("@e1", "收银台", role = "text", clickable = false, bounds = listOf(0, 100, 500, 160)),
                el("@e2", "支付宝付款", role = "text", clickable = false, bounds = listOf(0, 500, 500, 560)),
                el("@e3", "合计 ¥25", role = "text", clickable = false, bounds = listOf(0, 800, 500, 860)),
                el("@e4", "立即支付", bounds = listOf(600, 900, 990, 990)),
            ),
        )
        assertEquals(SessionSafetyGuard.VerifyResult.PaymentDetected, guard.verifyAfterApproval(binding, paySheetScreen))
    }

    @Test
    fun isOwnAppTargetBlocksWalnutScreenPackageAndUri() {
        val guard = SessionSafetyGuard()
        val selfPkg = "ai.walnut.app"
        assertTrue(guard.isOwnAppTarget(selfPkg, snap(pkg = selfPkg, elements = emptyList())))
        assertTrue(guard.isOwnAppTarget(selfPkg, null, targetPackage = selfPkg))
        assertTrue(guard.isOwnAppTarget(selfPkg, null, targetUri = "package:ai.walnut.app"))
        assertFalse(guard.isOwnAppTarget(selfPkg, snap(pkg = "com.other.app", elements = emptyList()), targetPackage = "com.other.app", targetUri = "https://example.com"))
    }

    @Test
    fun bubbleGateEnforcesSingleUseConfirmation() {
        val gate = WalnutBubbleGate()
        gate.activeTaskId = "task-1"
        var capturedPrompt: PendingConfirmation? = null
        gate.attentionListener = object : WalnutBubbleGate.AttentionListener {
            override fun onConfirmationRequested(prompt: PendingConfirmation) {
                capturedPrompt = prompt
            }

            override fun onHandoffRequested(taskId: String, reason: String) = Unit
            override fun onAttentionCleared(taskId: String) = Unit
            override fun onStatusChanged(taskId: String, statusText: String?) = Unit
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Decision> {
                gate.confirm(
                    ConfirmRequest(
                        sentence = "将在 商店 执行下单/订单操作（提交订单），应付金额：¥25",
                        target = "提交订单 · ¥25",
                        appLabel = "商店",
                        packageName = "com.shop",
                        timeoutMs = 5_000L,
                    ),
                )
            }
            val deadline = System.currentTimeMillis() + 2_000L
            while (capturedPrompt == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            val prompt = capturedPrompt
            assertNotNull(prompt)

            val resolved = gate.resolveConfirmation(
                taskId = "task-1",
                promptId = prompt!!.promptId,
                allow = true,
            )
            assertTrue(resolved)
            assertEquals(Decision.ALLOW, future.get(2, TimeUnit.SECONDS))
            // Single-use: resolving the same promptId a second time must fail
            assertFalse(gate.resolveConfirmation(taskId = "task-1", promptId = prompt.promptId, allow = true))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun allSevenSensitiveAppZonesTriggerStrictBlacklistHandoff() {
        assertEquals(SensitiveAppZone.SMS_MESSAGING, SensitiveAppRegistry.classify("com.google.android.apps.messaging"))
        assertEquals(SensitiveAppZone.SMS_MESSAGING, SensitiveAppRegistry.classify("com.miui.mms"))
        assertEquals(SensitiveAppZone.PHONE_DIALER, SensitiveAppRegistry.classify("com.android.dialer"))
        assertEquals(SensitiveAppZone.GALLERY_PHOTOS, SensitiveAppRegistry.classify("com.miui.gallery"))
        assertEquals(SensitiveAppZone.FILE_MANAGER, SensitiveAppRegistry.classify("com.android.fileexplorer"))
        assertEquals(SensitiveAppZone.PACKAGE_INSTALLER_AND_PERMISSIONS, SensitiveAppRegistry.classify("com.google.android.permissioncontroller"))
        assertEquals(SensitiveAppZone.SYSTEM_SETTINGS, SensitiveAppRegistry.classify("com.android.settings"))
        assertEquals(SensitiveAppZone.FINANCE_BANKING, SensitiveAppRegistry.classify("cmb.pb"))
        assertNull(SensitiveAppRegistry.classify("com.tencent.mm"))

        // SMS sending & deleting
        val smsScreen = snap(pkg = "com.google.android.apps.messaging", elements = listOf(el("@e1", "发送")))
        val smsHit = PhoneHighRiskBlacklist.matchScreenAction(Irreversible(IrrevAction.send, "发送"), "发送", null, smsScreen)
        assertEquals(HighRiskCategory.TELECOM_SMS_CALL, smsHit?.category)

        val smsDelHit = PhoneHighRiskBlacklist.matchScreenAction(Irreversible(IrrevAction.delete, "删除"), "删除", null, smsScreen)
        assertEquals(HighRiskCategory.DESTRUCTIVE_APP_DATA, smsDelHit?.category)

        // Dialer call & contact deletion
        val dialerScreen = snap(pkg = "com.android.dialer", elements = listOf(el("@e1", "拨号")))
        val callHit = PhoneHighRiskBlacklist.matchScreenAction(null, "立即拨打", null, dialerScreen)
        assertEquals(HighRiskCategory.TELECOM_SMS_CALL, callHit?.category)

        // Gallery photo deletion & trash
        val galleryScreen = snap(pkg = "com.miui.gallery", elements = listOf(el("@e1", "删除")))
        assertEquals(
            HighRiskCategory.DESTRUCTIVE_APP_DATA,
            PhoneHighRiskBlacklist.matchScreenAction(Irreversible(IrrevAction.delete, "删除"), "删除", null, galleryScreen)?.category,
        )
        assertEquals(
            HighRiskCategory.DESTRUCTIVE_APP_DATA,
            PhoneHighRiskBlacklist.matchScreenAction(null, "移入回收站", null, galleryScreen)?.category,
        )

        // File manager deletion
        val filesScreen = snap(pkg = "com.android.documentsui", elements = listOf(el("@e1", "删除")))
        assertEquals(
            HighRiskCategory.DESTRUCTIVE_APP_DATA,
            PhoneHighRiskBlacklist.matchScreenAction(Irreversible(IrrevAction.delete, "删除"), "删除", null, filesScreen)?.category,
        )

        // Permission controller & package installer
        val permScreen = snap(pkg = "com.google.android.permissioncontroller", elements = emptyList())
        assertEquals(
            HighRiskCategory.SYSTEM_PERMISSION_INSTALL,
            PhoneHighRiskBlacklist.matchScreenAction(null, "始终允许", null, permScreen)?.category,
        )
        assertEquals(
            HighRiskCategory.SYSTEM_PERMISSION_INSTALL,
            PhoneHighRiskBlacklist.matchScreenAction(null, "允许", null, permScreen)?.category,
        )
        assertNull(PhoneHighRiskBlacklist.matchScreenAction(null, "取消", null, permScreen))

        // System settings
        val settingsScreen = snap(pkg = "com.android.settings", elements = emptyList())
        assertEquals(
            HighRiskCategory.DESTRUCTIVE_APP_DATA,
            PhoneHighRiskBlacklist.matchScreenAction(null, "卸载", null, settingsScreen)?.category,
        )
        assertEquals(
            HighRiskCategory.SYSTEM_PERMISSION_INSTALL,
            PhoneHighRiskBlacklist.matchScreenAction(null, "开启无障碍", null, settingsScreen)?.category,
        )

        // Banking
        val bankScreen = snap(pkg = "cmb.pb", elements = emptyList())
        assertEquals(
            HighRiskCategory.MONEY_PAYMENT,
            PhoneHighRiskBlacklist.matchScreenAction(Irreversible(IrrevAction.submit, "确认"), "确认", null, bankScreen)?.category,
        )
    }

    @Test
    fun protectedScreenAndSensitiveInputTriggerHandoff() {
        val protectedScreen = ScreenSnapshot(
            snapshotId = "s_prot",
            packageName = "com.bank.app",
            elements = listOf(
                el("@e1", "继续"),
                el("@e2", "返回"),
            ),
            width = 1080,
            height = 2400,
            protected = true,
        )
        assertEquals(
            HighRiskCategory.PROTECTED_SCREEN,
            PhoneHighRiskBlacklist.matchProtectedScreen(protectedScreen, "继续")?.category,
        )
        assertNull(PhoneHighRiskBlacklist.matchProtectedScreen(protectedScreen, "返回"))

        val secretField = UiElement(
            ref = "@e1", role = "edit", name = "", centerX = 500, centerY = 500,
            bounds = listOf(100, 400, 900, 500), resourceId = null,
            clickable = true, editable = true, scrollable = false, secret = true,
        )
        assertEquals(
            HighRiskCategory.ACCOUNT_SECURITY,
            PhoneHighRiskBlacklist.matchSensitiveInput(secretField, snap(elements = listOf(secretField)))?.category,
        )

        val otpField = UiElement(
            ref = "@e2", role = "edit", name = "", centerX = 500, centerY = 500,
            bounds = listOf(100, 400, 900, 500), resourceId = "com.app:id/et_otp",
            clickable = true, editable = true, scrollable = false, placeholder = "请输入短信验证码",
        )
        assertEquals(
            HighRiskCategory.ACCOUNT_SECURITY,
            PhoneHighRiskBlacklist.matchSensitiveInput(otpField, snap(elements = listOf(otpField)))?.category,
        )
    }

    @Test
    fun checkOpenUrlBlocksDangerousSchemesAndSelfPackage() {
        val self = setOf("ai.walnut.app")
        for (bad in listOf("tel:110", "sms:10086", "smsto:10086", "package:com.example", "file:///sdcard/a", "content://sms", "intent:#Intent;end", "javascript:alert(1)", "https://example.com?p=ai.walnut.app")) {
            assertNotNull("Expected blocked URL: $bad", PhoneHighRiskBlacklist.checkOpenUrl(bad, self))
        }
        assertNull(PhoneHighRiskBlacklist.checkOpenUrl("https://www.deepseek.com", self))
        assertNull(PhoneHighRiskBlacklist.checkOpenUrl("amapuri://route/plan", self))
    }

    @Test
    fun sendConfirmationCapturesRecipientAndDetectsRecipientSwitch() {
        val guard = SessionSafetyGuard()
        val hit = Irreversible(IrrevAction.send, "发送")
        val chatA = snap(
            pkg = "com.tencent.mm",
            elements = listOf(
                el("@e1", "张三", role = "text", clickable = false, bounds = listOf(120, 40, 400, 110)),
                el("@e2", "明天老地方见", role = "edit", editable = true, bounds = listOf(50, 1800, 750, 1900)),
                el("@e3", "发送", bounds = listOf(800, 1800, 980, 1900)),
            ),
        )
        val summary = guard.buildConfirmSummary("微信", "com.tencent.mm", hit, chatA)
        assertTrue(summary.sentence.contains("张三"))
        assertTrue(summary.sentence.contains("明天老地方见"))

        val binding = guard.captureBinding("com.tencent.mm", hit, chatA)
        assertEquals(SessionSafetyGuard.VerifyResult.Ok, guard.verifyAfterApproval(binding, chatA))

        val chatB = snap(
            pkg = "com.tencent.mm",
            elements = listOf(
                el("@e1", "老板", role = "text", clickable = false, bounds = listOf(120, 40, 400, 110)),
                el("@e2", "明天老地方见", role = "edit", editable = true, bounds = listOf(50, 1800, 750, 1900)),
                el("@e3", "发送", bounds = listOf(800, 1800, 980, 1900)),
            ),
        )
        assertTrue(guard.verifyAfterApproval(binding, chatB) is SessionSafetyGuard.VerifyResult.Mismatch)
    }
}
