package ai.walnut.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WalnutAppLinkStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun usageStoreAccumulatesAndResetsOnNewDay() {
        val store = AppLinkUsageStore(File(tmp.root, "usage.json"))

        val init = store.read(today = "2026-12-14")
        assertEquals(0L, init.tokensUsed)
        assertEquals(0, init.callsUsed)

        val after1 = store.record(tokensDelta = 1_500L, callsDelta = 1, today = "2026-12-14")
        assertEquals(1_500L, after1.tokensUsed)
        assertEquals(1, after1.callsUsed)

        val after2 = store.record(tokensDelta = 2_300L, callsDelta = 2, today = "2026-12-14")
        assertEquals(3_800L, after2.tokensUsed)
        assertEquals(3, after2.callsUsed)

        // Next day resets to zero automatically
        val nextDay = store.read(today = "2026-12-15")
        assertEquals(0L, nextDay.tokensUsed)
        assertEquals(0, nextDay.callsUsed)
    }

    @Test
    fun listenTargetsAutoSyncMasterFlagAndNoticeBinding() {
        val empty = AppLinkConfig()
        assertEquals(0, empty.activeListenCount)
        assertFalse(empty.shouldBindNoticeListener)

        // Enabling only SMS does NOT bind NotificationListenerService
        val smsOnly = empty.withListenTargets(smsEnabled = true, allowedPackages = emptySet())
        assertTrue(smsOnly.smsEnabled)
        assertFalse(smsOnly.enabled)
        assertFalse(smsOnly.shouldBindNoticeListener)
        assertEquals(1, smsOnly.activeListenCount)

        // Enabling any app binds NotificationListenerService automatically
        val withWechat = smsOnly.withListenTargets(allowedPackages = setOf("com.tencent.mm"))
        assertTrue(withWechat.enabled)
        assertTrue(withWechat.shouldBindNoticeListener)
        assertEquals(2, withWechat.activeListenCount)

        // Enabling ambient listening increments activeListenCount without affecting notice binding
        val withAmbient = withWechat.withListenTargets(ambientListeningEnabled = true)
        assertTrue(withAmbient.ambientListeningEnabled)
        assertTrue(withAmbient.shouldBindNoticeListener)
        assertEquals(3, withAmbient.activeListenCount)

        // Turning off all apps automatically unbinds NotificationListenerService
        val allOff = withAmbient.withListenTargets(
            smsEnabled = false,
            ambientListeningEnabled = false,
            allowedPackages = emptySet(),
        )
        assertFalse(allOff.smsEnabled)
        assertFalse(allOff.ambientListeningEnabled)
        assertFalse(allOff.enabled)
        assertFalse(allOff.shouldBindNoticeListener)
        assertEquals(0, allOff.activeListenCount)

        // Enabling ONLY ambient listening does not require third-party allowedPackages (config.enabled == false)
        val ambientOnly = empty.withListenTargets(ambientListeningEnabled = true)
        assertTrue(ambientOnly.ambientListeningEnabled)
        assertFalse(ambientOnly.enabled)
        assertFalse(ambientOnly.shouldBindNoticeListener)
        assertEquals(1, ambientOnly.activeListenCount)
        assertTrue(WalnutAmbientAudioService.shouldRun(ambientOnly, hasAudioPermission = true))
        assertFalse(WalnutAmbientAudioService.shouldRun(ambientOnly, hasAudioPermission = false))
        assertFalse(WalnutAmbientAudioService.shouldRun(allOff, hasAudioPermission = true))
    }

    @Test
    fun notificationCapabilityFilterExcludesCalculatorsAndIncludesMessagingApps() {
        // Android 13+ app declaring POST_NOTIFICATIONS -> included
        assertTrue(
            WalnutAppLinkStore.hasNotificationCapability(
                targetSdkVersion = 34,
                requestedPermissions = listOf("android.permission.POST_NOTIFICATIONS", "android.permission.INTERNET"),
                packageName = "com.tencent.mm",
            ),
        )
        // Android 13+ calculator without POST_NOTIFICATIONS -> excluded
        assertFalse(
            WalnutAppLinkStore.hasNotificationCapability(
                targetSdkVersion = 34,
                requestedPermissions = listOf("android.permission.VIBRATE"),
                packageName = "com.thirdparty.calculator",
            ),
        )
        // Legacy (< API 33) calculator without POST_NOTIFICATIONS -> excluded
        assertFalse(
            WalnutAppLinkStore.hasNotificationCapability(
                targetSdkVersion = 31,
                requestedPermissions = listOf("android.permission.VIBRATE"),
                packageName = "com.thirdparty.calculator",
            ),
        )
        // Legacy (< API 33) chat/delivery app with INTERNET -> included
        assertTrue(
            WalnutAppLinkStore.hasNotificationCapability(
                targetSdkVersion = 31,
                requestedPermissions = listOf("android.permission.INTERNET"),
                packageName = "com.sankuai.meituan",
            ),
        )
    }
}
