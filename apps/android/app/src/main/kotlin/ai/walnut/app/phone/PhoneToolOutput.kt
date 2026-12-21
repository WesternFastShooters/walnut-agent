package ai.walnut.app.phone

/** What a tool call returns to the model: one text block, optionally an image, and the error flag. */
class ToolOutput(
    val text: String,
    val isError: Boolean = false,
    val image: ByteArray? = null,
    val imageMime: String? = null,
    internal var openedPackage: String? = null,
    internal val isSafetyRefusal: Boolean = false,
)

/** Host attribution, separate from tool arguments. It is not an approval or a task lease. */
data class PhoneCaller(val sessionId: String, val runId: String, val callId: String, val runLifecycle: Int = 0) {
    companion object {
        const val META_KEY = "walnut/phone-caller"

        fun identifier(value: Any?): String? = (value as? String)?.takeIf {
            it.length in 1..256 && it.none { c -> c < ' ' || c == '\u007f' }
        }
    }
}
