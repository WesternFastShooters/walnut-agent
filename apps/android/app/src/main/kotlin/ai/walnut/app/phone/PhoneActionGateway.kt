package ai.walnut.app.phone

import ai.walnut.app.phone.core.ActionResult
import ai.walnut.app.phone.core.ActionRisk
import ai.walnut.app.phone.core.AndroidShellSafetyPolicy
import ai.walnut.app.phone.core.ApprovalDecision
import ai.walnut.app.phone.core.AssessedRisk
import ai.walnut.app.phone.core.BlacklistHit
import ai.walnut.app.phone.core.DEFAULT_SWIPE_MS
import ai.walnut.app.phone.core.GateTarget
import ai.walnut.app.phone.core.Hant
import ai.walnut.app.phone.core.HighRiskCategory
import ai.walnut.app.phone.core.IrrevAction
import ai.walnut.app.phone.core.Irreversible
import ai.walnut.app.phone.core.IrreversibleDetector
import ai.walnut.app.phone.core.PhoneApprovalPolicy
import ai.walnut.app.phone.core.PhoneHighRiskBlacklist
import ai.walnut.app.phone.core.PhoneRiskJudge
import ai.walnut.app.phone.core.PhoneSecurityAudit
import ai.walnut.app.phone.core.PressKeys
import ai.walnut.app.phone.core.RunAttendance
import ai.walnut.app.phone.core.ScreenPort
import ai.walnut.app.phone.core.ScreenSnapshot
import ai.walnut.app.phone.core.SensitiveAppRegistry
import ai.walnut.app.phone.core.SessionSafetyGuard
import ai.walnut.app.phone.core.ShellVerdict
import ai.walnut.app.phone.core.TaskSafetyStore
import ai.walnut.app.phone.core.TreeAdequacy
import ai.walnut.app.phone.core.UiElement
import ai.walnut.app.phone.core.Verification
import ai.walnut.app.phone.core.VisibleText
import ai.walnut.app.phone.core.VisibleTextLine
import ai.walnut.app.phone.core.extractPayableAmount
import org.json.JSONObject

/**
 * 网关看到的一块后台虚拟屏会话。引擎用真实的 AndroidScreen 会话实现，JVM 单测用假屏实现，
 * 这样「每个写工具都过网关」「确认后漂移不执行」「type+submit 内容绑定」等接线逻辑可以直接单测。
 */
interface GatewaySession {
    val taskId: String
    val screen: ScreenPort
    val hasDisplay: Boolean
    val screenWidth: Int
    val screenHeight: Int
    val currentPkg: String?
    val currentAppLabel: String?
    val latestSnapshot: ScreenSnapshot?
    /** 模型看到的编号 → 元素。 */
    val latestIndexed: List<Pair<Int, UiElement>>
    val lastImageWidth: Int
    val lastImageHeight: Int
    /** 最近一次读屏得到的 OCR 行（0–999 坐标）。 */
    val latestOcr: List<VisibleTextLine>

    /** 成功执行后把新屏幕格式化给模型（引擎负责截图、推预览帧）。 */
    suspend fun render(snap: ScreenSnapshot, prefix: String, includeImage: Boolean = true): ToolOutput
}

/** phone_run 里不归网关管的步骤（打开应用、读屏、等待）由引擎提供。 */
class RunHooks(
    val open: suspend (JSONObject) -> ToolOutput,
    val read: suspend (JSONObject) -> ToolOutput,
    val wait: suspend (Long) -> ToolOutput,
)

/**
 * Phone Use 的统一安全网关：所有写类工具（tap / type / key / tap_xy / scroll / run / open / intent /
 * android_shell / clipboard / system_state 写操作）都先过 [checkWrite] 熔断，再按黑名单 → 三档审批决策：
 * - 禁止档（钱类、账号安全、系统授权、删数据、短信电话……）：不执行、不弹确认，引导 phone_handoff；
 * - 确认档（发送、提交、普通删除、shell）：弹单次确认，批准后再核对页面没漂移；
 * - 放行档：普通浏览导航。
 *
 * 熔断计数与「用户已拒绝」记忆存放在 [safety]（按 taskId），不随虚拟屏会话回收而清空。
 */
class PhoneActionGateway(
    private val gate: UserGate,
    private val ownPackages: Set<String>,
    private val isUnattended: () -> Boolean,
    val safety: TaskSafetyStore = TaskSafetyStore(),
) {
    /** 测试/诊断钩子：每次网关做出决定都会回调（工具名、决定）。 */
    @Volatile
    var onDecision: ((tool: String, decision: String) -> Unit)? = null

    sealed interface GateResult {
        data class Refuse(val output: ToolOutput) : GateResult
        data class Proceed(val binding: SessionSafetyGuard.ConfirmBinding?) : GateResult
    }

    // ---------------------------------------------------------------- 公共小工具

    fun attendance(args: JSONObject?): RunAttendance =
        if (args?.optBoolean("unattended", false) == true || isUnattended()) RunAttendance.Unattended else RunAttendance.Attended

    private fun audit(taskId: String, tool: String, pkg: String, decision: String, category: String, detail: String) {
        PhoneSecurityAudit.record(taskId, tool, pkg, decision, category, detail)
        onDecision?.invoke(tool, decision)
    }

    private fun refusal(msg: String) = ToolOutput(msg, isError = true, isSafetyRefusal = true)
    private fun error(msg: String) = ToolOutput(msg, isError = true)

    private fun refuse(taskId: String, tool: String, pkg: String, decision: String, category: String, detail: String, msg: String): ToolOutput {
        safety.of(taskId).breaker.recordSafetyRefusal()
        audit(taskId, tool, pkg, decision, category, detail)
        return refusal(msg)
    }

    /** 所有写类工具的统一入口：熔断检查。返回非空即拒绝。 */
    fun checkWrite(taskId: String, tool: String, pkg: String = ""): ToolOutput? {
        onDecision?.invoke(tool, "CHECK_WRITE")
        val msg = safety.of(taskId).breaker.checkBeforeWrite() ?: return null
        audit(taskId, tool, pkg, "CIRCUIT_BREAKER", "RUNAWAY", msg)
        return refusal(msg)
    }

    private fun allowed(taskId: String, tool: String) {
        safety.of(taskId).breaker.recordWriteAllowed()
        onDecision?.invoke(tool, "ALLOW")
    }

    fun clearTask(taskId: String?) = safety.clear(taskId)

    fun onUserHandoffContinue(taskId: String) = safety.of(taskId).breaker.resetAfterUserHandoff()

    private fun ownApp(screen: ScreenSnapshot?, targetPkg: String? = null): Boolean =
        (screen?.packageName != null && screen.packageName in ownPackages) || (targetPkg != null && targetPkg in ownPackages)

    private fun checkOwnApp(s: GatewaySession, screen: ScreenSnapshot?, tool: String): ToolOutput? {
        if (!ownApp(screen)) return null
        return refuse(
            s.taskId, tool, screen?.packageName.orEmpty(), "OWN_APP_BLOCKED", "SELF_PROTECTION", "禁止操控 Walnut 自身界面",
            "当前屏幕为 Walnut 自身界面，禁止自动操控。",
        )
    }

    private suspend fun peekOrNull(s: GatewaySession): ScreenSnapshot? = runCatching { s.screen.peek() }.getOrNull()

    // ---------------------------------------------------------------- 三档决策 + 确认

    /**
     * 中央决策。没有任何命中也要走一遍（计入写步数）。[pendingText] 非空表示 type+submit：
     * 确认框展示、批准绑定的都是即将输入的内容。
     */
    suspend fun gate(
        s: GatewaySession,
        tool: String,
        hit: Irreversible?,
        blacklistHit: BlacklistHit?,
        snap: ScreenSnapshot?,
        fresh: ScreenSnapshot?,
        attendance: RunAttendance,
        inBatch: Boolean = false,
        pendingText: String? = null,
    ): GateResult {
        val taskId = s.taskId
        val state = safety.of(taskId)
        val screen = fresh ?: snap
        val pkg = screen?.packageName?.takeIf { it.isNotBlank() } ?: s.currentPkg.orEmpty()
        val appLabel = s.currentAppLabel?.takeIf { it.isNotBlank() } ?: pkg
        val risk = PhoneRiskJudge.assess(hit, screen)
        return when (PhoneApprovalPolicy.decide(hit, risk, attendance, blacklistHit)) {
            ApprovalDecision.Allow -> {
                allowed(taskId, tool)
                GateResult.Proceed(null)
            }
            ApprovalDecision.DenyUnattended -> {
                val label = blacklistHit?.matched ?: hit?.matched ?: "高危操作"
                GateResult.Refuse(
                    refuse(
                        taskId, tool, pkg, "DENY_UNATTENDED", blacklistHit?.category?.name ?: hit?.action?.name ?: "UNATTENDED", label,
                        "【无人值守拦截】当前处于锁屏/无人值守状态，已自动拒绝高危或不可逆操作（$label）。请勿重试，直接向用户汇报并等待用户亲自处理。",
                    ),
                )
            }
            ApprovalDecision.ForbidHandoff -> {
                val effective = blacklistHit ?: BlacklistHit(
                    category = if (hit?.action == IrrevAction.pay) HighRiskCategory.MONEY_PAYMENT else HighRiskCategory.MONEY_ORDER,
                    matched = hit?.matched ?: "高危操作",
                    amount = extractPayableAmount(screen, hit?.matched),
                )
                GateResult.Refuse(
                    refuse(
                        taskId, tool, pkg, "FORBID_HANDOFF", effective.category.name, effective.matched,
                        PhoneHighRiskBlacklist.formatHandoffGuidance(effective, appLabel),
                    ),
                )
            }
            ApprovalDecision.Ask -> {
                val effective = hit ?: run {
                    allowed(taskId, tool)
                    return GateResult.Proceed(null)
                }
                if (inBatch) {
                    return GateResult.Refuse(
                        refuse(
                            taskId, tool, pkg, "BATCH_STOPPED", effective.action.name, effective.matched,
                            "批量步骤（phone_run）中遇到需确认操作（${effective.action.name}：${effective.matched}）已中止，请先核对当前屏幕后单独调用单步操作。",
                        ),
                    )
                }
                if (state.guard.isDeclined(effective.action, pkg)) {
                    return GateResult.Refuse(
                        refuse(
                            taskId, tool, pkg, "DECLINED_MEMORY", effective.action.name, effective.matched,
                            "本任务中用户已拒绝在 ${appLabel.ifBlank { "当前应用" }} 执行同类操作（${effective.action.name}），不再重复弹窗询问。",
                        ),
                    )
                }
                if (pendingText != null && pendingText.length > MAX_CONFIRM_TEXT) {
                    return GateResult.Refuse(
                        refuse(
                            taskId, tool, pkg, "CONTENT_TOO_LONG", effective.action.name, "len=${pendingText.length}",
                            "要发送的内容过长（${pendingText.length} 字，超过 $MAX_CONFIRM_TEXT 字），确认框无法完整展示，已拒绝。请拆短后再发。",
                        ),
                    )
                }
                val binding = state.guard.captureBinding(pkg, effective, screen, pendingText)
                if (pendingText == null &&
                    state.guard.consumeFollowUpGrant(effective.action, pkg, effective.matched, screen)
                ) {
                    val freshAfter = peekOrNull(s)
                    when (val v = state.guard.verifyAfterApproval(binding, freshAfter)) {
                        SessionSafetyGuard.VerifyResult.Ok -> {
                            audit(taskId, tool, pkg, "CONFIRM_ALLOW_FOLLOWUP", effective.action.name, "secondary dialog: ${effective.matched}")
                            allowed(taskId, tool)
                            return GateResult.Proceed(binding)
                        }
                        SessionSafetyGuard.VerifyResult.PaymentDetected -> return GateResult.Refuse(
                            refuse(
                                taskId, tool, pkg, "DRIFT_PAYMENT", effective.action.name, effective.matched,
                                "页面已进入支付/安全保护环节，不能由 AI 自动点击。请调用 phone_handoff 交给用户亲手完成。",
                            ),
                        )
                        is SessionSafetyGuard.VerifyResult.Mismatch -> Unit // 回退走正常确认弹窗
                    }
                }
                val summary = state.guard.buildConfirmSummary(appLabel, pkg, effective, screen, pendingText)
                val decision = gate.confirm(
                    ConfirmRequest(
                        sentence = summary.sentence,
                        target = summary.target,
                        appLabel = appLabel,
                        packageName = pkg,
                        firstInApp = false,
                        taskId = taskId,
                    ),
                )
                when (decision) {
                    Decision.DENY -> {
                        state.guard.recordDeclined(effective.action, pkg)
                        GateResult.Refuse(
                            refuse(
                                taskId, tool, pkg, "CONFIRM_DENY", effective.action.name, summary.sentence,
                                "用户拒绝了本次敏感操作（${effective.action.name}：${effective.matched}），本任务内同类操作不再重复询问。",
                            ),
                        )
                    }
                    Decision.TIMEOUT -> {
                        audit(taskId, tool, pkg, "CONFIRM_TIMEOUT", effective.action.name, summary.sentence)
                        GateResult.Refuse(refusal("等待用户确认超时，本次敏感操作（${effective.matched}）未执行。"))
                    }
                    Decision.STOP -> {
                        audit(taskId, tool, pkg, "CONFIRM_STOP", effective.action.name, summary.sentence)
                        GateResult.Refuse(refusal("任务已停止，本次敏感操作（${effective.matched}）未执行。"))
                    }
                    Decision.ALLOW -> {
                        val freshAfter = peekOrNull(s)
                        when (val v = state.guard.verifyAfterApproval(binding, freshAfter)) {
                            SessionSafetyGuard.VerifyResult.Ok -> {
                                state.guard.recordFollowUpGrant(effective.action, pkg)
                                audit(taskId, tool, pkg, "CONFIRM_ALLOW", effective.action.name, summary.sentence)
                                allowed(taskId, tool)
                                GateResult.Proceed(binding)
                            }
                            SessionSafetyGuard.VerifyResult.PaymentDetected -> GateResult.Refuse(
                                refuse(
                                    taskId, tool, pkg, "DRIFT_PAYMENT", effective.action.name, summary.sentence,
                                    "确认期间页面已进入支付/安全保护环节，不能由 AI 自动点击。请调用 phone_handoff 交给用户亲手完成。",
                                ),
                            )
                            is SessionSafetyGuard.VerifyResult.Mismatch -> GateResult.Refuse(
                                refuse(
                                    taskId, tool, pkg, "DRIFT_MISMATCH", effective.action.name, v.reason,
                                    "确认期间页面已变化（${v.reason}），本次授权已作废且未执行操作。请先 phone_screen 重新核对当前页面。",
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 屏幕工具

    suspend fun tap(s: GatewaySession, args: JSONObject, inBatch: Boolean = false): ToolOutput {
        if (!s.hasDisplay) return error("还没有打开任何后台应用，请先 phone_open。")
        val target = resolveIndexedTarget(s, args)
            ?: return error("找不到要点击的元素（id 或 text 未命中，可能页面已变化）。请先 phone_screen 重新读取。")
        checkWrite(s.taskId, PhoneToolCatalog.TAP, s.currentPkg.orEmpty())?.let { return it }
        val snap = s.latestSnapshot ?: s.screen.snapshot()
        val fresh = peekOrNull(s)
        val screenForCheck = fresh ?: snap
        checkOwnApp(s, screenForCheck, PhoneToolCatalog.TAP)?.let { return it }

        val detectorArgs = JSONObject().apply {
            put("ref", target.ref)
            put("snapshotId", snap.snapshotId)
            if (target.name.isNotBlank()) put("target", target.name)
        }
        val hit = IrreversibleDetector.classify(GateTarget.Tap, detectorArgs, snap, fresh)
        // 输入框里的文字是用户/AI 写的内容，不是按钮文案，不参与黑名单（点输入框只是聚焦）
        var candidates = if (target.editable) emptyList() else collectContainerTexts(target, screenForCheck)
        var checkScreen = screenForCheck
        val poor = treePoor(screenForCheck)
        if (candidates.isEmpty() && !target.editable) {
            // 无名控件（图标/画布按钮）：补上它范围内的 OCR 文字一起过黑名单；树差或敏感场景才现读 OCR
            val sensitive = poor || SensitiveAppRegistry.classify(screenForCheck.packageName) != null ||
                PhoneHighRiskBlacklist.moneyContext(screenForCheck)
            val ocr = ocrLines(s, fresh = sensitive)
            candidates = ocrInside(ocr, target.bounds)
            checkScreen = withOcr(screenForCheck, ocr)
        }
        val black = PhoneHighRiskBlacklist.matchScreenAction(hit, candidates, target.resourceId, checkScreen, target)
            ?: if (candidates.isEmpty() && poor && !target.editable) {
                PhoneHighRiskBlacklist.failClosedUnreadableTap(checkScreen, hasReadableTarget = false, treePoor = true, nearbyText = null)
            } else null
        when (val g = gate(s, PhoneToolCatalog.TAP, hit, black, snap, fresh, attendance(args), inBatch)) {
            is GateResult.Refuse -> return g.output
            is GateResult.Proceed -> Unit
        }

        val res = if (args.optBoolean("long", false)) {
            s.screen.gesture(listOf(listOf(target.centerX to target.centerY, target.centerX to target.centerY)), durationMs = 650L)
        } else {
            s.screen.tapRef(target.ref, snap.snapshotId)
        }
        if (res is ActionResult.Failed) {
            if (res.reason == "ref_expired") {
                val updated = s.screen.snapshot()
                return s.render(updated, "页面刚刚刷新，原元素编号已过期；请按下方新屏幕编号操作", includeImage = false)
                    .let { ToolOutput(it.text, isError = true) }
            }
            return error("点击失败：${res.reason}${res.hint?.let { "（$it）" }.orEmpty()}")
        }
        return s.render(s.screen.snapshot(), actionSummary("已点击「${target.name.ifBlank { target.ref }}」", res))
    }

    suspend fun type(s: GatewaySession, args: JSONObject, inBatch: Boolean = false): ToolOutput {
        if (!s.hasDisplay) return error("还没有打开任何后台应用，请先 phone_open。")
        val text = if (args.has("text") && !args.isNull("text")) args.optString("text", "")
        else return error("phone_type 需要提供 text 参数。")
        val submit = args.optBoolean("submit", false)
        val hasTarget = args.has("id") || args.has("target_text")
        val target = if (hasTarget) {
            resolveIndexedTarget(
                s,
                JSONObject().apply {
                    if (args.has("id")) put("id", args.opt("id"))
                    if (args.has("target_text")) put("text", args.opt("target_text"))
                },
            )
        } else {
            s.latestSnapshot?.elements?.firstOrNull { it.focused && it.editable }
        }
        if (hasTarget && target == null) return error("找不到指定输入框，请先 phone_screen 确认最新编号。")

        val tool = PhoneToolCatalog.TYPE
        checkWrite(s.taskId, tool, s.currentPkg.orEmpty())?.let { return it }
        val snap = s.latestSnapshot ?: s.screen.snapshot()
        val fresh = peekOrNull(s)
        val screenForCheck = fresh ?: snap
        checkOwnApp(s, screenForCheck, tool)?.let { return it }
        val pkg = screenForCheck.packageName ?: s.currentPkg.orEmpty()
        PhoneHighRiskBlacklist.matchSensitiveInput(target, screenForCheck)?.let { h ->
            return refuse(s.taskId, tool, pkg, "FORBID_HANDOFF", h.category.name, h.matched, PhoneHighRiskBlacklist.formatHandoffGuidance(h, s.currentAppLabel))
        }
        PhoneHighRiskBlacklist.matchProtectedScreen(screenForCheck, target?.name)?.let { h ->
            return refuse(s.taskId, tool, pkg, "FORBID_HANDOFF", h.category.name, h.matched, PhoneHighRiskBlacklist.formatHandoffGuidance(h, s.currentAppLabel))
        }

        var binding: SessionSafetyGuard.ConfirmBinding? = null
        if (submit) {
            val detectorArgs = JSONObject().apply {
                put("pressEnter", true)
                target?.let {
                    put("ref", it.ref)
                    put("snapshotId", snap.snapshotId)
                }
            }
            val rawHit = IrreversibleDetector.classify(GateTarget.Enter, detectorArgs, snap, fresh)
            // 「回车:旧草稿」会把输入框旧内容带进确认句与黑名单；换成中性标签，内容统一用即将输入的 text 展示
            val hit = rawHit?.let { if (it.matched.startsWith("回车:")) it.copy(matched = "回车:输入框") else it }
            val fieldTexts = if (target == null || target.editable) emptyList() else listOf(target.name)
            val black = PhoneHighRiskBlacklist.matchScreenAction(hit, fieldTexts, target?.resourceId, screenForCheck, target)
            when (val g = gate(s, tool, hit, black, snap, fresh, attendance(args), inBatch, pendingText = if (hit != null) text else null)) {
                is GateResult.Refuse -> return g.output
                is GateResult.Proceed -> binding = g.binding
            }
        } else {
            when (val g = gate(s, tool, null, null, snap, fresh, attendance(args), inBatch)) {
                is GateResult.Refuse -> return g.output
                is GateResult.Proceed -> Unit
            }
        }

        val typeRes = if (text.isEmpty()) {
            s.screen.clearText(target?.ref, target?.let { snap.snapshotId })
        } else {
            s.screen.typeText(target?.ref, target?.let { snap.snapshotId }, text)
        }
        if (typeRes is ActionResult.Failed) {
            return error("输入失败：${typeRes.reason}${typeRes.hint?.let { "（$it）" }.orEmpty()}")
        }

        var submitNote = ""
        if (submit) {
            // 回读校验：输入框里的内容必须和用户批准的一致，才按回车
            val b = binding
            if (b != null && b.contentPending) {
                val after = peekOrNull(s)
                val guard = safety.of(s.taskId).guard
                var v = guard.verifyTypedContent(b, after, target?.ref)
                val fieldUnreadable = after != null && after.elements.none { it.editable && !it.secret }
                if (v is SessionSafetyGuard.VerifyResult.Mismatch && fieldUnreadable &&
                    (typeRes as? ActionResult.Ok)?.verification == Verification.MATCH
                ) {
                    v = SessionSafetyGuard.VerifyResult.Ok
                }
                if (v is SessionSafetyGuard.VerifyResult.Mismatch) {
                    return refuse(
                        s.taskId, tool, pkg, "CONTENT_MISMATCH", IrrevAction.send.name, v.reason,
                        "已输入但**未发送**：${v.reason}。为防止发出与你批准不一致的内容，已取消回车提交。请 phone_screen 核对输入框后，改用 phone_tap 点击发送按钮（会再次确认）。",
                    )
                }
            }
            val enterRes = s.screen.pressKey(KEYCODE_ENTER)
            submitNote = if (enterRes is ActionResult.Failed) "（回车提交失败：${enterRes.reason}）" else "并已提交"
        }

        val verifyTag = when ((typeRes as? ActionResult.Ok)?.verification) {
            Verification.MATCH -> "校验一致"
            Verification.MISMATCH -> "回读不完全一致，请看新屏幕确认"
            Verification.UNKNOWN -> "已发送输入"
            null -> "完成"
        }
        return s.render(s.screen.snapshot(), "输入结果（$verifyTag$submitNote）")
    }

    suspend fun scroll(s: GatewaySession, args: JSONObject, inBatch: Boolean = false): ToolOutput {
        if (!s.hasDisplay) return error("还没有打开任何后台应用，请先 phone_open。")
        val tool = PhoneToolCatalog.SCROLL
        checkWrite(s.taskId, tool, s.currentPkg.orEmpty())?.let { return it }
        val dir = args.optString("direction", "down").trim().lowercase()
        if (dir !in setOf("up", "down", "left", "right")) return error("direction 仅支持 up / down / left / right。")
        val snap = s.latestSnapshot ?: s.screen.snapshot()
        val fresh = peekOrNull(s)
        val screenForCheck = fresh ?: snap
        checkOwnApp(s, screenForCheck, tool)?.let { return it }
        PhoneHighRiskBlacklist.matchProtectedScreen(screenForCheck)?.let { h ->
            return refuse(s.taskId, tool, screenForCheck.packageName ?: s.currentPkg.orEmpty(), "FORBID_HANDOFF", h.category.name, h.matched,
                PhoneHighRiskBlacklist.formatHandoffGuidance(h, s.currentAppLabel))
        }
        val w = s.screenWidth.coerceAtLeast(100)
        val h = s.screenHeight.coerceAtLeast(100)
        val horizontal = dir == "left" || dir == "right"
        val (x1, x2) = if (dir == "left") w * 4 / 5 to w / 5 else w / 5 to w * 4 / 5
        val y = h / 2
        if (horizontal) {
            // 左右滑和 tap_xy 的 swipe 同一套判定：列表行上的横滑可能是「滑动删除/归档」
            val detectorArgs = JSONObject().apply {
                put("startX", norm(x1, w)); put("startY", norm(y, h))
                put("endX", norm(x2, w)); put("endY", norm(y, h))
            }
            val hit = IrreversibleDetector.classify(GateTarget.Swipe, detectorArgs, snap, fresh)
            val black = PhoneHighRiskBlacklist.matchScreenAction(hit, emptyList(), null, screenForCheck)
            when (val g = gate(s, tool, hit, black, snap, fresh, attendance(args), inBatch)) {
                is GateResult.Refuse -> return g.output
                is GateResult.Proceed -> Unit
            }
        } else {
            when (val g = gate(s, tool, null, null, snap, fresh, attendance(args), inBatch)) {
                is GateResult.Refuse -> return g.output
                is GateResult.Proceed -> Unit
            }
        }
        val target = if (args.has("id") || args.has("text")) resolveIndexedTarget(s, args) else null
        val res = when (dir) {
            "down" -> s.screen.scroll(target?.ref, target?.let { snap.snapshotId }, down = true)
            "up" -> s.screen.scroll(target?.ref, target?.let { snap.snapshotId }, down = false)
            else -> s.screen.swipe(x1, y, x2, y, DEFAULT_SWIPE_MS)
        }
        if (res is ActionResult.Failed) return error("滚动失败：${res.reason}")
        return s.render(s.screen.snapshot(), "已向 $dir 滚动")
    }

    suspend fun key(s: GatewaySession, args: JSONObject, inBatch: Boolean = false): ToolOutput {
        if (!s.hasDisplay) return error("还没有打开任何后台应用，请先 phone_open。")
        val tool = PhoneToolCatalog.KEY
        val keyName = args.optString("key", "").trim()
        val lower = keyName.lowercase()
        if (lower in setOf("recents", "notifications")) {
            // 这两个键作用于整台手机（主屏任务列表/通知栏），可能暴露通知里的验证码
            return refuse(s.taskId, tool, s.currentPkg.orEmpty(), "KEY_BLOCKED", "SYSTEM_KEY", lower,
                "后台虚拟屏不支持 $lower 键（会作用到用户主屏并可能暴露通知内容），已拒绝。")
        }
        val code: Int? = when (lower) {
            "back" -> KEYCODE_BACK
            "home" -> KEYCODE_HOME
            "" -> null
            else -> PressKeys.resolve(canonicalPressKeyName(keyName))
        }
        if (lower.isNotEmpty() && code == null) return error("不支持的按键：$keyName")
        checkWrite(s.taskId, tool, s.currentPkg.orEmpty())?.let { return it }
        val snap = s.latestSnapshot ?: s.screen.snapshot()
        val fresh = peekOrNull(s)
        val screenForCheck = fresh ?: snap
        checkOwnApp(s, screenForCheck, tool)?.let { return it }

        var hit: Irreversible? = null
        var black: BlacklistHit? = null
        if (code != null && lower != "back" && lower != "home") {
            val detectorArgs = JSONObject().put("key", canonicalPressKeyName(keyName))
            val focused = screenForCheck.elements.firstOrNull { it.focused }
            hit = if (IrreversibleDetector.needsCheck(GateTarget.Key, detectorArgs)) {
                IrreversibleDetector.classify(GateTarget.Key, detectorArgs, snap, fresh)
                    ?.let { if (it.matched.startsWith("回车:") || it.matched.startsWith("空格:")) it.copy(matched = it.matched.substringBefore(':') + ":输入框") else it }
            } else null
            val focusTexts = if (focused == null || focused.editable) emptyList() else listOf(focused.name)
            black = PhoneHighRiskBlacklist.matchScreenAction(hit, focusTexts, focused?.resourceId, screenForCheck, focused)
        }
        when (val g = gate(s, tool, hit, black, snap, fresh, attendance(args), inBatch)) {
            is GateResult.Refuse -> return g.output
            is GateResult.Proceed -> Unit
        }
        val res = when {
            code == null -> return error("phone_key 需要 key 参数。")
            lower == "back" -> s.screen.back()
            else -> s.screen.pressKey(code)
        }
        if (res is ActionResult.Failed) return error("按键失败：${res.reason}")
        return s.render(s.screen.snapshot(), "已按下 $keyName")
    }

    suspend fun tapXy(s: GatewaySession, args: JSONObject): ToolOutput {
        if (!s.hasDisplay) return error("还没有打开任何后台应用，请先 phone_open。")
        val tool = PhoneToolCatalog.TAP_XY
        val rawX = args.optDouble("x", Double.NaN)
        val rawY = args.optDouble("y", Double.NaN)
        if (rawX.isNaN() || rawY.isNaN()) return error("tap_xy 需要有效的 x 和 y 像素坐标。")
        val action = args.optString("action", "tap").trim().lowercase()
        if (action !in setOf("tap", "long", "swipe")) return error("不支持的 action：$action")
        val (px, py) = scaleToDisplay(s, rawX, rawY)
        var px2 = 0
        var py2 = 0
        if (action == "swipe") {
            val rawX2 = args.optDouble("x2", Double.NaN)
            val rawY2 = args.optDouble("y2", Double.NaN)
            if (rawX2.isNaN() || rawY2.isNaN()) return error("swipe 需要 x2 和 y2 终点坐标。")
            scaleToDisplay(s, rawX2, rawY2).let { px2 = it.first; py2 = it.second }
        }

        checkWrite(s.taskId, tool, s.currentPkg.orEmpty())?.let { return it }
        val snap = s.latestSnapshot ?: s.screen.snapshot()
        val fresh = peekOrNull(s)
        val screenForCheck = fresh ?: snap
        checkOwnApp(s, screenForCheck, tool)?.let { return it }
        val w = s.screenWidth
        val h = s.screenHeight
        val normX = norm(px, w)
        val normY = norm(py, h)

        val hit: Irreversible?
        val black: BlacklistHit?
        if (action == "swipe") {
            val detectorArgs = JSONObject().apply {
                put("startX", normX); put("startY", normY)
                put("endX", norm(px2, w)); put("endY", norm(py2, h))
            }
            hit = IrreversibleDetector.classify(GateTarget.Swipe, detectorArgs, snap, fresh)
            black = PhoneHighRiskBlacklist.matchScreenAction(hit, emptyList(), null, screenForCheck)
        } else {
            val elemUnder = elementAt(screenForCheck, normX, normY)
            val treeTexts = collectContainerTexts(elemUnder, screenForCheck)
            val poor = treePoor(screenForCheck)
            // OCR 坐标点击：点击点附近的 OCR 文字也作为黑名单输入；OCR 行同时并入检查用屏幕，用于金额/支付页判断
            val ocr = ocrLines(s, fresh = treeTexts.isEmpty() || poor)
            val near = nearbyOcr(ocr, normX, normY)
            val checkScreen = withOcr(screenForCheck, ocr)
            val candidates = (treeTexts + near).distinct()
            val detectorArgs = JSONObject().put("x", normX).put("y", normY)
            hit = IrreversibleDetector.classify(GateTarget.Tap, detectorArgs, checkScreen, checkScreen)
            black = PhoneHighRiskBlacklist.matchScreenAction(hit, candidates, elemUnder?.resourceId, checkScreen, elemUnder)
                ?: PhoneHighRiskBlacklist.failClosedUnreadableTap(
                    checkScreen,
                    hasReadableTarget = treeTexts.isNotEmpty() || near.isNotEmpty() && !poor || (elemUnder != null && !poor),
                    treePoor = poor,
                    nearbyText = near.firstOrNull(),
                )
        }
        when (val g = gate(s, tool, hit, black, snap, fresh, attendance(args), inBatch = false)) {
            is GateResult.Refuse -> return g.output
            is GateResult.Proceed -> Unit
        }
        val res = when (action) {
            "tap" -> s.screen.tapXY(px, py)
            "long" -> s.screen.gesture(listOf(listOf(px to py, px to py)), 650L)
            else -> s.screen.swipe(px, py, px2, py2, args.optLong("duration_ms", DEFAULT_SWIPE_MS).coerceIn(100L, 2_000L))
        }
        if (res is ActionResult.Failed) return error("坐标操作失败：${res.reason}")
        return s.render(s.screen.snapshot(), actionSummary("已在 ($px,$py) 执行 $action", res))
    }

    suspend fun run(s: GatewaySession, args: JSONObject, hooks: RunHooks): ToolOutput {
        val steps = args.optJSONArray("steps") ?: return error("phone_run 目前仅支持传入 steps 步骤数组。")
        checkWrite(s.taskId, PhoneToolCatalog.RUN, s.currentPkg.orEmpty())?.let { return it }
        val log = ArrayList<String>()
        val parentUnattended = args.optBoolean("unattended", false)
        val maxSteps = steps.length().coerceAtMost(30)
        for (i in 0 until maxSteps) {
            val st = steps.optJSONObject(i) ?: continue
            if (parentUnattended && !st.has("unattended")) st.put("unattended", true)
            val doOp = st.optString("do", "").trim().lowercase()
            val optional = st.optBoolean("optional", false)
            val stepRes: ToolOutput = when (doOp) {
                "open" -> hooks.open(st)
                "read" -> hooks.read(st)
                "tap" -> tap(s, stepTapArgs(st), inBatch = true)
                "type" -> type(s, stepTypeArgs(st), inBatch = true)
                "scroll" -> scroll(
                    s,
                    JSONObject().put("direction", st.optString("dir", st.optString("direction", "down")))
                        .apply { if (st.optBoolean("unattended", false)) put("unattended", true) },
                    inBatch = true,
                )
                "key" -> key(s, st, inBatch = true)
                "wait" -> hooks.wait(st.optLong("timeout_ms", 2000L).coerceIn(100L, 15_000L))
                else -> error("不支持的步骤：$doOp")
            }
            // optional 只能跳过「找不到目标」之类的普通失败，绝不能跳过安全拒绝
            if (stepRes.isError && (stepRes.isSafetyRefusal || !optional)) {
                return ToolOutput(
                    "第 ${i + 1} 步 ($doOp) 失败：${stepRes.text}\n${log.joinToString("\n")}",
                    isError = true,
                    image = stepRes.image,
                    imageMime = stepRes.imageMime,
                    isSafetyRefusal = stepRes.isSafetyRefusal,
                )
            }
            log += "Step ${i + 1} ($doOp): ok"
        }
        return s.render(s.screen.snapshot(), "批量步骤执行完成（$maxSteps 步）")
    }

    // ---------------------------------------------------------------- 非屏幕工具的闸门

    /** phone_open：熔断、链接协议、自身应用、无人值守时禁止打开敏感应用/链接。 */
    fun gateOpen(taskId: String, targetPkg: String?, url: String?, args: JSONObject): ToolOutput? {
        val tool = PhoneToolCatalog.OPEN
        checkWrite(taskId, tool, targetPkg.orEmpty())?.let { return it }
        if (!url.isNullOrBlank()) {
            PhoneHighRiskBlacklist.checkOpenUrl(url, ownPackages)?.let { msg ->
                return refuse(taskId, tool, "", "URL_BLOCKED", "LINK_POLICY", url, msg)
            }
        }
        if (ownApp(null, targetPkg)) {
            return refuse(taskId, tool, targetPkg.orEmpty(), "OWN_APP_BLOCKED", "SELF_PROTECTION", "open self",
                "禁止在后台虚拟屏打开 Walnut 自身，请直接回复或操作目标应用。")
        }
        if (attendance(args) == RunAttendance.Unattended) {
            val zone = SensitiveAppRegistry.classify(targetPkg)
            if (!url.isNullOrBlank() || zone != null) {
                return refuse(taskId, tool, targetPkg.orEmpty(), "DENY_UNATTENDED", zone?.name ?: "LINK", url ?: targetPkg.orEmpty(),
                    "当前处于锁屏/无人值守状态，禁止打开敏感应用（短信、电话、相册、文件、设置、应用商店、银行支付）或外部链接。")
            }
        }
        allowed(taskId, tool)
        return null
    }

    /** phone_intent：熔断、无人值守、系统分享必须单次确认且展示完整文本。 */
    fun gateIntent(taskId: String, spec: IntentSpec, args: JSONObject): ToolOutput? {
        val tool = PhoneToolCatalog.INTENT
        checkWrite(taskId, tool)?.let { return it }
        if (attendance(args) == RunAttendance.Unattended &&
            spec !is IntentSpec.Navigate && spec !is IntentSpec.Alarm && spec !is IntentSpec.Timer
        ) {
            return refuse(taskId, tool, "", "DENY_UNATTENDED", "INTENT", spec.javaClass.simpleName,
                "当前处于锁屏/无人值守状态，禁止通过系统意图外发内容或打开敏感页面。")
        }
        if (spec is IntentSpec.Share) {
            val targetName = spec.app ?: "系统分享面板"
            if (spec.text.length > MAX_CONFIRM_TEXT) {
                return refuse(taskId, tool, "", "SHARE_TOO_LONG", "EXTERNAL_SHARE", "len=${spec.text.length}",
                    "分享内容过长（${spec.text.length} 字，超过 $MAX_CONFIRM_TEXT 字），确认框无法完整展示，已拒绝。")
            }
            val full = PhoneSecurityAudit.redactForPreview(spec.text)
            val decision = gate.confirm(
                ConfirmRequest(
                    sentence = "将在「$targetName」发起系统分享，完整内容：$full",
                    target = targetName,
                    appLabel = targetName,
                    packageName = "",
                    taskId = taskId,
                ),
            )
            if (decision != Decision.ALLOW) {
                if (decision == Decision.DENY) safety.of(taskId).breaker.recordSafetyRefusal()
                audit(taskId, tool, "", "SHARE_${decision.name}", "EXTERNAL_SHARE", "$targetName: $full")
                return refusal("用户取消或未授权本次分享操作。")
            }
            audit(taskId, tool, "", "SHARE_ALLOW", "EXTERNAL_SHARE", "$targetName: $full")
        }
        allowed(taskId, tool)
        return null
    }

    /** android_shell：只读白名单 → 无人值守拒绝 → 用户单次确认。 */
    fun gateShell(taskId: String, cmd: String, args: JSONObject): ToolOutput? {
        val tool = PhoneToolCatalog.ANDROID_SHELL
        val pkg = "com.android.shell"
        checkWrite(taskId, tool, pkg)?.let { return it }
        when (val verdict = AndroidShellSafetyPolicy.evaluate(cmd)) {
            is ShellVerdict.Blocked -> return refuse(
                taskId, tool, pkg, "SHELL_BLOCKED", verdict.category.name, "${verdict.reason} | cmd=$cmd",
                "【Shell 白名单拦截】${verdict.category.displayName}：${verdict.reason}。android_shell 只允许单条只读查询命令" +
                    "（getprop / dumpsys / pm list / settings get / ls / cat /proc 等），不可通过弹窗放行，请勿重试或换写法绕过。",
            )
            ShellVerdict.RequireConfirm -> Unit
        }
        val decision = PhoneApprovalPolicy.decide(null, AssessedRisk(ActionRisk.Irreversible, explicitAsk = true), attendance(args))
        if (decision == ApprovalDecision.DenyUnattended) {
            return refuse(taskId, tool, pkg, "DENY_UNATTENDED", "SHELL", cmd, "当前处于无人值守/锁屏状态，禁止执行 Android Shell 命令。")
        }
        val d = gate.confirm(
            ConfirmRequest(
                sentence = "执行 Android Shell 只读命令：$cmd",
                target = cmd.take(80),
                appLabel = "Android Shell",
                packageName = pkg,
                taskId = taskId,
            ),
        )
        if (d != Decision.ALLOW) {
            if (d == Decision.DENY) safety.of(taskId).breaker.recordSafetyRefusal()
            audit(taskId, tool, pkg, "SHELL_${d.name}", "SHELL", cmd)
            return refusal(
                when (d) {
                    Decision.DENY -> "用户拒绝执行该 Shell 命令。"
                    Decision.TIMEOUT -> "等待用户确认超时，未执行该 Shell 命令。"
                    else -> "任务已停止，未执行该 Shell 命令。"
                },
            )
        }
        audit(taskId, tool, pkg, "SHELL_ALLOW", "SHELL", cmd)
        allowed(taskId, tool)
        return null
    }

    /** phone_clipboard：读写都要用户确认，锁屏/无人值守一律拒绝。 */
    fun gateClipboard(taskId: String, setText: String?, get: Boolean, args: JSONObject): ToolOutput? {
        val tool = PhoneToolCatalog.CLIPBOARD
        if (setText == null && !get) return null
        if (setText != null) checkWrite(taskId, tool)?.let { return it }
        if (attendance(args) == RunAttendance.Unattended) {
            return refuse(taskId, tool, "", "DENY_UNATTENDED", "CLIPBOARD", if (setText != null) "set" else "get",
                "当前处于锁屏/无人值守状态，禁止读写剪贴板。")
        }
        val sentence = if (setText != null) {
            val preview = PhoneSecurityAudit.redactForPreview(setText)
            val shown = if (preview.length <= MAX_CONFIRM_TEXT) preview else preview.take(MAX_CONFIRM_TEXT) + "…（共 ${setText.length} 字）"
            "将写入剪贴板：$shown"
        } else {
            "将读取剪贴板内容交给 AI（可能包含验证码、密码、地址等隐私）"
        }
        val d = gate.confirm(ConfirmRequest(sentence = sentence, target = "剪贴板", appLabel = "剪贴板", packageName = "", taskId = taskId))
        if (d != Decision.ALLOW) {
            if (d == Decision.DENY) safety.of(taskId).breaker.recordSafetyRefusal()
            audit(taskId, tool, "", "CLIPBOARD_${d.name}", "PRIVACY", sentence)
            return refusal("用户未授权本次剪贴板${if (setText != null) "写入" else "读取"}。")
        }
        audit(taskId, tool, "", "CLIPBOARD_ALLOW", "PRIVACY", sentence)
        if (setText != null) allowed(taskId, tool)
        return null
    }

    /**
     * 原生工具：锁屏/无人值守时敏感读取（短信、相册、定位、通讯录）降级拒绝；
     * system_state 的写操作（set_dnd 需确认、open_settings）计入熔断且锁屏拒绝。
     */
    fun gateNative(taskId: String, tool: String, args: JSONObject): ToolOutput? {
        val unattended = attendance(args) == RunAttendance.Unattended
        when (tool) {
            "sms_list", "photos_recent", "photo_view", "location", "contacts_search", "call_log" -> {
                if (unattended) {
                    return refuse(taskId, tool, "", "DENY_UNATTENDED", "PRIVACY_READ", tool,
                        "当前处于锁屏/无人值守状态，禁止读取短信、通话记录、相册、定位或通讯录等隐私数据。请等用户解锁后再试。")
                }
            }
            "system_state" -> {
                val action = args.optString("action", "get").trim().lowercase().ifEmpty { "get" }
                if (action == "get") return null
                checkWrite(taskId, tool)?.let { return it }
                if (unattended) {
                    return refuse(taskId, tool, "", "DENY_UNATTENDED", "SYSTEM_STATE", action, "当前处于锁屏/无人值守状态，禁止修改系统状态或打开设置页。")
                }
                if (action == "set_dnd") {
                    val on = args.optBoolean("dnd_enabled", true)
                    val d = gate.confirm(
                        ConfirmRequest(
                            sentence = "将把系统勿扰模式${if (on) "开启（可能屏蔽银行、验证码等提醒）" else "关闭"}",
                            target = "勿扰模式",
                            appLabel = "系统设置",
                            packageName = "com.android.settings",
                            taskId = taskId,
                        ),
                    )
                    if (d != Decision.ALLOW) {
                        if (d == Decision.DENY) safety.of(taskId).breaker.recordSafetyRefusal()
                        audit(taskId, tool, "", "DND_${d.name}", "SYSTEM_STATE", "set_dnd=$on")
                        return refusal("用户未授权修改勿扰模式。")
                    }
                    audit(taskId, tool, "", "DND_ALLOW", "SYSTEM_STATE", "set_dnd=$on")
                }
                allowed(taskId, tool)
            }
        }
        return null
    }

    // ---------------------------------------------------------------- 辅助

    internal fun resolveIndexedTarget(s: GatewaySession, args: JSONObject): UiElement? {
        val id = if (args.has("id") && !args.isNull("id")) args.optInt("id", -1) else -1
        if (id > 0) s.latestIndexed.firstOrNull { it.first == id }?.let { return it.second }
        val text = args.optString("text", "").trim()
        if (text.isNotEmpty()) {
            val snap = s.latestSnapshot
            if (snap != null) {
                val folded = Hant.fold(text).lowercase()
                snap.elements.firstOrNull { Hant.fold(it.name).trim().equals(folded, ignoreCase = true) }?.let { return it }
                snap.elements.firstOrNull { Hant.fold(it.name).lowercase().contains(folded) }?.let { return it }
            }
        }
        return null
    }

    private fun stepTapArgs(step: JSONObject): JSONObject {
        val on = step.optJSONObject("on")
        return JSONObject().apply {
            if (step.optBoolean("long", false)) put("long", true)
            if (step.optBoolean("unattended", false)) put("unattended", true)
            if (on != null) {
                if (on.has("id")) put("id", on.opt("id"))
                if (on.has("text")) put("text", on.opt("text"))
                if (on.has("desc")) put("text", on.opt("desc"))
            }
        }
    }

    private fun stepTypeArgs(step: JSONObject): JSONObject {
        val on = step.optJSONObject("on")
        return JSONObject().apply {
            put("text", step.optString("text", ""))
            if (step.optBoolean("submit", false)) put("submit", true)
            if (step.optBoolean("unattended", false)) put("unattended", true)
            if (on != null) {
                if (on.has("id")) put("id", on.opt("id"))
                if (on.has("text")) put("target_text", on.opt("text"))
            }
        }
    }

    private fun collectContainerTexts(primary: UiElement?, screen: ScreenSnapshot?): List<String> {
        primary ?: return emptyList()
        if (primary.name.isNotBlank() || screen == null || primary.bounds.size != 4) {
            return listOfNotNull(primary.name.takeIf { it.isNotBlank() })
        }
        val pb = primary.bounds
        return screen.elements.asSequence()
            .filter { e ->
                e !== primary && e.name.isNotBlank() && e.bounds.size == 4 &&
                    e.bounds[0] >= pb[0] && e.bounds[1] >= pb[1] && e.bounds[2] <= pb[2] && e.bounds[3] <= pb[3]
            }
            .map { it.name.trim() }
            .distinct()
            .take(6)
            .toList()
    }

    private fun elementAt(screen: ScreenSnapshot, x: Int, y: Int): UiElement? {
        val under = screen.elements.filter { e -> e.bounds.size == 4 && x in e.bounds[0]..e.bounds[2] && y in e.bounds[1]..e.bounds[3] }
        fun area(e: UiElement) = (e.bounds[2] - e.bounds[0]).toLong() * (e.bounds[3] - e.bounds[1])
        return under.filter { it.clickable }.minByOrNull(::area) ?: under.minByOrNull(::area)
    }

    private fun treePoor(screen: ScreenSnapshot): Boolean = TreeAdequacy.ofTree(screen).poor

    private suspend fun ocrLines(s: GatewaySession, fresh: Boolean): List<VisibleTextLine> {
        if (fresh) {
            runCatching { s.screen.readVisibleText() }.getOrNull()?.let { return VisibleText.legible(it) }
        }
        return s.latestOcr
    }

    private fun ocrInside(lines: List<VisibleTextLine>, bounds: List<Int>): List<String> {
        if (bounds.size != 4) return emptyList()
        return lines.filter { l ->
            l.bounds.size == 4 && (l.bounds[0] + l.bounds[2]) / 2 in bounds[0]..bounds[2] && (l.bounds[1] + l.bounds[3]) / 2 in bounds[1]..bounds[3]
        }.map { it.text }
    }

    internal companion object {
        const val MAX_CONFIRM_TEXT = 500
        const val KEYCODE_BACK = 4
        const val KEYCODE_HOME = 3
        const val KEYCODE_ENTER = 66
        private const val OCR_MARGIN = 25
        private const val OCR_NEAREST = 60

        fun norm(p: Int, size: Int): Int = (p * 999 / (size - 1).coerceAtLeast(1)).coerceIn(0, 999)

        fun canonicalPressKeyName(raw: String): String {
            val upper = raw.trim().uppercase()
            if (upper in PressKeys.BY_NAME) return upper
            val prefixed = "KEYCODE_$upper"
            if (prefixed in PressKeys.BY_NAME) return prefixed
            return raw.trim()
        }

        /** 点击点所在（含少量外扩）的 OCR 行；没有就取 [OCR_NEAREST] 内最近的一行。 */
        fun nearbyOcr(lines: List<VisibleTextLine>, x: Int, y: Int): List<String> {
            val valid = lines.filter { it.bounds.size == 4 && it.text.isNotBlank() }
            val hits = valid.filter { l ->
                x in (l.bounds[0] - OCR_MARGIN)..(l.bounds[2] + OCR_MARGIN) && y in (l.bounds[1] - OCR_MARGIN)..(l.bounds[3] + OCR_MARGIN)
            }
            if (hits.isNotEmpty()) return hits.map { it.text.trim() }
            val nearest = valid.minByOrNull { l ->
                val dx = maxOf(l.bounds[0] - x, 0, x - l.bounds[2])
                val dy = maxOf(l.bounds[1] - y, 0, y - l.bounds[3])
                dx * dx + dy * dy
            } ?: return emptyList()
            val dx = maxOf(nearest.bounds[0] - x, 0, x - nearest.bounds[2])
            val dy = maxOf(nearest.bounds[1] - y, 0, y - nearest.bounds[3])
            return if (dx * dx + dy * dy <= OCR_NEAREST * OCR_NEAREST) listOf(nearest.text.trim()) else emptyList()
        }

        /** 把 OCR 行作为不可点击的文字元素并入快照，只用于安全检查（金额、支付页、坐标命中）。 */
        fun withOcr(screen: ScreenSnapshot, lines: List<VisibleTextLine>): ScreenSnapshot {
            if (lines.isEmpty()) return screen
            val extra = lines.filter { it.bounds.size == 4 && it.text.isNotBlank() }.mapIndexed { i, l ->
                UiElement(
                    ref = "@ocr$i", role = "OcrText", name = l.text.trim(),
                    centerX = (l.bounds[0] + l.bounds[2]) / 2, centerY = (l.bounds[1] + l.bounds[3]) / 2,
                    bounds = l.bounds, resourceId = null, clickable = false, editable = false, scrollable = false,
                )
            }
            return screen.copy(elements = screen.elements + extra)
        }

        fun scaleToDisplay(s: GatewaySession, rawX: Double, rawY: Double): Pair<Int, Int> {
            val dispW = s.screenWidth.coerceAtLeast(1)
            val dispH = s.screenHeight.coerceAtLeast(1)
            val srcW = s.lastImageWidth.takeIf { it > 0 } ?: dispW
            val srcH = s.lastImageHeight.takeIf { it > 0 } ?: dispH
            val px = ((rawX * dispW) / srcW).toInt().coerceIn(0, dispW - 1)
            val py = ((rawY * dispH) / srcH).toInt().coerceIn(0, dispH - 1)
            return px to py
        }

        fun actionSummary(base: String, res: ActionResult): String {
            if (res !is ActionResult.Ok) return base
            val extra = ArrayList<String>(3)
            if (res.relocated) extra += "已重新定位控件"
            if (res.changed == true) extra += "界面已更新"
            if (!res.hint.isNullOrBlank()) extra += res.hint
            return if (extra.isEmpty()) base else "$base（${extra.joinToString("，")}）"
        }
    }
}
