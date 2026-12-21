package ai.walnut.app.phone

import ai.walnut.app.phone.a11y.AndroidScreen
import ai.walnut.app.phone.a11y.PhoneA11yService
import ai.walnut.app.phone.core.ActionResult
import ai.walnut.app.phone.core.ActionRisk
import ai.walnut.app.phone.core.AndroidShellSafetyPolicy
import ai.walnut.app.phone.core.AppCopy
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
import ai.walnut.app.phone.core.SessionCircuitBreaker
import ai.walnut.app.phone.core.SessionSafetyGuard
import ai.walnut.app.phone.core.ShellVerdict
import ai.walnut.app.phone.core.SplashAdSkipper
import ai.walnut.app.phone.core.TreeAdequacy
import ai.walnut.app.phone.core.TreeQuality
import ai.walnut.app.phone.core.UiElement
import ai.walnut.app.phone.core.Verification
import ai.walnut.app.phone.core.VisibleText
import ai.walnut.app.phone.core.VisibleTextLine
import ai.walnut.app.phone.core.extractPayableAmount
import ai.walnut.app.phone.display.AgentDisplay
import ai.walnut.app.phone.display.FrameMath
import ai.walnut.app.phone.display.LazyAgentDisplay
import ai.walnut.app.phone.display.phoneViewport
import ai.walnut.app.phone.shell.HelperHub
import ai.walnut.app.phone.shell.IWalnutShell
import ai.walnut.app.sandbox.PrivacyTaintRegistry
import ai.walnut.app.sandbox.SandboxSecretVault
import ai.walnut.app.sandbox.SensitiveDataRedactor
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Pure Mika Agent VirtualDisplay Phone Use engine wired into Walnut's HTTP bridge contract.
 *
 * Strictly executes screen automation inside dedicated `AgentDisplay` + `AndroidScreen` sessions
 * backed by `IWalnutShell` (UID 2000) and `PhoneA11yService`, never hijacking the user's main screen
 * or mirror-capturing Walnut's own UI.
 */
class WalnutMikaPhoneEngine(
    context: Context,
    private val helperHub: HelperHub,
    private val bubbleGate: WalnutBubbleGate,
    private val systemActions: SystemActions,
    private val previewTap: WalnutPreviewTap = WalnutPreviewTap.shared,
    private val isUnattendedProvider: () -> Boolean = { isDeviceUnattended(context) },
    private val redactor: SensitiveDataRedactor = SensitiveDataRedactor(SandboxSecretVault.shared),
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val screenSeq = AtomicLong(0L)
    @Volatile
    private var headlessSilentDisplay: AgentDisplay? = null

    private class TaskSession(
        val taskId: String,
        var shell: IWalnutShell,
        var a11y: PhoneA11yService,
        val screen: AndroidScreen,
        val lazyDisplay: LazyAgentDisplay,
        var frameJob: Job? = null,
        var currentPkg: String? = null,
        var currentAppLabel: String? = null,
        var latestScreenId: String? = null,
        var latestSnapshot: ScreenSnapshot? = null,
        var latestIndexed: List<IndexedNode> = emptyList(),
        var lastImageWidth: Int = 0,
        var lastImageHeight: Int = 0,
        var latestOcr: List<VisibleTextLine> = emptyList(),
        val usedPackages: MutableSet<String> = mutableSetOf(),
        @Volatile var lastUsedAtMs: Long = System.currentTimeMillis(),
    ) {
        var watchJob: Job? = null
        val moveLock = Any()
        @Volatile var moveHandoffFuture: CompletableFuture<HandoffResult>? = null
        @Volatile var moveAwayExhausted: Boolean = false
    }

    private data class IndexedNode(
        val index: Int,
        val element: UiElement,
    )

    private val sessions = ConcurrentHashMap<String, TaskSession>()
    private val lastAppInfo = ConcurrentHashMap<String, Pair<String?, String?>>()

    /** 进行中的工具调用数（按 taskId）：调用期间（含等待确认 / 人工接管）会话续租，不会被空闲回收。 */
    private val inFlight = ConcurrentHashMap<String, AtomicInteger>()

    /** 统一安全网关；熔断与拒绝记忆按 taskId 保存在这里，不随会话回收清空。 */
    val gateway = PhoneActionGateway(
        gate = bubbleGate,
        ownPackages = setOf(app.packageName, SafetyRules.OWN_PACKAGE),
        isUnattended = isUnattendedProvider,
    )

    /** 让网关以接口方式访问真实会话（AndroidScreen + 预览帧格式化）。 */
    private inner class SessionPort(val s: TaskSession) : GatewaySession {
        override val taskId: String get() = s.taskId
        override val screen: ScreenPort get() = s.screen
        override val hasDisplay: Boolean get() = s.screen.hasDisplay
        override val screenWidth: Int get() = s.screen.screenWidth
        override val screenHeight: Int get() = s.screen.screenHeight
        override val currentPkg: String? get() = s.currentPkg
        override val currentAppLabel: String? get() = s.currentAppLabel
        override val latestSnapshot: ScreenSnapshot? get() = s.latestSnapshot
        override val latestIndexed: List<Pair<Int, UiElement>> get() = s.latestIndexed.map { it.index to it.element }
        override val lastImageWidth: Int get() = s.lastImageWidth
        override val lastImageHeight: Int get() = s.lastImageHeight
        override val latestOcr: List<VisibleTextLine> get() = s.latestOcr
        override suspend fun render(snap: ScreenSnapshot, prefix: String, includeImage: Boolean): ToolOutput {
            ensurePreviewFramePushed(s, snap)
            return formatSnapshotOutput(s, snap, includeImage = includeImage, prefix = prefix)
        }
    }
    @Volatile
    private var latestTaskId: String? = null

    init {
        scope.launch {
            while (true) {
                delay(15_000L)
                reapIdleSessions()
            }
        }
    }

    fun isHelperReady(): Boolean = helperHub.isConnected()

    fun latestAppInfo(taskId: String?): Pair<String?, String?> {
        val tid = taskId?.takeIf { it.isNotBlank() } ?: latestTaskId ?: return null to null
        val s = sessions[tid]
        if (s != null) return s.currentAppLabel to s.currentPkg
        return lastAppInfo[tid] ?: (null to null)
    }

    fun latestScreenId(taskId: String?): String? {
        val tid = taskId?.takeIf { it.isNotBlank() } ?: latestTaskId ?: return null
        return sessions[tid]?.latestScreenId
    }

    fun isTaskActive(taskId: String?): Boolean {
        val tid = taskId?.takeIf { it.isNotBlank() } ?: return sessions.isNotEmpty()
        return sessions.containsKey(tid)
    }

    fun stopTask(taskId: String?, reason: String = "stopped") {
        val targetId = taskId?.takeIf { it.isNotBlank() }
        val toClose = synchronized(sessionLock) {
            if (targetId != null) {
                listOfNotNull(sessions.remove(targetId))
            } else {
                sessions.values.toList().also { sessions.clear() }
            }
        }
        toClose.forEach { closeSession(it, reason) }
        if (targetId != null) {
            lastAppInfo.remove(targetId)
        } else {
            lastAppInfo.clear()
        }
        // 任务结束才清熔断与拒绝记忆（会话回收/重建不清）
        gateway.clearTask(targetId)
    }

    fun shutdown() {
        stopTask(null, "shutdown")
    }

    fun call(rawTaskId: String, canonicalTool: String, args: JSONObject): ToolOutput {
        val taskId = rawTaskId.ifBlank { "default" }
        val counter = inFlight.computeIfAbsent(taskId) { AtomicInteger(0) }
        counter.incrementAndGet()
        sessions[taskId]?.lastUsedAtMs = System.currentTimeMillis()
        return try {
            runBlocking {
                if (canonicalTool !in NON_DISPLAY_GUARD_TOOLS) {
                    guardTargetOnAgentDisplay(taskId)?.let { return@runBlocking it }
                }
                when (canonicalTool) {
                    PhoneToolCatalog.APPS -> handleApps(args)
                    PhoneToolCatalog.NOTIFY -> handleNotify(args)
                    PhoneToolCatalog.CLIPBOARD -> handleClipboard(taskId, args)
                    PhoneToolCatalog.CALENDAR_LIST -> handleCalendarList(args)
                    PhoneToolCatalog.INTENT -> handleIntent(args, taskId)
                    PhoneToolCatalog.OPEN -> handleOpen(taskId, args)
                    PhoneToolCatalog.SCREEN -> handleScreen(taskId, args)
                    PhoneToolCatalog.TAP -> handleTap(taskId, args)
                    PhoneToolCatalog.TYPE -> handleType(taskId, args)
                    PhoneToolCatalog.SCROLL -> handleScroll(taskId, args)
                    PhoneToolCatalog.KEY -> handleKey(taskId, args)
                    PhoneToolCatalog.TAP_XY -> handleTapXy(taskId, args)
                    PhoneToolCatalog.COLLECT -> handleCollect(taskId, args)
                    PhoneToolCatalog.RUN -> handleRun(taskId, args)
                    PhoneToolCatalog.HANDOFF -> handleHandoff(taskId, args)
                    PhoneToolCatalog.ANDROID_SHELL -> handleAndroidShell(taskId, args)
                    else -> ToolOutput("不支持的手机工具：$canonicalTool", isError = true)
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Tool $canonicalTool failed", t)
            ToolOutput("工具 $canonicalTool 执行失败：${t.message ?: t.javaClass.simpleName}", isError = true)
        } finally {
            counter.decrementAndGet()
            sessions[taskId]?.let {
                it.lastUsedAtMs = System.currentTimeMillis()
                it.screen.agentActAt = SystemClock.uptimeMillis()
            }
        }
    }

    // ---------- Non-display system tools ----------

    private fun handleApps(args: JSONObject): ToolOutput {
        val query = args.optString("query", "").trim().lowercase()
        val entries = systemActions.apps()
            .filter { it.packageName != app.packageName }
            .filter { query.isEmpty() || it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query) }
            .sortedBy { it.label.lowercase() }
        if (entries.isEmpty()) {
            return ToolOutput("未找到匹配的已安装应用${if (query.isNotEmpty()) "（关键词：$query）" else ""}。")
        }
        val lines = entries.take(120).joinToString("\n") { "${it.label} · ${it.packageName}" }
        val suffix = if (entries.size > 120) "\n（共 ${entries.size} 个，已展示前 120 个）" else ""
        return ToolOutput(lines + suffix)
    }

    private fun handleNotify(args: JSONObject): ToolOutput {
        val title = args.optString("title", "").trim()
        val text = args.optString("text", "").trim()
        val res = systemActions.notify(title, text)
        return ToolOutput(res.message, isError = !res.ok)
    }

    private fun handleClipboard(taskId: String, args: JSONObject): ToolOutput {
        val toSet = if (args.has("set") && !args.isNull("set")) args.optString("set", "") else null
        gateway.gateClipboard(taskId, toSet, args.optBoolean("get", false), args)?.let { return it }
        if (toSet != null) {
            val res = systemActions.clipboardSet(toSet)
            return ToolOutput(res.message, isError = !res.ok)
        }
        if (args.optBoolean("get", false)) {
            val res = systemActions.clipboardGet()
            if (res.ok) {
                PrivacyTaintRegistry.markTainted("clipboard_get")
                return ToolOutput(redactor.redact(res.message))
            }
            val shellText = runCatching { helperHub.current()?.readClipText() }.getOrNull()
            if (shellText != null) {
                PrivacyTaintRegistry.markTainted("clipboard_get")
                return ToolOutput(redactor.redact(shellText))
            }
            return ToolOutput(res.message, isError = true)
        }
        return ToolOutput("请提供 set（写入）或 get:true（读取）。", isError = true)
    }

    private fun handleCalendarList(args: JSONObject): ToolOutput {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startStr = args.optString("start_date", "").trim().take(10).ifEmpty { today.toString() }
        val endStr = args.optString("end_date", "").trim().take(10).ifEmpty {
            runCatching { LocalDate.parse(startStr).plusDays(7).toString() }.getOrDefault(today.plusDays(7).toString())
        }
        val start = runCatching { LocalDate.parse(startStr) }.getOrNull()
            ?: return ToolOutput("start_date 格式应为 YYYY-MM-DD", isError = true)
        val end = runCatching { LocalDate.parse(endStr) }.getOrNull()
            ?: return ToolOutput("end_date 格式应为 YYYY-MM-DD", isError = true)
        if (!end.isAfter(start)) return ToolOutput("end_date 必须晚于 start_date", isError = true)
        val res = systemActions.calendarList(start, end, zone)
        return ToolOutput(res.message, isError = !res.ok)
    }

    private suspend fun handleIntent(args: JSONObject, taskId: String): ToolOutput {
        val zone = ZoneId.systemDefault()
        val mapArgs = LinkedHashMap<String, Any?>()
        val keys = args.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!args.isNull(k)) mapArgs[k] = args.opt(k)
        }
        val parsed = IntentSpec.parse(Args(mapArgs), zone)
        val spec = when (parsed) {
            is Either.Left -> return ToolOutput(parsed.value, isError = true)
            is Either.Right -> parsed.value
        }

        gateway.gateIntent(taskId, spec, args)?.let { return it }

        // 0) 日历静默直写：已授予 WRITE_CALENDAR 权限时直接通过 CalendarContract 落盘，零弹窗、不打扰主屏；
        //    无写入权限时优雅回退到下方 ACTION_INSERT 拉起日历编辑页。
        if (spec is IntentSpec.Calendar) {
            val calEvent = ai.walnut.app.phone.core.SystemAction.AddCalendarEvent(
                title = spec.title,
                beginMs = spec.beginMs,
                endMs = spec.endMs,
                allDay = spec.allDay,
                location = spec.location,
                description = spec.description,
            )
            val directRes = ai.walnut.app.phone.a11y.CalendarBulkWriter.insert(app, listOf(calEvent))
            if (directRes.result is ActionResult.Ok) {
                return ToolOutput("已静默写入日历日程：${spec.title}", isError = false)
            }
        }

        // 1) 优先走后台虚拟屏执行原生系统动作（闹钟/倒计时/日程），不打扰主屏；
        //    即使无障碍被 MIUI 静默断开，只要后台虚拟屏助手（ShellService）在线，静默动作也直接走隐藏虚拟屏！
        val sysAction: ai.walnut.app.phone.core.SystemAction? = when (spec) {
            is IntentSpec.Alarm -> ai.walnut.app.phone.core.SystemAction.SetAlarm(
                hour = spec.hour,
                minute = spec.minute,
                label = spec.message,
                days = spec.days.map { it % 7 + 1 },
            )
            is IntentSpec.AlarmDismiss -> ai.walnut.app.phone.core.SystemAction.DismissAlarm(
                searchMode = when (spec.searchMode?.lowercase()) {
                    "all" -> android.provider.AlarmClock.ALARM_SEARCH_MODE_ALL
                    "next" -> android.provider.AlarmClock.ALARM_SEARCH_MODE_NEXT
                    "time" -> android.provider.AlarmClock.ALARM_SEARCH_MODE_TIME
                    "label" -> android.provider.AlarmClock.ALARM_SEARCH_MODE_LABEL
                    else -> null
                },
                label = spec.message,
                hour = spec.hour,
                minute = spec.minute,
            )
            is IntentSpec.AlarmSnooze -> ai.walnut.app.phone.core.SystemAction.SnoozeAlarm(
                snoozeMinutes = spec.snoozeMinutes,
            )
            IntentSpec.AlarmsShow -> ai.walnut.app.phone.core.SystemAction.ShowAlarms
            is IntentSpec.Timer -> ai.walnut.app.phone.core.SystemAction.SetTimer(
                seconds = spec.seconds,
                label = spec.message,
            )
            is IntentSpec.TimerDismiss -> ai.walnut.app.phone.core.SystemAction.DismissTimer(
                label = spec.message,
            )
            IntentSpec.TimersShow -> ai.walnut.app.phone.core.SystemAction.ShowTimers
            is IntentSpec.Calendar -> ai.walnut.app.phone.core.SystemAction.AddCalendarEvent(
                title = spec.title,
                beginMs = spec.beginMs,
                endMs = spec.endMs,
                allDay = spec.allDay,
                location = spec.location,
                description = spec.description,
            )
            else -> null
        }
        val session = getOrCreateSession(taskId).getOrNull()
        if (session != null && sysAction != null) {
            val sr = session.screen.systemAction(sysAction)
            if (sr.result is ActionResult.Ok) {
                val pkg = sr.handledBy.orEmpty()
                if (pkg.isNotEmpty()) {
                    session.currentPkg = pkg
                    session.currentAppLabel = labelForPackage(pkg)
                }
                val detail = when (spec) {
                    is IntentSpec.Alarm -> "已在后台虚拟屏静默设置闹钟 ${"%02d:%02d".format(spec.hour, spec.minute)}"
                    is IntentSpec.AlarmDismiss -> "已发送关闭闹钟指令"
                    is IntentSpec.AlarmSnooze -> "已发送闹钟贪睡指令"
                    IntentSpec.AlarmsShow -> "已在后台虚拟屏打开闹钟列表"
                    is IntentSpec.Timer -> "已在后台虚拟屏静默设置倒计时 ${spec.seconds} 秒"
                    is IntentSpec.TimerDismiss -> "已发送取消倒计时指令"
                    IntentSpec.TimersShow -> "已在后台虚拟屏打开计时器列表"
                    is IntentSpec.Calendar -> "已在后台虚拟屏打开日程编辑：${spec.title}（如需静默写入，请在系统设置授予 Walnut 日历写入权限）"
                    else -> "已在后台虚拟屏执行系统动作"
                }
                return ToolOutput(detail, isError = false)
            }
        } else if (sysAction != null && sysAction.silent) {
            // 无障碍未连上时，只要后台虚拟屏助手在线，直接建临时隐藏虚拟屏发静默系统动作（零主屏弹窗）
            val shell = helperHub.current()
            if (shell != null && helperHub.isConnected()) {
                val ok = runHeadlessSilentSystemAction(shell, sysAction)
                if (ok) {
                    val detail = when (spec) {
                        is IntentSpec.Alarm -> "已在后台虚拟屏静默设置闹钟 ${"%02d:%02d".format(spec.hour, spec.minute)}"
                        is IntentSpec.AlarmDismiss -> "已在后台虚拟屏发送关闭闹钟指令"
                        is IntentSpec.AlarmSnooze -> "已在后台虚拟屏发送闹钟贪睡指令"
                        is IntentSpec.Timer -> "已在后台虚拟屏静默设置倒计时 ${spec.seconds} 秒"
                        is IntentSpec.TimerDismiss -> "已在后台虚拟屏发送取消倒计时指令"
                        else -> "已在后台虚拟屏执行系统动作"
                    }
                    return ToolOutput(detail, isError = false)
                }
            }
        }
        if (session != null && spec is IntentSpec.Share) {
            val targetPkg = spec.app?.let { resolveApp(it)?.first }
            if (targetPkg != null) {
                val r = session.screen.shareText(targetPkg, spec.text)
                if (r is ActionResult.Ok) {
                    session.currentPkg = targetPkg
                    session.currentAppLabel = labelForPackage(targetPkg)
                    val snap = session.screen.snapshot()
                    return formatSnapshotOutput(session, snap, includeImage = true, prefix = "已在后台虚拟屏打开分享页：${session.currentAppLabel}")
                }
            }
        }

        val selectedApp = if (spec is IntentSpec.Settings && spec.app != null) {
            resolveApp(spec.app)?.let { (pkg, label) -> systemActions.notificationSettingsPackage(pkg) ?: AppEntry(label, PhoneAppIdentity(pkg, 0)) }
        } else null

        val prepared = systemActions.prepareIntent(spec, selectedApp)
        val launchPlan = when (prepared) {
            is Either.Left -> return ToolOutput(prepared.value, isError = true)
            is Either.Right -> prepared.value
        }
        val res = systemActions.launch(launchPlan, PhoneTasks.SystemDispatch())
        return ToolOutput(res.message, isError = !res.ok)
    }

    private fun runHeadlessSilentSystemAction(
        shell: IWalnutShell,
        action: ai.walnut.app.phone.core.SystemAction,
    ): Boolean = runCatching {
        val intent = ai.walnut.app.phone.shell.SystemIntents.toIntent(
            ai.walnut.app.phone.shell.SystemIntents.spec(action),
        )
        val pm = app.packageManager
        val handlers = pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).map {
            ai.walnut.app.phone.shell.SystemIntents.Handler(
                it.activityInfo.packageName,
                it.activityInfo.name,
                (it.activityInfo.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0,
            )
        }
        val chosen = ai.walnut.app.phone.shell.SystemIntents.choose(handlers, null)
        if (chosen == null) {
            Log.w(TAG, "runHeadlessSilentSystemAction: no handler for ${intent.action}")
            return@runCatching false
        }
        intent.component = android.content.ComponentName(chosen.packageName, chosen.className)
        val asWalnut = android.app.PendingIntent.getActivity(
            app,
            9201,
            intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val vp = computeViewport()
        val dm = app.getSystemService(DisplayManager::class.java)
        val display = synchronized(sessionLock) {
            headlessSilentDisplay ?: AgentDisplay(shell, vp.width, vp.height, vp.dpi, dm).also {
                headlessSilentDisplay = it
            }
        }
        val code = shell.startSystemAction(display.displayId, intent, asWalnut)
        Log.i(TAG, "runHeadlessSilentSystemAction: display=${display.displayId} pkg=${chosen.packageName} code=$code")
        if (code == ai.walnut.app.phone.shell.ShellService.START_OK) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) {}
            true
        } else {
            false
        }
    }.onFailure { t ->
        Log.w(TAG, "runHeadlessSilentSystemAction failed: ${t.message}", t)
    }.getOrDefault(false)

    // ---------- VirtualDisplay session lifecycle ----------

    private fun getOrCreateSession(taskId: String): Result<TaskSession> {
        val shell = helperHub.current()
        if (shell == null || !helperHub.isConnected()) {
            return Result.failure(
                IllegalStateException(
                    "手机操作还没准备好：当前手机还缺一步授权。请让用户打开 Walnut 的「手机操控」按提示完成授权后再试；如果用户已经授权过，就不要再重复尝试手机控制，改用浏览器或其他方式完成。给用户的说明里不要出现任何底层实现或系统权限术语，用普通话说明下一步。",
                ),
            )
        }
        val a11y = PhoneA11yService.instance.value
            ?: return Result.failure(
                IllegalStateException(
                    "无障碍服务未连接，无法在后台虚拟屏读取与操控应用。请在系统设置开启「Walnut」无障碍服务后重试。",
                ),
            )

        synchronized(sessionLock) {
            val existing = sessions[taskId]
            if (existing != null &&
                existing.shell.asBinder() === shell.asBinder() &&
                existing.a11y === a11y &&
                existing.shell.asBinder().isBinderAlive
            ) {
                existing.lastUsedAtMs = System.currentTimeMillis()
                latestTaskId = taskId
                return Result.success(existing)
            }

            if (existing != null) {
                sessions.remove(taskId)
                closeSession(existing, "rebind")
            }

            // Close stale other task sessions so only one active VirtualDisplay runs cleanly at a time.
            val staleOthers = sessions.entries.filter { it.key != taskId }.map { it.value }
            staleOthers.forEach {
                sessions.remove(it.taskId)
                closeSession(it, "superseded_by_$taskId")
            }

            val vp = computeViewport()
            val dm = app.getSystemService(DisplayManager::class.java)
            lateinit var sessionRef: TaskSession
            val lazyDisplay = LazyAgentDisplay(vp.width, vp.height, sizeOf = { it.width to it.height }) {
                val created = AgentDisplay(shell, vp.width, vp.height, vp.dpi, dm)
                startFrameRelay(sessionRef, created)
                created
            }
            val screen = AndroidScreen(
                a11y = a11y,
                shell = shell,
                display = lazyDisplay,
                onBeforeOpen = { pkg, _ ->
                    sessionRef.usedPackages.add(pkg)
                    sessionRef.currentPkg = pkg
                    sessionRef.currentAppLabel = labelForPackage(pkg)
                },
            )
            sessionRef = TaskSession(
                taskId = taskId,
                shell = shell,
                a11y = a11y,
                screen = screen,
                lazyDisplay = lazyDisplay,
            )
            sessions[taskId] = sessionRef
            latestTaskId = taskId
            startSessionWatch(sessionRef)
            return Result.success(sessionRef)
        }
    }

    private fun startFrameRelay(session: TaskSession, display: AgentDisplay) {
        session.frameJob?.cancel()
        session.frameJob = scope.launch {
            display.frames.collectLatest { bmp ->
                if (bmp == null || bmp.isRecycled) return@collectLatest
                val pkg = session.currentPkg
                if (pkg == app.packageName || pkg == SafetyRules.OWN_PACKAGE) return@collectLatest
                if (FrameMath.isBlack(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }) return@collectLatest
                previewTap.publishBitmap(bmp, session.taskId)
            }
        }
    }

    private fun closeSession(session: TaskSession, reason: String) {
        Log.i(TAG, "Closing VirtualDisplay session task=${session.taskId} reason=$reason")
        runCatching { session.frameJob?.cancel() }
        runCatching { session.watchJob?.cancel() }
        synchronized(session.moveLock) {
            session.moveHandoffFuture?.complete(HandoffResult.STOP)
            session.moveHandoffFuture = null
        }
        val display = session.lazyDisplay.current ?: return
        runCatching {
            val id = display.displayId
            session.shell.finishDisplay(id, null, session.usedPackages.toTypedArray())
        }.onFailure {
            Log.w(TAG, "finishDisplay failed: ${it.message}")
        }
        runCatching { display.release() }
    }

    private fun reapIdleSessions() {
        val now = System.currentTimeMillis()
        val expired = synchronized(sessionLock) {
            sessions.values.filter { s ->
                now - s.lastUsedAtMs > IDLE_SESSION_MS &&
                    (inFlight[s.taskId]?.get() ?: 0) == 0 &&
                    !bubbleGate.hasPendingAttention(s.taskId)
            }
                .also { list -> list.forEach { sessions.remove(it.taskId) } }
        }
        expired.forEach { closeSession(it, "idle_timeout") }
    }

    /**
     * 应用被用户拿到主屏后，如果屏幕动作继续执行就会操作错应用或被系统把任务抢走。
     * 与 Mika 一致：发现目标应用到了用户主屏 / 用户正在主屏用它时，任务停住并在 Todo 卡片上请用户退出该应用、
     * 点「好了，继续」；用户确认后把应用任务挪回后台虚拟屏（任务已不在时重新在后台打开），再继续原来的动作。
     */
    private suspend fun guardTargetOnAgentDisplay(taskId: String): ToolOutput? {
        val session = sessions[taskId] ?: return null
        if (!isTargetAppOnMainScreen(session)) return null
        if (session.moveAwayExhausted) {
            return ToolOutput("应用「${appLabelOf(session)}」被移到了你的手机上，请先退出它后重新发起任务。", isError = true)
        }
        val future = ensureMoveAwayHandoff(session)
        val result = try {
            SerialWorker.runUserWait { future.get(MOVE_AWAY_HANDOFF_TIMEOUT_MS + 10_000L, TimeUnit.MILLISECONDS) }
        } catch (_: TimeoutException) {
            HandoffResult.TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            HandoffResult.STOP
        } catch (_: Exception) {
            HandoffResult.STOP
        }
        return when (result) {
            HandoffResult.CONTINUE -> null
            HandoffResult.STOP -> ToolOutput("应用已不在后台执行环境，任务已停止。", isError = true)
            HandoffResult.TIMEOUT -> ToolOutput("等待你把「${appLabelOf(session)}」交还超时（10 分钟），请重新发起任务。", isError = true)
        }
    }

    private fun appLabelOf(session: TaskSession): String =
        session.currentAppLabel?.takeIf { it.isNotBlank() }
            ?: session.screen.target.value?.packageName
            ?: "应用"

    /** 目标应用此刻是否在用户主屏（任务被挪到主屏、或主屏上可见同一应用的窗口）。 */
    private fun isTargetAppOnMainScreen(session: TaskSession): Boolean {
        val target = session.screen.target.value ?: return false
        val agentDisplayId = session.lazyDisplay.current?.displayId ?: return false
        val shell = session.shell
        if (target.taskId >= 0) {
            val taskDisplay = runCatching { shell.displayOfTask(target.taskId) }.getOrDefault(-1)
            if (taskDisplay >= 0 && taskDisplay != agentDisplayId) return true
        }
        val user = target.userId.takeIf { it >= 0 } ?: AndroidScreen.myUser
        val visibleOnMain = runCatching { shell.visibleOnMainScreen(target.packageName, user) }.getOrDefault(false)
        if (visibleOnMain) return true
        val mainTask = runCatching { shell.findTaskForPackage(target.packageName, user, Display.DEFAULT_DISPLAY) }.getOrNull()
        if (mainTask != null && mainTask.size >= 2 && mainTask[1] == Display.DEFAULT_DISPLAY) return true
        return false
    }

    /** 取得当前任务的「应用被移到主屏」暂停；已有等待时共用同一个 future，避免重复弹接管卡片。 */
    private fun ensureMoveAwayHandoff(session: TaskSession): CompletableFuture<HandoffResult> {
        synchronized(session.moveLock) {
            session.moveHandoffFuture?.let { return it }
            val future = CompletableFuture<HandoffResult>()
            session.moveHandoffFuture = future
            scope.launch(Dispatchers.IO) {
                var result = HandoffResult.STOP
                var restoreFailed = false
                try {
                    while (isActive) {
                        val label = appLabelOf(session)
                        val reason = if (restoreFailed) {
                            "还没能把「$label」收回后台。请先退出「$label」，再点「好了，继续」。"
                        } else {
                            "「$label」正在你的手机上打开。请先退出它，再点「好了，继续」，Walnut 会接着操作。"
                        }
                        val r = bubbleGate.handoff(
                            reason = reason,
                            timeoutMs = MOVE_AWAY_HANDOFF_TIMEOUT_MS,
                            taskId = session.taskId,
                        )
                        if (r != HandoffResult.CONTINUE) {
                            result = r
                            break
                        }
                        restoreFailed = !restoreTargetToAgent(session)
                        if (!restoreFailed) {
                            result = HandoffResult.CONTINUE
                            break
                        }
                        delay(300L)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "move-away handoff failed task=${session.taskId}: ${t.message}")
                    result = HandoffResult.STOP
                } finally {
                    if (result != HandoffResult.CONTINUE) session.moveAwayExhausted = true
                    synchronized(session.moveLock) {
                        if (session.moveHandoffFuture === future) session.moveHandoffFuture = null
                    }
                    future.complete(result)
                }
            }
            return future
        }
    }

    /** 把被用户拿到主屏的目标应用挪回后台虚拟屏；任务没了就重新打开。成功返回 true。 */
    private suspend fun restoreTargetToAgent(session: TaskSession): Boolean = withContext(Dispatchers.IO) {
        val target = session.screen.target.value ?: return@withContext true
        val displayId = session.lazyDisplay.current?.displayId ?: return@withContext false
        val shell = session.shell
        if (target.taskId >= 0) {
            val currentDisplay = runCatching { shell.displayOfTask(target.taskId) }.getOrDefault(-1)
            if (currentDisplay == displayId) {
                // 系统有时会在主屏另开一个同应用的任务：不留在主屏，挪回后台（接着用户那一页）。
                val user = target.userId.takeIf { it >= 0 } ?: AndroidScreen.myUser
                val mainTask = runCatching { shell.findTaskForPackage(target.packageName, user, Display.DEFAULT_DISPLAY) }.getOrNull()
                val mainTaskId = mainTask?.takeIf { it.size >= 2 && it[1] == Display.DEFAULT_DISPLAY }?.get(0)
                if (mainTaskId != null && mainTaskId != target.taskId) {
                    if (!runCatching { shell.moveTask(mainTaskId, displayId) }.getOrDefault(false)) return@withContext false
                    session.screen._target.value = target.copy(taskId = mainTaskId)
                    runCatching { session.screen.awaitContent() }
                }
                return@withContext true
            }
            if (currentDisplay >= 0 && runCatching { shell.moveTask(target.taskId, displayId) }.getOrDefault(false)) {
                runCatching { session.screen.awaitContent() }
                return@withContext true
            }
            val after = runCatching { shell.displayOfTask(target.taskId) }.getOrDefault(-1)
            if (after >= 0) return@withContext after == displayId
        }
        val found = runCatching { shell.findTaskForPackage(target.packageName, target.userId, displayId) }.getOrNull()
        if (found != null && found.isNotEmpty()) {
            val id = found[0]
            val taskDisplay = found[1]
            if (taskDisplay != displayId) {
                if (taskDisplay != Display.DEFAULT_DISPLAY) return@withContext false
                if (!runCatching { shell.moveTask(id, displayId) }.getOrDefault(false)) return@withContext false
                runCatching { session.screen.awaitContent() }
            }
            session.screen._target.value = target.copy(taskId = id)
            return@withContext true
        }
        val res = try {
            if (target.userId >= 0 && target.userId != AndroidScreen.myUser) {
                session.screen.openAppCopy(target.packageName, target.userId, cold = false)
            } else {
                session.screen.openApp(target.packageName, cold = false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "restore target reopen failed task=${session.taskId} pkg=${target.packageName}: ${t.message}")
            ActionResult.Failed("launch_failed")
        }
        res is ActionResult.Ok
    }

    /** 盯住每个后台会话：用户点通知/桌面图标误落到后台屏的 App 送回主屏；目标应用被用户挪到主屏时立刻在 Todo 卡片上暂停。 */
    private fun startSessionWatch(session: TaskSession) {
        session.watchJob?.cancel()
        session.watchJob = scope.launch(Dispatchers.IO) {
            launch {
                runCatching {
                    session.screen.foregroundApps().collect { t ->
                        if (sessions[session.taskId] !== session) return@collect
                        if (session.screen.openedByUser(t) && session.screen.sendToMain(t)) {
                            Log.i(TAG, "user-opened ${t.packageName} moved back to main screen task=${session.taskId}")
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "foreground watch failed task=${session.taskId}: ${it.message}")
                }
            }
            while (isActive) {
                if (sessions[session.taskId] !== session) break
                if (!session.moveAwayExhausted &&
                    session.screen.target.value != null &&
                    session.lazyDisplay.current != null &&
                    isTargetAppOnMainScreen(session)
                ) {
                    ensureMoveAwayHandoff(session)
                }
                delay(RESTORE_POLL_MS)
            }
        }
    }

    private fun computeViewport() = run {
        val wm = app.getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val w = dm.widthPixels.takeIf { it > 0 } ?: 1080
        val h = dm.heightPixels.takeIf { it > 0 } ?: 2400
        val dpi = dm.densityDpi.takeIf { it > 0 } ?: 420
        phoneViewport(w, h, dpi)
    }

    // ---------- Screen Tools ----------

    private suspend fun handleOpen(taskId: String, args: JSONObject): ToolOutput {
        val session = getOrCreateSession(taskId).getOrElse { return ToolOutput(it.message ?: "无法创建后台虚拟屏", isError = true) }
        val appArg = args.optString("app", "").trim()
        val urlArg = args.optString("url", "").trim()

        if (appArg.isEmpty() && urlArg.isEmpty()) {
            return ToolOutput("请提供 app（应用名或包名）或 url。", isError = true)
        }

        if (urlArg.isNotEmpty()) {
            val pkg = if (appArg.isNotEmpty()) resolveApp(appArg)?.first else null
            gateway.gateOpen(taskId, pkg, urlArg, args)?.let { return it }
            val res = session.screen.openLink(null, urlArg, pkg)
            return handleLaunchResult(session, res, pkg ?: urlArg, isLink = true)
        }

        val resolved = resolveApp(appArg)
            ?: return ToolOutput("未找到应用「$appArg」。可先调用 phone_apps 查看已安装应用。", isError = true)
        val (pkg, label) = resolved
        gateway.gateOpen(taskId, pkg, null, args)?.let { return it }

        session.currentPkg = pkg
        session.currentAppLabel = label
        val res = session.screen.openApp(pkg, cold = false)
        return handleLaunchResult(session, res, label, targetPkg = pkg, isLink = false)
    }

    private suspend fun handleLaunchResult(
        session: TaskSession,
        res: ActionResult,
        label: String,
        targetPkg: String? = null,
        isLink: Boolean = false,
    ): ToolOutput {
        if (res is ActionResult.Failed) {
            val hint = res.hint?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            val msg = when (res.reason) {
                "in_use_by_user" -> "应用「$label」正在用户主屏使用中，为避免抢占焦点未切换，请先请用户切开或改用其他方式$hint。"
                "app_not_found" -> "未找到可启动的应用「$label」$hint。"
                else -> "打开「$label」失败：${res.reason}$hint"
            }
            return ToolOutput(msg, isError = true)
        }

        if (targetPkg != null && !isLink) {
            // Auto-dismiss splash ads silently using Mika's SplashAdSkipper
            runCatching { SplashAdSkipper.run(session.screen, targetPkg) }
        }
        session.screen.waitStable(800L)
        val snap = session.screen.snapshot()
        ensurePreviewFramePushed(session, snap)
        val pkgOut = snap.packageName ?: targetPkg
        if (pkgOut != null && pkgOut != app.packageName) {
            session.currentPkg = pkgOut
            session.currentAppLabel = labelForPackage(pkgOut)
        }
        return formatSnapshotOutput(
            session = session,
            snap = snap,
            includeImage = true,
            includeDetails = false,
            prefix = "已在后台虚拟屏打开「${session.currentAppLabel ?: label}」",
        ).also { it.openedPackage = pkgOut }
    }

    private suspend fun handleScreen(taskId: String, args: JSONObject): ToolOutput {
        val session = getOrCreateSession(taskId).getOrElse { return ToolOutput(it.message ?: "后台虚拟屏不可用", isError = true) }
        if (!session.screen.hasDisplay) {
            return ToolOutput("当前后台虚拟屏尚未打开任何应用，请先调用 phone_open 打开目标应用。", isError = true)
        }
        val detail = args.optBoolean("detail", false)
        val image = args.optBoolean("image", false)
        val snap = session.screen.snapshot()
        ensurePreviewFramePushed(session, snap)
        return formatSnapshotOutput(session, snap, includeImage = image, includeDetails = detail)
    }

    private suspend fun sessionPort(taskId: String): Pair<SessionPort?, ToolOutput?> {
        val session = getOrCreateSession(taskId).getOrElse {
            return null to ToolOutput(it.message ?: "后台虚拟屏不可用", isError = true)
        }
        return SessionPort(session) to null
    }

    private suspend fun handleTap(taskId: String, args: JSONObject): ToolOutput {
        val (port, err) = sessionPort(taskId)
        return port?.let { gateway.tap(it, args) } ?: err!!
    }

    private suspend fun handleType(taskId: String, args: JSONObject): ToolOutput {
        val (port, err) = sessionPort(taskId)
        return port?.let { gateway.type(it, args) } ?: err!!
    }

    private suspend fun handleScroll(taskId: String, args: JSONObject): ToolOutput {
        val (port, err) = sessionPort(taskId)
        return port?.let { gateway.scroll(it, args) } ?: err!!
    }

    private suspend fun handleKey(taskId: String, args: JSONObject): ToolOutput {
        val (port, err) = sessionPort(taskId)
        return port?.let { gateway.key(it, args) } ?: err!!
    }

    private suspend fun handleTapXy(taskId: String, args: JSONObject): ToolOutput {
        val (port, err) = sessionPort(taskId)
        return port?.let { gateway.tapXy(it, args) } ?: err!!
    }

    private suspend fun handleCollect(taskId: String, args: JSONObject): ToolOutput {
        val session = getOrCreateSession(taskId).getOrElse { return ToolOutput(it.message ?: "后台虚拟屏不可用", isError = true) }
        if (!session.screen.hasDisplay) return ToolOutput("还没有打开任何后台应用，请先 phone_open。", isError = true)
        gateway.checkWrite(taskId, PhoneToolCatalog.COLLECT, session.currentPkg.orEmpty())?.let { return it }
        PhoneHighRiskBlacklist.matchProtectedScreen(runCatching { session.screen.peek() }.getOrNull())?.let { h ->
            return ToolOutput(PhoneHighRiskBlacklist.formatHandoffGuidance(h, session.currentAppLabel), isError = true, isSafetyRefusal = true)
        }

        val maxPages = args.optInt("max_pages", 10).coerceIn(1, 30)
        val until = args.optString("until", "").trim()
        val listNode = if (args.has("list")) gateway.resolveIndexedTarget(SessionPort(session), JSONObject().put("id", args.opt("list"))) else null

        val collected = LinkedHashSet<String>()
        var hitUntil = false
        for (page in 0 until maxPages) {
            val snap = session.screen.snapshot()
            ensurePreviewFramePushed(session, snap)
            var addedThisPage = 0
            for (e in snap.elements) {
                val line = e.name.trim()
                if (line.isNotEmpty() && collected.add(line)) addedThisPage++
                if (until.isNotEmpty() && line.contains(until)) hitUntil = true
            }
            if (hitUntil) break
            if (page > 0 && addedThisPage == 0) break
            val scr = session.screen.scroll(listNode?.ref, listNode?.let { snap.snapshotId }, down = true)
            if (scr is ActionResult.Failed) break
        }
        val body = if (collected.isEmpty()) "未收集到文字条目。" else collected.joinToString("\n")
        return ToolOutput("共收集 ${collected.size} 条${if (hitUntil) "（已命中：$until）" else ""}：\n$body")
    }

    private suspend fun handleRun(taskId: String, args: JSONObject): ToolOutput {
        val session = getOrCreateSession(taskId).getOrElse { return ToolOutput(it.message ?: "后台虚拟屏不可用", isError = true) }
        val hooks = RunHooks(
            open = { st -> handleOpen(taskId, st) },
            read = { st -> handleScreen(taskId, st) },
            wait = { timeoutMs ->
                session.screen.waitStable(timeoutMs)
                handleScreen(taskId, JSONObject())
            },
        )
        return gateway.run(SessionPort(session), args, hooks)
    }

    /**
     * Phase 1 of user handoff (called inside SerialWorker):
     * Move the task's app to the user's main screen, preserve its last app/package info,
     * and release the idle VirtualDisplay so other tasks can use the screen while this task waits.
     */
    fun prepareHandoff(rawTaskId: String) {
        val taskId = rawTaskId.ifBlank { "default" }
        val session = synchronized(sessionLock) { sessions.remove(taskId) } ?: return
        if (session.currentAppLabel != null || session.currentPkg != null) {
            lastAppInfo[taskId] = session.currentAppLabel to session.currentPkg
        }
        runCatching {
            runBlocking { session.screen.presentToUser() }
        }.onFailure {
            Log.w(TAG, "presentToUser failed during prepareHandoff task=$taskId: ${it.message}")
        }
        closeSession(session, "handoff_to_user")
    }

    /**
     * Phase 3 of user handoff (called inside SerialWorker only when the user tapped Continue):
     * Clear the circuit breaker, consume any handoff note, and return cleanly without yanking
     * the user's app off the main screen if the VirtualDisplay was released in Phase 1.
     */
    fun completeHandoff(rawTaskId: String): ToolOutput {
        val taskId = rawTaskId.ifBlank { "default" }
        // 用户亲手点了「好了，继续」（只能进程内触发），才清熔断
        gateway.onUserHandoffContinue(taskId)
        val note = bubbleGate.consumeHandoffNote(taskId)
        val notePrefix = if (note.isNotBlank()) "用户已接管完成（备注：$note）" else "用户已完成手动操作并继续"
        val session = sessions[taskId]
        if (session != null && session.screen.hasDisplay) {
            return runBlocking {
                val snap = session.screen.snapshot()
                formatSnapshotOutput(session, snap, includeImage = true, prefix = notePrefix)
            }
        }
        return ToolOutput(notePrefix, openedPackage = lastAppInfo[taskId]?.second)
    }

    private suspend fun handleHandoff(taskId: String, args: JSONObject): ToolOutput {
        val reason = args.optString("reason", "需要你手动完成当前步骤").trim()
        prepareHandoff(taskId)
        val result = bubbleGate.handoff(reason, timeoutMs = 600_000L, taskId = taskId)
        return when (result) {
            HandoffResult.CONTINUE -> completeHandoff(taskId)
            HandoffResult.STOP -> ToolOutput("用户停止了当前人工接管任务。", isError = true)
            HandoffResult.TIMEOUT -> ToolOutput("等待人工接管超时（10 分钟）。", isError = true)
        }
    }

    private suspend fun handleAndroidShell(taskId: String, args: JSONObject): ToolOutput {
        val shell = helperHub.current()
            ?: return ToolOutput("后台 shell 助手未连接，无法执行命令。", isError = true)
        val cmd = args.optString("command", "").trim()
        if (cmd.isEmpty()) return ToolOutput("command 不能为空。", isError = true)

        gateway.gateShell(taskId, cmd, args)?.let { return it }
        val b = shell.runCommand(cmd)
        val code = b.getInt("exitCode", -1)
        val out = b.getString("output").orEmpty()
        return ToolOutput(
            "exitCode=$code\n$out".trim(),
            isError = code != 0,
        )
    }

    // ---------- Helpers ----------

    private suspend fun ensurePreviewFramePushed(session: TaskSession, snap: ScreenSnapshot) {
        if (snap.packageName == app.packageName || snap.packageName == SafetyRules.OWN_PACKAGE) return
        if (snap.protected) {
            previewTap.publishProtectedPlaceholder(session.currentAppLabel ?: snap.packageName.orEmpty(), session.taskId)
            return
        }
        val bmp = session.lazyDisplay.current?.latestFrameBitmap() ?: return
        try {
            if (!FrameMath.isBlack(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }) {
                previewTap.publishBitmap(bmp, session.taskId)
            }
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun formatSnapshotOutput(
        session: TaskSession,
        snap: ScreenSnapshot,
        includeImage: Boolean = false,
        includeDetails: Boolean = false,
        prefix: String? = null,
    ): ToolOutput {
        val screenId = "b${screenSeq.incrementAndGet()}"
        session.latestScreenId = screenId
        session.latestSnapshot = snap
        val pkg = snap.packageName ?: snap.unreadableApp ?: session.currentPkg
        if (!pkg.isNullOrBlank() && pkg != app.packageName) {
            session.currentPkg = pkg
            session.currentAppLabel = labelForPackage(pkg)
        }

        val meaningful = snap.elements.filter { it.meaningful }
        val indexed = meaningful.mapIndexed { i, e -> IndexedNode(i + 1, e) }
        session.latestIndexed = indexed

        val ocrLines: List<VisibleTextLine> = if (!snap.protected && TreeAdequacy.ofTree(snap).quality != TreeQuality.Adequate) {
            val legible = VisibleText.legible(runCatching { session.screen.readVisibleText() }.getOrNull().orEmpty())
            session.latestOcr = legible
            VisibleText.missing(snap, legible)
        } else {
            session.latestOcr = emptyList()
            emptyList()
        }

        val sb = StringBuilder()
        if (!prefix.isNullOrBlank()) {
            sb.append(prefix).append('\n')
        }
        sb.append("屏幕 ").append(screenId)
            .append("（后台虚拟屏，应用：").append(session.currentAppLabel ?: pkg ?: "未知")
            .append(if (!pkg.isNullOrBlank()) " / $pkg" else "")
            .append("，尺寸：").append(snap.width).append('x').append(snap.height).append("）")

        if (snap.opened != null) {
            val o = snap.opened
            if (o.onUserScreen && o.picker) {
                sb.append("\n[系统提示] 主屏弹出应用选择框「").append(o.app ?: o.packageName).append("」，需要用户选择或人工接管。")
            } else if (!o.pulledBack && o.needsUser) {
                sb.append("\n[系统提示] 目标弹窗留在用户主屏（需人工处理），请调用 handoff。")
            }
        }

        if (snap.protected) {
            sb.append("\n[当前页面受系统防截屏保护，请调用 handoff 请用户操作]")
        } else if (indexed.isEmpty() && ocrLines.isEmpty()) {
            sb.append("\n（当前界面暂无可读控件${if (snap.changedDuringRead) "，页面正在加载中" else ""}）")
        } else {
            val limit = if (includeDetails) indexed.size.coerceAtMost(200) else indexed.size.coerceAtMost(120)
            for (item in indexed.take(limit)) {
                val e = item.element
                sb.append("\n[").append(item.index).append("] ").append(e.role)
                if (e.name.isNotBlank()) {
                    sb.append(" \"").append(e.name.replace('\n', ' ').take(120)).append('"')
                }
                val flags = ArrayList<String>(4)
                if (e.clickable) flags += "clickable"
                if (e.editable) flags += "editable"
                if (e.scrollable) flags += "scrollable"
                if (e.focused) flags += "focused"
                if (e.secret) flags += "secret"
                for (st in e.states) flags += st
                if (flags.isNotEmpty()) sb.append(" (").append(flags.joinToString(",")).append(")")
                if (includeDetails) {
                    sb.append(" @(").append(e.centerX).append(',').append(e.centerY).append(")")
                }
            }
            if (indexed.size > limit) {
                sb.append("\n...（省略其余 ${indexed.size - limit} 个控件）")
            }
            if (ocrLines.isNotEmpty()) {
                sb.append("\n--- 屏上识别文字（可用 tap_xy 点击像素坐标） ---")
                for (line in ocrLines.take(40)) {
                    val cx = ((line.bounds[0] + line.bounds[2]) / 2.0 * snap.width / 999.0).toInt()
                    val cy = ((line.bounds[1] + line.bounds[3]) / 2.0 * snap.height / 999.0).toInt()
                    sb.append("\n\"").append(line.text.replace('\n', ' ').take(80)).append("\" @(").append(cx).append(',').append(cy).append(')')
                }
            }
        }

        var imageBytes: ByteArray? = null
        var imageMime: String? = null
        if (includeImage && !snap.protected) {
            val bmp = session.lazyDisplay.current?.latestFrameBitmap()
            if (bmp != null) {
                try {
                    if (!FrameMath.isBlack(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }) {
                        session.lastImageWidth = bmp.width
                        session.lastImageHeight = bmp.height
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        imageBytes = baos.toByteArray()
                        imageMime = "image/jpeg"
                    }
                } finally {
                    bmp.recycle()
                }
            }
        }

        return ToolOutput(
            text = redactor.redact(sb.toString()),
            isError = false,
            image = imageBytes,
            imageMime = imageMime,
            openedPackage = pkg,
        )
    }

    private fun labelForPackage(pkg: String): String =
        systemActions.apps().firstOrNull { it.packageName == pkg }?.label ?: runCatching {
            val ai = app.packageManager.getApplicationInfo(pkg, 0)
            app.packageManager.getApplicationLabel(ai).toString().trim().ifEmpty { pkg }
        }.getOrDefault(pkg)

    private fun resolveApp(rawQuery: String): Pair<String, String>? {
        val q = rawQuery.trim()
        if (q.isEmpty()) return null
        val apps = systemActions.apps().filter { it.packageName != app.packageName }
        apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }?.let { return it.packageName to it.label }
        apps.firstOrNull { it.label.equals(q, ignoreCase = true) }?.let { return it.packageName to it.label }

        val ql = q.lowercase()
        val aliases = ALIAS_PACKAGES[ql]
        if (aliases != null) {
            for (pkg in aliases) {
                apps.firstOrNull { it.packageName == pkg }?.let { return it.packageName to it.label }
            }
        }
        apps.firstOrNull { it.label.lowercase().contains(ql) }?.let { return it.packageName to it.label }
        apps.firstOrNull { it.packageName.lowercase().contains(ql) }?.let { return it.packageName to it.label }
        return null
    }

    companion object {
        private const val TAG = "WalnutMikaEngine"
        private const val IDLE_SESSION_MS = 120_000L
        private const val RESTORE_POLL_MS = 500L
        private const val MOVE_AWAY_HANDOFF_TIMEOUT_MS = 600_000L

        private val NON_DISPLAY_GUARD_TOOLS = setOf(
            PhoneToolCatalog.APPS,
            PhoneToolCatalog.NOTIFY,
            PhoneToolCatalog.CLIPBOARD,
            PhoneToolCatalog.CALENDAR_LIST,
            PhoneToolCatalog.ANDROID_SHELL,
        )

        private fun isDeviceUnattended(context: Context): Boolean = runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            val km = context.getSystemService(KeyguardManager::class.java)
            (pm?.isInteractive == false) || (km?.isKeyguardLocked == true)
        }.getOrDefault(false)

        private val ALIAS_PACKAGES = mapOf(
            "calculator" to listOf("com.miui.calculator", "com.android.calculator2", "com.google.android.calculator"),
            "计算器" to listOf("com.miui.calculator", "com.android.calculator2", "com.google.android.calculator"),
            "amap" to listOf("com.autonavi.minimap"),
            "高德" to listOf("com.autonavi.minimap"),
            "高德地图" to listOf("com.autonavi.minimap"),
            "wechat" to listOf("com.tencent.mm"),
            "微信" to listOf("com.tencent.mm"),
            "settings" to listOf("com.android.settings"),
            "设置" to listOf("com.android.settings"),
        )
    }
}
