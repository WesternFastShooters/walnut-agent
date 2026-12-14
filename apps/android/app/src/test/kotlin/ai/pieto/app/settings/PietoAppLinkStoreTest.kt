package ai.pieto.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PietoAppLinkStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun journalRespectsEnabledDigestWhitelistSelfFilterAndDedup() {
        val journal = AppLinkJournal(File(tmp.root, "applink-notices.jsonl"))
        val ownPkg = "ai.pieto.app"
        val now = 1_700_000_000_000L

        val baseCfg = AppLinkConfig(
            enabled = true,
            dailyDigest = true,
            allowedPackages = setOf("com.tencent.mm"),
        )

        // Disabled -> ignored
        assertFalse(
            journal.appendIfEligible(
                baseCfg.copy(enabled = false),
                ownPkg,
                CapturedNotice(now, "com.tencent.mm", "Alice", "Hello"),
                now,
            ),
        )
        // Daily digest off -> ignored
        assertFalse(
            journal.appendIfEligible(
                baseCfg.copy(dailyDigest = false),
                ownPkg,
                CapturedNotice(now, "com.tencent.mm", "Alice", "Hello"),
                now,
            ),
        )
        // Non-whitelisted package -> ignored
        assertFalse(
            journal.appendIfEligible(
                baseCfg,
                ownPkg,
                CapturedNotice(now, "com.other.app", "Promo", "Sale"),
                now,
            ),
        )
        // Self package -> ignored even if accidentally added
        assertFalse(
            journal.appendIfEligible(
                baseCfg.copy(allowedPackages = setOf(ownPkg)),
                ownPkg,
                CapturedNotice(now, ownPkg, "Pieto", "Self"),
                now,
            ),
        )
        // Whitelisted -> stored
        assertTrue(
            journal.appendIfEligible(
                baseCfg,
                ownPkg,
                CapturedNotice(now, "com.tencent.mm", "Alice", "Lunch at 12?"),
                now,
            ),
        )
        // Immediate duplicate within 2s -> deduplicated
        assertFalse(
            journal.appendIfEligible(
                baseCfg,
                ownPkg,
                CapturedNotice(now + 500L, "com.tencent.mm", "Alice", "Lunch at 12?"),
                now + 500L,
            ),
        )
        assertEquals(1, journal.countRecent(now + 1_000L))
        assertEquals("Lunch at 12?", journal.listRecent(now + 1_000L).single().text)

        // Clear wipes persisted file
        journal.clear()
        assertEquals(0, journal.countRecent(now + 1_000L))
    }

    @Test
    fun journalPrunesEntriesOlderThan48Hours() {
        val journal = AppLinkJournal(File(tmp.root, "applink-ttl.jsonl"))
        val cfg = AppLinkConfig(enabled = true, dailyDigest = true, allowedPackages = setOf("com.app"))
        val t0 = 1_700_000_000_000L
        assertTrue(journal.appendIfEligible(cfg, "ai.pieto.app", CapturedNotice(t0, "com.app", "Old", "Expired"), t0))

        val tLater = t0 + 49L * 60 * 60 * 1000
        assertEquals(0, journal.countRecent(tLater))
    }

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
    fun appLinkLevelCyclesCleanly() {
        assertEquals(AppLinkLevel.Balanced, AppLinkLevel.Conservative.next())
        assertEquals(AppLinkLevel.Proactive, AppLinkLevel.Balanced.next())
        assertEquals(AppLinkLevel.Conservative, AppLinkLevel.Proactive.next())
        assertEquals(AppLinkLevel.Balanced, AppLinkLevel.parse("适中"))
        assertEquals(AppLinkLevel.Proactive, AppLinkLevel.parse("Proactive"))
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

        // Turning off all apps automatically unbinds NotificationListenerService
        val allOff = withWechat.withListenTargets(smsEnabled = false, allowedPackages = emptySet())
        assertFalse(allOff.smsEnabled)
        assertFalse(allOff.enabled)
        assertFalse(allOff.shouldBindNoticeListener)
        assertEquals(0, allOff.activeListenCount)
    }
}
