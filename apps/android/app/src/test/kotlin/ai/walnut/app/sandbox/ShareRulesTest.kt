package ai.walnut.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ShareRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun acceptsRegularFileInsideWork() {
        val ws = tmp.newFolder("work")
        val sub = File(ws, "out").apply { mkdirs() }
        val report = File(sub, "report.csv").apply { writeText("a,b\n1,2\n") }

        val (host, saveAs) = ShareRules.check(ws, "out/report.csv")
        assertEquals(report.canonicalFile, host)
        assertEquals("report.csv", saveAs)

        val (hostAbs, customName) = ShareRules.check(ws, "/work/out/report.csv", name = "summary.csv")
        assertEquals(report.canonicalFile, hostAbs)
        assertEquals("summary.csv", customName)
    }

    @Test
    fun rejectsTraversalAndOutsideSymlinks() {
        val outside = tmp.newFolder("outside")
        val secret = File(outside, "secret.txt").apply { writeText("top-secret") }
        val ws = tmp.newFolder("work2")
        Files.createSymbolicLink(File(ws, "escape.txt").toPath(), secret.toPath())

        for (bad in listOf("../outside/secret.txt", "/etc/passwd", "escape.txt", "/work/escape.txt")) {
            try {
                ShareRules.check(ws, bad)
                fail("Expected SandboxError for $bad")
            } catch (e: SandboxError) {
                assertEquals("path_outside_workspace", e.code)
            }
        }
    }

    @Test
    fun rejectsControlCharsAndTruncatesLongFilenameSafely() {
        assertFalse(ShareRules.plainName("a/b.txt"))
        assertFalse(ShareRules.plainName("a\u0000b.txt"))
        assertFalse(ShareRules.plainName("a\u202Eb.txt"))
        assertFalse(ShareRules.plainName(".."))
        assertTrue(ShareRules.plainName("中文报告_2026.pdf"))

        val longName = "数据".repeat(80) + ".xlsx"
        val fitted = ShareRules.fitName(longName)
        assertTrue(fitted.toByteArray(Charsets.UTF_8).size <= ShareRules.NAME_MAX_BYTES)
        assertTrue(fitted.endsWith(".xlsx"))
    }
}
