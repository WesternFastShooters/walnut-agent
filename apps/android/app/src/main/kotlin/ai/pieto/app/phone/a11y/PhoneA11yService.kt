// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// Ported from ccch1mneyyy/dsh-Go for Pieto (no floating overlay window; status/confirm/handoff
// are bridged via PietoBubbleGate into Pieto's fixed embedded PhoneLiveBubbleCard).

package ai.pieto.app.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import ai.pieto.app.phone.PhoneRegistry
import ai.pieto.app.phone.PhoneTasks

/**
 * Pieto's accessibility service (same process as the app), powered by DSH-Go's real
 * [MainScreenDriver] + [EventClock] + [EventTexts] + [FocusInputObservation].
 * While connected it registers [MainScreenDriver] as [PhoneRegistry.mainDriver] and stops
 * active tasks immediately on screen-off, unbind, or destroy.
 */
class PhoneA11yService : AccessibilityService() {
    internal val clock = EventClock()
    internal val eventTexts = EventTexts()
    internal val focusInputObservation = FocusInputObservation()
    private var focusInputMethod: FocusInputMethod33? = null
    private var focusInputRetired = false

    @android.annotation.TargetApi(33)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod =
        FocusInputMethod33(this, focusInputObservation).also {
            focusInputMethod = it
            if (destroyed || focusInputRetired) focusInputObservation.retire()
        }

    @android.annotation.TargetApi(33)
    internal fun captureFocusInput(): FocusCapturedInput33? {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        if (destroyed || instance !== this || PhoneRegistry.mainDriver !== driver || driver == null) return null
        return focusInputMethod?.capture()
    }

    private var overlay: ControlOverlay? = null
    private var driver: MainScreenDriver? = null
    private var receiverRegistered = false
    private var destroyed = false

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                stopAll("屏幕关闭了", PhoneTasks.StopSource.SCREEN_OFF)
            }
        }
    }

    override fun onServiceConnected() {
        if (destroyed) return
        super.onServiceConnected()
        instance?.takeIf { it !== this }?.teardown("无障碍连接已更换")
        if (driver != null) teardown("无障碍连接已更换")
        if (focusInputRetired) {
            if (Build.VERSION.SDK_INT >= 33) focusInputMethod?.reconnect()
            focusInputRetired = false
        }
        val o = ControlOverlay(this)
        val d = MainScreenDriver(this, o)
        overlay = o
        driver = d
        instance = this
        PhoneRegistry.mainDriver = d
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOff, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "screen-off receiver", e)
        }
        Log.i(TAG, "accessibility service connected")
        PhoneRegistry.controlListener?.onAccessibilityChanged(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) eventTexts.record(event)
        clock.tick(event?.packageName, event?.eventType)
        if (event != null && invalidatesVisual(event.eventType) {
                overlay?.ownsWindow(event.windowId) == true
            }
        ) {
            driver?.windowChanged()
        }
    }

    override fun onInterrupt() {
        Log.i(TAG, "accessibility feedback interrupted; phone task unchanged")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown("无障碍服务已关闭")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        destroyed = true
        teardown("无障碍服务已停止")
        super.onDestroy()
    }

    internal fun stopAll(
        reason: String,
        source: PhoneTasks.StopSource = PhoneTasks.StopSource.ENVIRONMENT,
    ) {
        try {
            PhoneRegistry.controlListener?.onStopAllRequested(reason, source)
        } finally {
            driver?.abort()
            overlay?.stopAll()
        }
    }

    private fun teardown(reason: String) {
        focusInputObservation.retire()
        focusInputRetired = true
        if (instance !== this && driver == null) return
        val d = driver
        val o = overlay
        if (PhoneRegistry.mainDriver === d) PhoneRegistry.mainDriver = null
        if (instance === this) instance = null
        try {
            PhoneRegistry.controlListener?.onStopAllRequested(reason)
        } finally {
            d?.abort()
            o?.destroy()
            d?.close()
            if (receiverRegistered) {
                runCatching { unregisterReceiver(screenOff) }
                receiverRegistered = false
            }
            driver = null
            overlay = null
            Log.i(TAG, "accessibility service gone: $reason")
            PhoneRegistry.controlListener?.onAccessibilityChanged(false)
        }
    }

    companion object {
        private const val TAG = "PietoA11y"

        internal fun invalidatesVisual(eventType: Int, ownOverlay: () -> Boolean): Boolean =
            (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) && !ownOverlay()

        @Volatile
        var instance: PhoneA11yService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun component(context: Context) = ComponentName(context.packageName, PhoneA11yService::class.java.name)

        fun isEnabled(context: Context): Boolean {
            val list = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            } catch (_: Exception) {
                null
            } ?: return false
            val me = component(context)
            return list.split(':').any { entry -> ComponentName.unflattenFromString(entry.trim()) == me }
        }
    }
}
