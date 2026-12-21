package ai.walnut.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SandboxStateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun makeState(abis: List<String> = listOf("arm64-v8a")): Pair<SandboxDirs, SandboxState> {
        val dirs = SandboxDirs(
            root = File(tmp.root, "files/sandbox"),
            tmp = File(tmp.root, "cache/proot-tmp"),
            nativeDir = File(tmp.root, "lib"),
            gate = NioFdSys.gate,
            tree = SandboxTree(),
        )
        val state = SandboxState(dirs, File(tmp.root, "files/sandbox-settings.json")) { abis }
        return dirs to state
    }

    @Test
    fun networkDefaultsOffAndPersists() {
        val (_, s) = makeState()
        assertFalse(s.networkAllowed)
        assertEquals(SandboxStatus.NotInstalled, s.status.value)
        s.networkAllowed = true
        assertTrue(makeState().second.networkAllowed)
    }

    @Test
    fun nonArm64IsUnsupported() {
        val (_, s) = makeState(listOf("x86_64"))
        assertTrue(s.status.value is SandboxStatus.Unsupported)
    }

    @Test
    fun unfinishedInstallIsBroken() {
        val (_, s) = makeState()
        assertNull(s.completedStep())
        s.markStep(InstallStep.Extract)
        val reloaded = makeState().second
        assertEquals(InstallStep.Extract, reloaded.completedStep())
        assertTrue(reloaded.status.value is SandboxStatus.Broken)
    }
}
