package ai.walnut.app.phone

import ai.walnut.app.phone.a11y.PhoneA11yService
import ai.walnut.app.phone.background.BackgroundControl
import ai.walnut.app.phone.shell.AndroidShellController
import ai.walnut.app.phone.setup.WalnutPhoneSetupManager
import ai.walnut.app.phone.shell.HelperHub
import android.app.KeyguardManager
import android.content.Context
import java.time.ZoneId

/** Compatibility stubs expected by untouched `SystemApi.kt` & `SystemActions.kt`. */
object PhoneTasks {
    const val STOPPED_MESSAGE = "已停止"

    class SystemDispatch {
        fun commitStart(): Boolean = true
        fun commitNotice(): Boolean = true
    }
}

internal object PhoneRegistry {
    @Volatile
    var mainDriver: Any? = null
}

/**
 * Single process-wide host environment owning Mika's HelperHub, VirtualDisplay engine,
 * BubbleGate, Photos, and SystemActions for Walnut's PhoneBridgeServer and Settings UI.
 */
class WalnutPhoneEnv(context: Context) {
    private val app = context.applicationContext
    val installedPackage: String = app.packageName

    val helperHub: HelperHub = HelperHub.get(app)
    val background: BackgroundControl = BackgroundControl.get(app)
    val shell: AndroidShellController = AndroidShellController(app)
    val bubbleGate: WalnutBubbleGate = WalnutBubbleGate.shared
    val photos: PhonePhotos = PhonePhotos(app)
    val systemActions: SystemActions = SystemActions(app)
    val engine: WalnutMikaPhoneEngine = WalnutMikaPhoneEngine(
        context = app,
        helperHub = helperHub,
        bubbleGate = bubbleGate,
        systemActions = systemActions,
    )

    init {
        instance = this
        WalnutPhoneSetupManager.start(app)
    }

    fun backgroundStatus(): Map<String, Any?> = background.status()
    fun shellStatus(): Map<String, Any?> = shell.status()
    fun isA11yConnected(): Boolean = PhoneA11yService.isConnected()

    fun isLocked(): Boolean = runCatching {
        val km = app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        km?.isKeyguardLocked == true
    }.getOrDefault(false)

    fun zone(): ZoneId = ZoneId.systemDefault()

    fun stopActiveTask(taskId: String?, reason: String = "user_stop") {
        engine.stopTask(taskId, reason)
    }

    fun shutdown() {
        engine.shutdown()
        if (instance === this) {
            instance = null
        }
    }

    companion object {
        @Volatile
        private var instance: WalnutPhoneEnv? = null

        fun peek(): WalnutPhoneEnv? = instance
    }
}
