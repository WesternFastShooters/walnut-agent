package ai.pieto.app.phone.a11y

import ai.pieto.app.phone.PietoBubbleGate

/**
 * Lightweight no-overlay adapter for [MainScreenDriver], [Actuator], [ScreenShooter], and
 * [PhoneA11yService]. Pieto renders all live status, screen previews, confirmations, and handoffs
 * inside its fixed embedded Compose `PhoneLiveBubbleCard` rather than drawing a floating draggable
 * overlay window on top of other apps.
 */
internal class ControlOverlay(@Suppress("UNUSED_PARAMETER") service: PhoneA11yService) {
    @Volatile var paused: Boolean = false
    @Volatile var editing: Boolean = false

    fun setPassThrough(@Suppress("UNUSED_PARAMETER") passThrough: Boolean) {}

    fun hideForCapture(@Suppress("UNUSED_PARAMETER") hide: Boolean) {}

    fun hideForCaptureWithReceipt(): Set<Int> = emptySet()

    fun ownsWindow(@Suppress("UNUSED_PARAMETER") windowId: Int): Boolean = false

    fun onWindowsChanged() {}

    fun onConfigurationChanged() {}

    fun stopAll() {
        PietoBubbleGate.shared.abortAll("service_stopped")
    }

    fun destroy() {}
}
