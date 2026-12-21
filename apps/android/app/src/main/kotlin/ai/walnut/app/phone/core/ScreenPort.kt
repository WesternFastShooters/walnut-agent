package ai.walnut.app.phone.core

import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val DOUBLE_TAP_UNSUPPORTED = "double_tap_unsupported"
const val DOUBLE_TAP_GAP_MS = 120L
const val DEFAULT_SWIPE_MS = 400L

fun normalize(p: Int, size: Int): Int {
    if (size <= 1) return 0
    return min(999, max(0, (p * 999.0 / (size - 1)).roundToInt()))
}

data class UiElement(
    val ref: String,
    val role: String,
    val name: String,
    val centerX: Int,
    val centerY: Int,
    val bounds: List<Int>,
    val resourceId: String?,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val hint: Boolean = false,
    val focused: Boolean = false,
    val keyShortcuts: List<String> = emptyList(),
    val secret: Boolean = false,
    val placeholder: String? = null,
    val searchField: Boolean = false,
    val states: Set<String> = emptySet(),
) {
    val meaningful: Boolean get() = name.isNotBlank() || clickable || editable || scrollable
}

object UiStates {
    const val CHECKED = "checked"
    const val SELECTED = "selected"
    const val EXPANDED = "expanded"
    const val PRESSED = "pressed"
    const val DISABLED = "disabled"
    val ALL = setOf(CHECKED, SELECTED, EXPANDED, PRESSED, DISABLED)
}

data class ScreenSnapshot(
    val snapshotId: String,
    val packageName: String?,
    val elements: List<UiElement>,
    val width: Int,
    val height: Int,
    val changedDuringRead: Boolean = false,
    val protected: Boolean = false,
    val hasWindow: Boolean = true,
    val web: WebInfo? = null,
    val unreadableApp: String? = null,
    val windows: List<UiWindowTree> = emptyList(),
    val opened: OpenedElsewhere? = null,
    val captureError: String? = null,
)

data class OpenedElsewhere(
    val packageName: String,
    val app: String?,
    val pulledBack: Boolean,
    val inProfile: String? = null,
    val picker: Boolean = false,
    val closed: Boolean = false,
    val byUser: Boolean = false,
    val needsUser: Boolean = false,
) {
    val onUserScreen: Boolean get() = !pulledBack && !closed && !byUser

    fun toJson(): JSONObject = JSONObject().apply {
        put("package", packageName)
        app?.let { put("app", it) }
        put("pulledBack", pulledBack)
        if (onUserScreen) put("onUserScreen", true)
        if (needsUser) put("needsUser", true)
        inProfile?.let { put("inProfile", it) }
        if (picker) put("picker", true)
        if (closed) put("closed", true)
        if (byUser) put("byUser", true)
    }

    companion object {
        const val MAIN_PROFILE = "main"
        const val OTHER_PROFILE = "other"
    }
}

data class ScreenEvent(val type: String, val packageName: String?, val text: String?)
data class SkipScan(val packageName: String?, val nodes: List<SkipNode>, val width: Int, val height: Int)
data class SkipNode(val key: Int, val text: String, val id: String?, val bounds: List<Int>, val centerX: Int, val centerY: Int)

interface SplashMemory {
    fun ids(pkg: String): List<String>
    fun remember(pkg: String, id: String)

    object None : SplashMemory {
        override fun ids(pkg: String) = emptyList<String>()
        override fun remember(pkg: String, id: String) {}
    }
}

data class VisibleTextLine(val text: String, val bounds: List<Int>, val confidence: Float? = null)
data class SystemCommandResult(val exitCode: Int, val output: String)
enum class Verification(val wire: String) { MATCH("match"), MISMATCH("mismatch"), UNKNOWN("unknown") }

sealed interface ActionResult {
    data class Ok(
        val changed: Boolean? = null,
        val appSwitched: String? = null,
        val relocated: Boolean = false,
        val relocatedTo: String? = null,
        val switchedByTarget: Boolean = false,
        val verification: Verification? = null,
        val hint: String? = null,
        val secret: Boolean = false,
        val settled: Boolean? = null,
        val coveredBy: String? = null,
        val chooser: LaunchChoice? = null,
        val opened: OpenedElsewhere? = null,
        val inProfile: String? = null,
        val profileUser: Int? = null,
        val requestedUser: Int? = null,
    ) : ActionResult

    data class Failed(val reason: String, val hint: String? = null) : ActionResult
}

const val APP_IN_USE_BY_OTHER_TASK = "app_in_use_by_other_task"

enum class AppWait { Free, TimedOut, WouldDeadlock, Unsupported }

interface ScreenPort {
    val appAccess: AppAccessPolicy get() = AppAccessPolicy.ALLOW
    suspend fun checkAppAccess() {}
    suspend fun snapshot(): ScreenSnapshot
    suspend fun peek(): ScreenSnapshot = snapshot()
    suspend fun screenshotPng(): ByteArray?
    suspend fun readVisibleText(): List<VisibleTextLine>? = null
    suspend fun tapRef(ref: String, snapshotId: String): ActionResult
    suspend fun tapXY(x: Int, y: Int): ActionResult
    suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = ActionResult.Failed(DOUBLE_TAP_UNSUPPORTED)
    suspend fun doubleTapXY(x: Int, y: Int): ActionResult = ActionResult.Failed(DOUBLE_TAP_UNSUPPORTED)
    suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult
    suspend fun clearText(ref: String?, snapshotId: String?): ActionResult
    suspend fun typeAt(x: Int, y: Int, text: String): ActionResult =
        tapXY(x, y).let { if (it is ActionResult.Ok) typeText(null, null, text) else it }
    suspend fun clearAt(x: Int, y: Int): ActionResult =
        tapXY(x, y).let { if (it is ActionResult.Ok) clearText(null, null) else it }
    suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = DEFAULT_SWIPE_MS): ActionResult
    suspend fun idleScroll(fraction: Double): Boolean = false
    suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = ActionResult.Failed("unsupported")
    suspend fun back(): ActionResult
    suspend fun pressKey(keyCode: Int): ActionResult
    suspend fun openApp(packageName: String, cold: Boolean = false): ActionResult
    suspend fun openAppCopy(packageName: String, userId: Int, cold: Boolean = false): ActionResult = ActionResult.Failed("unsupported")
    suspend fun awaitAppFree(packageName: String, userId: Int?, timeoutMs: Long): AppWait = AppWait.Unsupported
    suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult = ActionResult.Failed("unsupported")
    suspend fun shareText(packageName: String, text: String): ActionResult = ActionResult.Failed("unsupported")
    val canShareAudio: Boolean get() = false
    suspend fun shareAudio(packageName: String, path: String, text: String?): ActionResult = ActionResult.Failed("unsupported")
    val canShareImage: Boolean get() = false
    suspend fun shareImage(packageName: String, path: String, text: String?): ActionResult = ActionResult.Failed("unsupported")
    val canShareVideo: Boolean get() = false
    suspend fun shareVideo(packageName: String, path: String, text: String?): ActionResult = ActionResult.Failed("unsupported")
    suspend fun systemAction(action: SystemAction): SystemActionResult = SystemActionResult(ActionResult.Failed("unsupported"))
    suspend fun bulkCalendarInsert(events: List<SystemAction.AddCalendarEvent>): SystemActionResult =
        SystemActionResult(ActionResult.Failed(SystemActionResult.NOT_SUPPORTED))
    suspend fun setWheel(ref: String, snapshotId: String, value: String): WheelOutcome =
        WheelOutcome(false, null, null, 0, "none", error = "unsupported")
    suspend fun waitStable(timeoutMs: Long): Boolean
    suspend fun awaitChange(timeoutMs: Long): Boolean { delay(timeoutMs.coerceAtLeast(0)); return false }
    suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean = false
    suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? = null
    suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> =
        listOfNotNull(nextEvent(kind, packageName, durationMs))
    suspend fun systemCommand(command: String): SystemCommandResult? = null
    suspend fun listApps(): List<Pair<String, String>>
    suspend fun otherProfiles(): Map<String, List<String>> = emptyMap()
    suspend fun appCopies(): List<AppCopy> = emptyList()
    val afterTask: AfterTaskMarks? get() = null
    suspend fun takeUserApp(): ActionResult = ActionResult.Failed("unsupported")
    suspend fun presentToUser(): ActionResult = ActionResult.Failed("unsupported")
    suspend fun checkScreen(): ScreenCheck? = null
    suspend fun isProtected(): Boolean = false
    suspend fun skipScan(thorough: Boolean = true, ids: List<String> = emptyList()): SkipScan? = null
    val splashMemory: SplashMemory get() = SplashMemory.None
    suspend fun pageContent(cap: Int): Int? = null
    suspend fun clickSkip(key: Int): Boolean = false
    suspend fun tapSkip(x: Int, y: Int): Boolean = tapXY(x, y) is ActionResult.Ok
    fun uiChanges(): kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()
    suspend fun frameGrid(): FrameGrid? = null
}
