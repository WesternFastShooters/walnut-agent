package ai.pieto.app.phone

import ai.pieto.app.phone.core.HandoffNonces
import ai.pieto.app.phone.core.HelperHandoff
import ai.pieto.app.phone.core.NonceSlots
import ai.pieto.app.phone.core.NonceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaHelperHandoffTest {
    @Test
    fun usbScriptWrapsBodyInMainAndUsesPietoMain() {
        val script = HelperHandoff.usbScript(
            apkPath = "/data/app/ai.pieto.app/base.apk",
            packageName = "ai.pieto.app",
            appUid = 10345,
            certPin = "deadbeef",
            nonce = "nonce123",
            scriptPath = "/storage/emulated/0/Android/data/ai.pieto.app/files/usb-start.sh",
        )
        assertTrue(script.contains("main() {"))
        assertTrue(script.contains("\nmain\n") || script.trimEnd().endsWith("main"))
        assertTrue(script.contains("ai.pieto.app.phone.shell.PietoHelperMain"))
        assertTrue(script.contains("2000"))
        assertTrue(script.contains("Pieto background display helper started."))
    }

    @Test
    fun checkAndNoncesEnforceShellUidAndSingleUse() {
        assertEquals(
            HelperHandoff.Reject.NotShell,
            HelperHandoff.check(10123, 100, 10123, 100, "/a.apk", "/a.apk", hasBinder = true),
        )
        assertNull(
            HelperHandoff.check(2000, 500, 2000, 500, "/a.apk", "/a.apk", hasBinder = true),
        )

        var now = 1_000L
        var saved = NonceSlots()
        val store = object : NonceStore {
            override fun load(): NonceSlots = saved
            override fun save(slots: NonceSlots) { saved = slots }
        }
        val nonces = HandoffNonces(store, clock = { now }, wallClock = { now })
        val n1 = nonces.usbNonce()
        assertTrue(nonces.matches(n1))
        val resumed = nonces.accept(n1)
        assertNotNull(resumed)
        assertFalse(nonces.matches(n1))
        assertTrue(nonces.matches(resumed))
    }
}
