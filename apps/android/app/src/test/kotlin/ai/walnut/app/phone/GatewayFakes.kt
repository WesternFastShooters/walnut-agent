package ai.walnut.app.phone

import ai.walnut.app.phone.core.ActionResult
import ai.walnut.app.phone.core.ScreenPort
import ai.walnut.app.phone.core.ScreenSnapshot
import ai.walnut.app.phone.core.SessionCircuitBreaker
import ai.walnut.app.phone.core.TaskSafetyStore
import ai.walnut.app.phone.core.UiElement
import ai.walnut.app.phone.core.Verification
import ai.walnut.app.phone.core.VisibleTextLine
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** 测试用元素：坐标是 0–999 的归一化坐标。 */
internal fun el(
    ref: String,
    name: String,
    bounds: List<Int>,
    role: String = "Button",
    clickable: Boolean = true,
    editable: Boolean = false,
    focused: Boolean = false,
    scrollable: Boolean = false,
    hint: Boolean = false,
    resourceId: String? = null,
    secret: Boolean = false,
) = UiElement(
    ref = ref, role = role, name = name,
    centerX = (bounds[0] + bounds[2]) / 2, centerY = (bounds[1] + bounds[3]) / 2,
    bounds = bounds, resourceId = resourceId, clickable = clickable, editable = editable,
    scrollable = scrollable, hint = hint, focused = focused, secret = secret,
)

internal fun screen(pkg: String, vararg elements: UiElement, id: String = "s1") =
    ScreenSnapshot(snapshotId = id, packageName = pkg, elements = elements.toList(), width = 1000, height = 1000)

/** 假屏：记录所有动作；输入时把文字写进焦点输入框（可注入篡改）。 */
internal class FakeScreen(var current: ScreenSnapshot) : ScreenPort {
    val actions = mutableListOf<String>()
    var ocr: List<VisibleTextLine> = emptyList()
    var typeTransform: (String) -> String = { it }
    var typeVerification: Verification? = Verification.MATCH

    override suspend fun snapshot(): ScreenSnapshot = current
    override suspend fun peek(): ScreenSnapshot = current
    override suspend fun readVisibleText(): List<VisibleTextLine> = ocr
    override suspend fun screenshotPng(): ByteArray? = null
    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult { actions += "tapRef:$ref"; return ActionResult.Ok() }
    override suspend fun tapXY(x: Int, y: Int): ActionResult { actions += "tapXY:$x,$y"; return ActionResult.Ok() }
    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult { actions += "gesture"; return ActionResult.Ok() }
    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult {
        val written = typeTransform(text)
        actions += "type:$written"
        current = current.copy(
            elements = current.elements.map { if (it.editable && (it.ref == ref || (ref == null && it.focused))) it.copy(name = written, hint = false) else it },
        )
        return ActionResult.Ok(verification = typeVerification)
    }
    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult { actions += "clear"; return ActionResult.Ok() }
    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult { actions += "scroll:$down"; return ActionResult.Ok() }
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult { actions += "swipe:$x1,$y1->$x2,$y2"; return ActionResult.Ok() }
    override suspend fun back(): ActionResult { actions += "back"; return ActionResult.Ok() }
    override suspend fun pressKey(keyCode: Int): ActionResult { actions += "key:$keyCode"; return ActionResult.Ok() }
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult { actions += "open:$packageName"; return ActionResult.Ok() }
    override suspend fun waitStable(timeoutMs: Long): Boolean = true
    override suspend fun listApps(): List<Pair<String, String>> = emptyList()

    val executedWrites: List<String> get() = actions.filter { !it.startsWith("open:") }
}

/** 假用户确认门：记录每个确认请求，按预设返回决定；可在确认瞬间改变屏幕模拟漂移。 */
internal class FakeGate(var decision: Decision = Decision.ALLOW) : UserGate {
    val requests = mutableListOf<ConfirmRequest>()
    var onConfirm: (() -> Unit)? = null
    override fun status(text: String?) = Unit
    override fun status(text: String?, ifCurrent: (() -> Unit) -> Boolean) = Unit
    override fun confirm(request: ConfirmRequest): Decision {
        requests += request
        onConfirm?.invoke()
        return decision
    }
    override fun handoff(reason: String, timeoutMs: Long) = HandoffResult.CONTINUE
    override fun handoff(reason: String, timeoutMs: Long, cause: HandoffCause?) = HandoffResult.CONTINUE
}

internal class FakeSession(
    override val taskId: String,
    val fake: FakeScreen,
    override val currentAppLabel: String? = "测试应用",
) : GatewaySession {
    override val screen: ScreenPort get() = fake
    override val hasDisplay: Boolean = true
    override val screenWidth: Int = 1000
    override val screenHeight: Int = 1000
    override val currentPkg: String? get() = fake.current.packageName
    override var latestSnapshot: ScreenSnapshot? = fake.current
    override val latestIndexed: List<Pair<Int, UiElement>>
        get() = latestSnapshot?.elements.orEmpty().filter { it.meaningful }.mapIndexed { i, e -> (i + 1) to e }
    override val lastImageWidth: Int = 0
    override val lastImageHeight: Int = 0
    override var latestOcr: List<VisibleTextLine> = emptyList()
    override suspend fun render(snap: ScreenSnapshot, prefix: String, includeImage: Boolean): ToolOutput {
        latestSnapshot = snap
        return ToolOutput("RENDER:$prefix")
    }
}

internal class Harness(
    initial: ScreenSnapshot,
    decision: Decision = Decision.ALLOW,
    unattended: Boolean = false,
    store: TaskSafetyStore = TaskSafetyStore(),
    taskId: String = "task-1",
) {
    val gate = FakeGate(decision)
    var unattendedFlag = unattended
    val gateway = PhoneActionGateway(gate, setOf("ai.walnut.app"), { unattendedFlag }, store)
    val fake = FakeScreen(initial)
    var session = FakeSession(taskId, fake)
    val decisions = mutableListOf<Pair<String, String>>()

    init {
        gateway.onDecision = { tool, d -> decisions += tool to d }
    }

    fun show(s: ScreenSnapshot) {
        fake.current = s
        session.latestSnapshot = s
    }

    fun tap(text: String, extra: JSONObject.() -> Unit = {}) = runBlocking { gateway.tap(session, JSONObject().put("text", text).apply(extra)) }
    fun type(text: String, submit: Boolean) = runBlocking { gateway.type(session, JSONObject().put("text", text).put("submit", submit)) }
    fun scroll(dir: String) = runBlocking { gateway.scroll(session, JSONObject().put("direction", dir)) }
    fun key(k: String) = runBlocking { gateway.key(session, JSONObject().put("key", k)) }
    fun tapXy(x: Int, y: Int) = runBlocking { gateway.tapXy(session, JSONObject().put("x", x).put("y", y)) }
    fun run(steps: JSONArray) = runBlocking {
        gateway.run(
            session,
            JSONObject().put("steps", steps),
            RunHooks(
                open = { ToolOutput("opened") },
                read = { ToolOutput("read") },
                wait = { ToolOutput("waited") },
            ),
        )
    }

    companion object {
        fun storeWithBreaker(maxRefusals: Int) = TaskSafetyStore(breakerFactory = { SessionCircuitBreaker(maxConsecutiveRefusals = maxRefusals) })
    }
}

