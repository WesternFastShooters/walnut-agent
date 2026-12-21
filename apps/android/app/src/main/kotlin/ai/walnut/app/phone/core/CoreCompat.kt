package ai.walnut.app.phone.core

import android.net.Uri
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.random.Random

class ShareableFile(val uri: Uri, val mime: String)

const val PHONE_SNAPSHOT_PREFIX = "p"

internal suspend inline fun <T> screenAttempt(body: () -> T): T? = try {
    body()
} catch (e: CancellationException) {
    throw e
} catch (e: AppAccessDenied) {
    throw e
} catch (_: Exception) {
    null
}

internal object AdbConnectPort {
    const val TCPIP_PORT = 5555
}

internal val LOCATED_REF = Regex("^@v\\d+$")

internal object Feedback {
    private val messages = mapOf(
        "type.point_not_typed" to "这个位置没有收到输入，请重新确认输入框位置后再试。",
        "type.unseen_not_focused" to "当前界面没有输入框焦点，请先点击输入框再输入。",
        "type.unseen_pasted" to "已通过剪贴板粘贴输入。",
        "clear.point_not_cleared" to "这个位置无法清空，请重新确认输入框位置。",
        "clear.unseen_not_focused" to "当前界面没有输入框焦点，无法清空。",
        "clear.unseen_cleared" to "已全选并删除当前输入框内容。",
        "type.point_switched" to "点击该位置触发了页面跳转到 {pkg}，未执行输入。",
    )

    operator fun get(key: String): String = messages[key] ?: key

    fun format(key: String, vararg args: Pair<String, Any?>): String {
        var out = get(key)
        for ((k, v) in args) {
            out = out.replace("{$k}", v?.toString().orEmpty())
        }
        return out
    }
}

class StepTimer : AbstractCoroutineContextElement(StepTimer) {
    enum class Part { Settle, Type, Read, Shot, Ocr, Gesture }

    private val spent = Array(Part.entries.size) { AtomicLong() }
    private val depth = AtomicInteger()

    fun ms(part: Part): Long = spent[part.ordinal].get()
    val settleMs: Long get() = ms(Part.Settle)
    val typeMs: Long get() = ms(Part.Type)

    companion object Key : CoroutineContext.Key<StepTimer> {
        suspend fun <T> measure(part: Part, block: suspend () -> T): T {
            val t = coroutineContext[StepTimer] ?: return block()
            if (t.depth.getAndIncrement() > 0) return try { block() } finally { t.depth.decrementAndGet() }
            val start = System.nanoTime()
            try {
                return block()
            } finally {
                t.spent[part.ordinal].addAndGet((System.nanoTime() - start) / 1_000_000)
                t.depth.decrementAndGet()
            }
        }

        suspend fun <T> settle(block: suspend () -> T): T = measure(Part.Settle, block)

        suspend fun <T> typing(block: suspend () -> T): T = measure(Part.Type, block)
    }
}

internal fun <T> onDaemonThread(name: String, block: () -> T): CompletableFuture<T> = CompletableFuture<T>().also { f ->
    Thread({ runCatching(block).fold({ f.complete(it) }, { f.completeExceptionally(it) }) }, name).apply { isDaemon = true }.start()
}

internal fun drainBounded(stream: InputStream, limit: Int): Pair<ByteArray, Long> =
    OutputCollector(limit).also { runCatching { it.drain(stream) } }.snapshot()

internal class OutputCollector(private val limit: Int) {
    private val kept = ByteArrayOutputStream(minOf(limit, READ_CHUNK))
    private var dropped = 0L

    fun drain(input: InputStream) {
        val buf = ByteArray(READ_CHUNK)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            synchronized(this) {
                val room = limit - kept.size()
                if (room > 0) kept.write(buf, 0, minOf(n, room))
                if (n > room) dropped += n - maxOf(room, 0)
            }
        }
    }

    @Synchronized fun snapshot(): Pair<ByteArray, Long> = kept.toByteArray() to dropped

    private companion object {
        const val READ_CHUNK = 64 * 1024
    }
}

object PermissionCommands {
    const val WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"
    const val READ_ACCESSIBILITY = "settings get secure enabled_accessibility_services"
    const val EXIT_MARK = "__walnut_exit="

    fun accessibilityService(pkg: String): String {
        val service = "ai.walnut.app.phone.a11y.PhoneA11yService"
        return "$pkg/${if (service.startsWith("$pkg.")) service.removePrefix(pkg) else service}"
    }

    fun grantWriteSecureSettings(pkg: String) = "pm grant $pkg $WRITE_SECURE_SETTINGS"
    fun revokeWriteSecureSettings(pkg: String) = "pm revoke $pkg $WRITE_SECURE_SETTINGS"
    fun whitelistAdd(pkg: String) = "cmd deviceidle whitelist +$pkg"
    fun whitelistRemove(pkg: String) = "cmd deviceidle whitelist -$pkg"

    fun writeAccessibility(list: String): List<String> =
        if (list.isEmpty()) listOf("settings delete secure enabled_accessibility_services", "settings put secure accessibility_enabled 0")
        else listOf("settings put secure enabled_accessibility_services ${quote(list)}", "settings put secure accessibility_enabled 1")

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    fun checked(command: String): String = "$command 2>&1; echo $EXIT_MARK\$?"
    fun exitCode(output: String): Int? =
        output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(EXIT_MARK) }?.removePrefix(EXIT_MARK)?.toIntOrNull()
}

object AccessibilityList {
    fun entries(raw: String?): List<String> {
        val v = raw?.trim().orEmpty()
        if (v == "null") return emptyList()
        return v.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun contains(raw: String?, component: String): Boolean = entries(raw).any { same(it, component) }

    fun with(raw: String?, component: String): String {
        val list = entries(raw)
        return (if (list.any { same(it, component) }) list else list + component).joinToString(":")
    }

    fun without(raw: String?, component: String): String = entries(raw).filterNot { same(it, component) }.joinToString(":")

    private fun same(a: String, b: String) = expand(a) == expand(b)

    private fun expand(c: String): String {
        if ('/' !in c) return c
        val pkg = c.substringBefore('/')
        val cls = c.substringAfter('/')
        return if (cls.startsWith('.')) "$pkg/$pkg$cls" else c
    }
}

enum class AppCategory {
    Finance, Social, Game, Shopping, Productivity, Media, Other, Unknown
}

data class AppClassification(val category: AppCategory, val reason: String = "", val manual: Boolean = false)

data class AppAccessState(
    val blocked: Set<String> = emptySet(),
    val shareAllowed: Set<String> = emptySet(),
    val classifications: Map<String, AppClassification> = emptyMap(),
    val available: Boolean = true,
    val revision: Long = 0,
) {
    fun denial(packageName: String?): AppAccessDenied? = when {
        !available -> AppAccessDenied("app_access_unavailable", null)
        packageName.isNullOrBlank() && blocked.isNotEmpty() -> AppAccessDenied("app_access_unverified", null)
        packageName in blocked -> AppAccessDenied("app_blocked", packageName)
        else -> null
    }

    fun canShare(packageName: String): Boolean = available && (packageName !in blocked || packageName in shareAllowed)
}

fun interface AppAccessPolicy {
    fun current(): AppAccessState

    companion object {
        val ALLOW = AppAccessPolicy { AppAccessState() }
    }
}

class AppAccessDenied(val code: String, val packageName: String?) : RuntimeException(
    when (code) {
        "app_blocked" ->
            "Application $packageName is disabled by the user in Settings. Do not retry it or bypass it."
        "app_access_protected" ->
            "This is an authorization or screen-sharing interface that only the user may operate."
        "app_access_unavailable" ->
            "Application access settings are unavailable."
        else ->
            "Cannot verify which application is in front."
    },
) {
    companion object {
        fun isAppAccessCode(code: String): Boolean = code == "app_blocked" || code.startsWith("app_access_")
    }
}

object Pace {
    fun pick(random: Random, r: LongRange): Long = if (r.first >= r.last) r.first else random.nextLong(r.first, r.last + 1)
    fun pick(random: Random, r: IntRange): Int = if (r.first >= r.last) r.first else random.nextInt(r.first, r.last + 1)
    fun bow(random: Random, dist: Double, fraction: Double, maxPx: Double): Double =
        min(dist * fraction, maxPx) * random.nextDouble(-1.0, 1.0)

    fun control(from: Pair<Double, Double>, to: Pair<Double, Double>, bow: Double): Pair<Double, Double> {
        val (x0, y0) = from
        val (x1, y1) = to
        val dist = hypot(x1 - x0, y1 - y0)
        if (dist == 0.0) return (x0 + x1) / 2 to (y0 + y1) / 2
        return (x0 + x1) / 2 - (y1 - y0) / dist * bow to (y0 + y1) / 2 + (x1 - x0) / dist * bow
    }

    fun bezier(from: Pair<Double, Double>, control: Pair<Double, Double>, to: Pair<Double, Double>, t: Double): Pair<Double, Double> {
        val u = 1 - t
        return (u * u * from.first + 2 * u * t * control.first + t * t * to.first) to
            (u * u * from.second + 2 * u * t * control.second + t * t * to.second)
    }

    fun ease(t: Double) = t * t * (3 - 2 * t)
}

class AfterTaskMarks {
    data class Mark(val packageName: String, val userId: Int?, val keep: Boolean, val reason: String) {
        val key: String get() = key(packageName, userId)
    }

    private val marks = LinkedHashMap<String, Mark>()

    @Synchronized
    fun mark(packageName: String, userId: Int?, keep: Boolean, reason: String): Mark? {
        val m = Mark(packageName, userId, keep, reason)
        return marks.remove(m.key).also { marks[m.key] = m }
    }

    @Synchronized
    fun all(): List<Mark> = marks.values.toList()
    fun keepKeys(): List<String> = all().filter { it.keep }.map { it.key }
    fun closeKeys(): List<String> = all().filter { !it.keep }.map { it.key }

    companion object {
        fun key(packageName: String, userId: Int?): String = if (userId == null) packageName else "$packageName@$userId"
    }
}

data class A11yObservation(val enabled: Boolean, val connected: Boolean) {
    val stuck: Boolean get() = !connected
}

enum class CredentialKind { Pin, Password }

class DeviceCredential(val kind: CredentialKind, val value: CharArray, val revision: String = "") : AutoCloseable {
    override fun close() { value.fill('\u0000') }
    override fun toString() = "DeviceCredential($kind, redacted)"

    companion object {
        fun valid(kind: CredentialKind, value: CharArray): Boolean = when (kind) {
            CredentialKind.Pin -> value.size in 4..16 && value.all { it in '0'..'9' }
            CredentialKind.Password -> value.size in 4..64 && value.all { it in ' '..'~' }
        }
    }
}

data class ElementLocator(
    val role: String,
    val name: String,
    val resourceId: String?,
    val centerX: Int,
    val centerY: Int,
    val context: String?,
    val hint: Boolean = false,
    val inList: Boolean = false,
)

sealed interface Relocation {
    data class Found(val index: Int) : Relocation
    data object Moved : Relocation
    data object Ambiguous : Relocation
    data object Gone : Relocation
}

const val RELOCATE_MAX_SHIFT = 0.15
const val SAME_SPOT_SHIFT = 0.02

fun relocate(previous: ElementLocator, before: List<ElementLocator>, after: List<ElementLocator>, shortSide: Int): Relocation {
    if (previous.name.isBlank() && previous.resourceId.isNullOrBlank()) return Relocation.Ambiguous
    val spot = shortSide * SAME_SPOT_SHIFT
    val still by lazy { stationary(before, after, spot) }
    fun same(e: ElementLocator) = e.role == previous.role && e.name == previous.name && e.resourceId == previous.resourceId
    val candidates = after.withIndex().filter { same(it.value) }
    if (candidates.isEmpty()) {
        if (previous.resourceId.isNullOrBlank() || !still) return Relocation.Gone
        val inPlace = after.withIndex().filter { (_, e) ->
            e.role == previous.role && e.resourceId == previous.resourceId && shift(e, previous) <= spot
        }
        val found = inPlace.singleOrNull() ?: return Relocation.Gone
        val renamedAlike = previous.hint || stripDigits(found.value.name) == stripDigits(previous.name)
        return if (renamedAlike) Relocation.Found(found.index) else Relocation.Gone
    }
    if (candidates.size > 1 || before.count(::same) > 1) return Relocation.Ambiguous
    val (index, found) = candidates.single()
    val moved = shift(found, previous)
    if (moved > shortSide * RELOCATE_MAX_SHIFT) return Relocation.Moved
    if (found.context != previous.context && !(still && moved <= spot && !previous.inList)) return Relocation.Moved
    return Relocation.Found(index)
}

private fun stripDigits(s: String) = s.filterNot { it.isDigit() || it.isWhitespace() }

private fun shift(a: ElementLocator, b: ElementLocator) =
    hypot((a.centerX - b.centerX).toDouble(), (a.centerY - b.centerY).toDouble())

internal fun stationary(before: List<ElementLocator>, after: List<ElementLocator>, spot: Double): Boolean {
    fun key(e: ElementLocator) = Triple(e.role, e.name, e.resourceId)
    val afterByKey = after.filter { it.name.isNotBlank() }.groupBy(::key)
    var shared = 0
    var inPlace = 0
    for ((k, list) in before.filter { it.name.isNotBlank() }.groupBy(::key)) {
        val a = afterByKey[k]?.singleOrNull() ?: continue
        if (list.size != 1) continue
        shared++
        if (shift(list[0], a) <= spot) inPlace++
    }
    return shared >= 2 && inPlace >= shared * 0.8
}

interface TextField {
    fun read(): String?
    fun write(text: String): Boolean
    fun retry(text: String): Boolean = write(text)
}

private fun normText(s: String) = s.filterNot { it.isWhitespace() }

fun ambiguousFieldReadback(shown: String, placeholder: String?, typing: String?): Boolean {
    val label = placeholder?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val wanted = typing?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val value = shown.trim()
    if (!value.startsWith(label) || !value.endsWith(wanted)) return false
    val separatorLength = value.length - label.length - wanted.length
    if (separatorLength <= 0) return false
    return value.substring(label.length, label.length + separatorLength).all { it.isWhitespace() }
}

suspend fun typeAndVerify(
    field: TextField,
    text: String,
    attempts: Int = 2,
    settle: suspend () -> Unit = {},
    reacted: () -> Boolean = { false },
    secret: Boolean = false,
): Verification {
    if (secret) {
        return if (field.write(text)) Verification.UNKNOWN else Verification.MISMATCH
    }
    val want = normText(text)
    var baseline = field.read() ?: run {
        return if (field.write(text)) Verification.UNKNOWN else Verification.MISMATCH
    }
    if (want.isNotEmpty() && normText(baseline) == want) {
        val cleared = field.write("")
        settle()
        baseline = field.read() ?: return if (cleared) Verification.UNKNOWN else Verification.MISMATCH
        if (normText(baseline) == want) {
            return if (field.write(text)) Verification.UNKNOWN else Verification.MISMATCH
        }
    }
    var stuck = true
    var wrote = false
    repeat(attempts) { attempt ->
        val accepted = if (attempt == 0) field.write(text) else field.retry(text)
        if (!accepted) return@repeat
        wrote = true
        settle()
        val actual = field.read() ?: return Verification.UNKNOWN
        if (normText(actual) == want) return Verification.MATCH
        if (actual != baseline) stuck = false
    }
    return if (wrote && stuck && reacted()) Verification.UNKNOWN else Verification.MISMATCH
}

@Suppress("EnumEntryName")
enum class IrrevAction { send, pay, delete, order, submit, other }

enum class GateTarget { Tap, FileControl, Enter, Key, Swipe, Interact }

internal object NumericKeypadEditing {
    private val keyNames = (0..9).map(Int::toString) + "."
    private val backspaceNames = setOf("删除", "退格", "backspace", "delete")
    private val confirmNames = setOf("确定", "完成", "ok", "confirm")
    private val priceFieldNames = listOf("价格设置", "原价设置", "库存设置")

    fun edits(target: UiElement, screen: ScreenSnapshot): Boolean {
        if (screen.changedDuringRead || screen.protected || !screen.hasWindow) return false
        val targetName = name(target)
        if (targetName !in backspaceNames && targetName !in confirmNames) return false
        if (!validButton(target)) return false
        if (target.resourceId?.let(IrreversibleDetector::matchResource) != null) return false
        val keys = screen.elements.filter { validButton(it) && name(it) in keyNames }
            .groupBy(::name)
        if (keyNames.any { keys[it]?.size != 1 }) return false
        val digits = keyNames.associateWith { keys.getValue(it).single() }
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"))
        val columns = rows.first().map { x(digits.getValue(it)) }
        val rowY = rows.map { row -> row.map { y(digits.getValue(it)) }.average().toInt() }
        if (columns.zipWithNext().any { (left, right) -> right - left < 60 }) return false
        if (rowY.zipWithNext().any { (top, bottom) -> bottom - top !in 30..200 }) return false
        for ((rowIndex, row) in rows.withIndex()) {
            for ((column, key) in row.withIndex()) {
                val element = digits.getValue(key)
                if (abs(x(element) - columns[column]) > 30 || abs(y(element) - rowY[rowIndex]) > 30) return false
            }
        }
        val zero = digits.getValue("0")
        val dot = digits.getValue(".")
        if (abs(x(zero) - columns[1]) > 30 || abs(x(dot) - columns[0]) > 30) return false
        if (abs(y(zero) - y(dot)) > 30 || y(zero) - rowY.last() !in 30..200) return false
        val firstKeyTop = digits.values.minOf { it.bounds[1] }
        if (firstKeyTop < 500 || digits.values.maxOf { it.bounds[3] } - firstKeyTop > 500) return false

        val rightEdge = digits.values.maxOf { it.bounds[2] }
        val maxWidth = digits.values.maxOf { it.bounds[2] - it.bounds[0] }
        val maxHeight = digits.values.maxOf { it.bounds[3] - it.bounds[1] }
        if (target.bounds[0] < rightEdge || target.bounds[2] - target.bounds[0] > maxWidth * 2) return false
        if (target.bounds[3] - target.bounds[1] > maxHeight * 3) return false

        if (targetName in backspaceNames) return y(target) in (rowY.first() - 30)..(rowY[1] + 30)
        if (y(target) !in (rowY.last() - 30)..(y(zero) + 30)) return false
        if (priceFieldNames.any { field -> screen.elements.none {
                name(it).startsWith(field) && it.bounds.size == 4 && it.bounds[3] < firstKeyTop
            } }) return false
        if (IrreversibleDetector.paymentPage(screen) != null) return false
        return screen.elements.none {
            it !== target && !(name(it) in backspaceNames && validButton(it) &&
                it.resourceId?.let(IrreversibleDetector::matchResource) == null &&
                it.bounds[0] >= rightEdge && y(it) in (rowY.first() - 30)..(rowY[1] + 30)) &&
                (IrreversibleDetector.matchName(it.name) != null ||
                    it.resourceId?.let(IrreversibleDetector::matchResource) != null)
        }
    }

    private fun validButton(element: UiElement): Boolean = element.clickable && !element.editable &&
        UiStates.DISABLED !in element.states &&
        element.bounds.size == 4 && element.bounds[0] in 0..998 && element.bounds[1] in 0..998 &&
        element.bounds[2] in (element.bounds[0] + 1)..999 &&
        element.bounds[3] in (element.bounds[1] + 1)..999

    private fun name(element: UiElement): String = Hant.fold(element.name).filterNot(Char::isWhitespace).lowercase()
    private fun x(element: UiElement): Int = (element.bounds[0] + element.bounds[2]) / 2
    private fun y(element: UiElement): Int = (element.bounds[1] + element.bounds[3]) / 2
}
