package ai.walnut.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone

class ProcRunnerArgsTest {
    private val dirs = SandboxDirs(
        root = File("/data/p/files/sandbox"),
        tmp = File("/data/p/cache/proot-tmp"),
        nativeDir = File("/data/app/lib/arm64"),
        gate = NioFdSys.gate,
        tree = SandboxTree(),
    )
    private val ws = dirs.workspace(WorkspaceKey.parse("task-42"))

    private fun List<String>.hasPair(a: String, b: String) =
        indices.any { it + 1 < size && this[it] == a && this[it + 1] == b }

    @Test
    fun argvMountsWorkAndNeverWholeDev() {
        val argv = ProcRunner.argv(
            dirs = dirs,
            workspaceWorkDir = ws,
            cwd = "sub/dir",
            timeoutSec = 30,
            network = false,
            standIns = listOf("stat"),
            command = listOf("/bin/sh", "-c", "echo hi"),
            devices = listOf("-b", "/dev/null"),
        )
        assertEquals("/data/app/lib/arm64/libmikarun.so", argv[0])
        assertTrue(argv.hasPair("--timeout", "30"))
        assertTrue(argv.hasPair("--net", "off"))
        assertTrue(argv.hasPair("--max-file-mb", "4096"))
        val proot = argv.indexOf("/data/app/lib/arm64/libproot.so")
        assertEquals("--", argv[proot - 1])
        for (flag in listOf("--kill-on-exit", "--link2symlink", "-0")) {
            assertTrue(flag, argv.indexOf(flag) > proot)
        }
        assertTrue(argv.hasPair("-r", "/data/p/files/sandbox/rootfs"))
        assertTrue(argv.hasPair("-b", "/dev/null"))
        assertFalse("whole /dev must never be bound", argv.hasPair("-b", "/dev"))
        assertTrue(argv.hasPair("-b", "/data/p/files/sandbox/proc/stat:/proc/stat"))
        assertTrue(argv.hasPair("-b", "/data/p/files/sandbox/workspaces/task-42/work:/work"))
        assertTrue(argv.hasPair("-w", "/work/sub/dir"))
        assertEquals(listOf("/bin/sh", "-c", "echo hi"), argv.takeLast(3))

        val online = ProcRunner.argv(dirs, ws, "", 15, network = true, standIns = emptyList(), command = listOf("true"), devices = emptyList())
        assertTrue(online.hasPair("-w", "/work"))
        assertTrue(online.hasPair("--net", "on"))
    }

    @Test
    fun envIsIsolatedAndRejectsReservedOverrides() {
        val env = ProcRunner.env(dirs, "task-42", extra = mapOf("CUSTOM_VAR" to "ok"))
        assertEquals("/data/app/lib/arm64/libproot_loader.so", env["PROOT_LOADER"])
        assertEquals("/data/p/cache/proot-tmp", env["PROOT_TMP_DIR"])
        assertEquals("/root", env["HOME"])
        assertEquals("task-42", env["WALNUT_WORKSPACE"])
        assertEquals("ok", env["CUSTOM_VAR"])
        assertTrue(env.keys.none { it == "LD_PRELOAD" || it.startsWith("ANDROID_") || it == "JAVA_HOME" })

        for (bad in listOf("1BAD", "A-B", "PATH", "PROOT_LOADER", "WALNUT_WORKSPACE")) {
            assertThrows(IllegalArgumentException::class.java) {
                ProcRunner.env(dirs, "task-42", extra = mapOf(bad to "x"))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProcRunner.env(dirs, "task-42", extra = mapOf("GOOD" to "a\u0000b"))
        }
    }

    @Test
    fun fixedOffsetTimezonesInvertPosixSignCorrectly() {
        val cases = mapOf(
            "GMT+08:00" to "Etc/GMT-8",
            "GMT-05:00" to "Etc/GMT+5",
            "GMT+05:45" to "<+0545>-05:45",
            "GMT-03:30" to "<-0330>03:30",
            "UTC" to "UTC",
        )
        for ((id, tz) in cases) {
            assertEquals(id, tz, ProcRunner.timezone { TimeZone.getTimeZone(id).toZoneId() })
        }
    }
}
