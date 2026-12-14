package ai.pieto.app.phone.a11y

import android.content.Context

/**
 * Minimal compatibility hook for [ai.pieto.app.phone.background.PrivilegedKeepJob].
 * Pieto lets the user manage Accessibility settings directly rather than auto-writing Secure settings.
 */
internal object A11yKeeper {
    fun check(context: Context): Boolean = false
}
