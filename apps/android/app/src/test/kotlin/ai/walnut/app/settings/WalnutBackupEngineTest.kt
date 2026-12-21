package ai.walnut.app.settings

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WalnutBackupEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun File.writeFile(rel: String, text: String): File =
        File(this, rel).also {
            it.parentFile?.mkdirs()
            it.writeText(text, Charsets.UTF_8)
        }

    private fun File.writeBytesFile(rel: String, bytes: ByteArray): File =
        File(this, rel).also {
            it.parentFile?.mkdirs()
            it.writeBytes(bytes)
        }

    @Test
    fun roundTripExportsAndRestoresDataPrefsAndLanguage() {
        val srcData = tmp.newFolder("src-data")
        val srcPrefs = tmp.newFolder("src-prefs")

        val fakeDbBytes = byteArrayOf(0x53, 0x51, 0x4C, 0x69, 0x74, 0x65, 0x20, 0x66, 0x6F, 0x72, 0x6D, 0x61, 0x74)
        srcData.writeBytesFile("walnut.db", fakeDbBytes)
        srcData.writeFile("attachments/note.txt", "hello walnut backup")
        srcPrefs.writeFile(
            "walnut_runtime_config.xml",
            """<map><string name="deepseek_api_key">sk-test-12345</string></map>""",
        )
        srcPrefs.writeFile(
            "walnut_ui_prefs.xml",
            """<map><string name="theme_mode">Light</string><string name="theme_accent">Emerald</string></map>""",
        )

        val srcEngine = WalnutBackupEngine(
            dataDir = srcData,
            sharedPrefsDir = srcPrefs,
            clock = { 1_700_000_000_000L },
            appVersionName = "0.1.0",
            appVersionCode = 1L,
            readAppLanguage = { "zh-Hant" },
        )

        val out = ByteArrayOutputStream()
        val exported = srcEngine.export(out)
        val zipBytes = out.toByteArray()

        assertEquals(1, exported.formatVersion)
        assertEquals("ai.walnut.app", exported.appId)
        assertEquals("zh-Hant", exported.appLanguageTag)
        assertTrue(exported.entries.contains("data/walnut.db"))
        assertTrue(exported.entries.contains("data/attachments/note.txt"))
        assertTrue(exported.entries.contains("shared_prefs/walnut_runtime_config.xml"))
        assertTrue(exported.entries.contains("shared_prefs/walnut_ui_prefs.xml"))

        val dstData = tmp.newFolder("dst-data")
        val dstPrefs = tmp.newFolder("dst-prefs")
        var restoredLang: String? = null
        var afterImportCalled = false

        val dstEngine = WalnutBackupEngine(
            dataDir = dstData,
            sharedPrefsDir = dstPrefs,
            applyAppLanguage = { restoredLang = it },
            afterImport = { afterImportCalled = true },
        )

        val inspected = dstEngine.inspect(ByteArrayInputStream(zipBytes))
        assertEquals(exported.entries, inspected.entries)
        assertFalse(dstEngine.hasExistingData())

        val imported = dstEngine.import(ByteArrayInputStream(zipBytes), replace = false)
        assertEquals(exported.entries, imported.entries)
        assertEquals("zh-Hant", restoredLang)
        assertTrue(afterImportCalled)
        assertArrayEquals(fakeDbBytes, File(dstData, "walnut.db").readBytes())
        assertEquals("hello walnut backup", File(dstData, "attachments/note.txt").readText())
        assertTrue(File(dstPrefs, "walnut_runtime_config.xml").readText().contains("sk-test-12345"))
        assertTrue(File(dstPrefs, "walnut_ui_prefs.xml").readText().contains("Emerald"))
    }

    @Test
    fun replaceDeletesStaleDataAndNonReplaceRefusesOverwrite() {
        val srcData = tmp.newFolder("src2-data")
        val srcPrefs = tmp.newFolder("src2-prefs")
        srcData.writeFile("fresh.txt", "new-content")
        srcPrefs.writeFile("walnut_ui_prefs.xml", """<map><string name="theme_mode">Dark</string></map>""")

        val out = ByteArrayOutputStream()
        WalnutBackupEngine(srcData, srcPrefs, appVersionName = "0.1.0", appVersionCode = 1L).export(out)
        val zipBytes = out.toByteArray()

        val dstData = tmp.newFolder("dst2-data")
        val dstPrefs = tmp.newFolder("dst2-prefs")
        dstData.writeFile("stale.db-wal", "old-wal")
        dstPrefs.writeFile("stale_old.xml", "<map/>")

        val dstEngine = WalnutBackupEngine(dstData, dstPrefs)
        assertTrue(dstEngine.hasExistingData())

        try {
            dstEngine.import(ByteArrayInputStream(zipBytes), replace = false)
            fail("Expected BackupException when replace=false and existing data present")
        } catch (_: BackupException) {
            // expected
        }
        assertTrue(File(dstData, "stale.db-wal").exists())

        dstEngine.import(ByteArrayInputStream(zipBytes), replace = true)
        assertFalse(File(dstData, "stale.db-wal").exists())
        assertFalse(File(dstPrefs, "stale_old.xml").exists())
        assertEquals("new-content", File(dstData, "fresh.txt").readText())
    }

    @Test
    fun rejectsZipSlipAndInvalidArchiveWithoutModifyingDisk() {
        val dstData = tmp.newFolder("dst3-data")
        val dstPrefs = tmp.newFolder("dst3-prefs")
        dstData.writeFile("keep.txt", "untouched")

        val badZip = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("data/../../evil.txt"))
                zos.write("pwn".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        val engine = WalnutBackupEngine(dstData, dstPrefs)
        try {
            engine.import(ByteArrayInputStream(badZip), replace = true)
            fail("Expected BackupException for zip-slip entry")
        } catch (_: BackupException) {
            // expected
        }
        assertEquals("untouched", File(dstData, "keep.txt").readText())
    }

    @Test
    fun rejectsMissingManifestAndWrongAppId() {
        val dstData = tmp.newFolder("dst4-data")
        val dstPrefs = tmp.newFolder("dst4-prefs")
        val engine = WalnutBackupEngine(dstData, dstPrefs)

        val wrongAppZip = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("""{"formatVersion":1,"appId":"com.other.app","entries":[]}""".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        try {
            engine.inspect(ByteArrayInputStream(wrongAppZip))
            fail("Expected BackupException for foreign appId")
        } catch (_: BackupException) {
            // expected
        }
    }

    @Test
    fun roundTripExportsAndRestoresUserVoiceprintAndInvokesDataAccessHooks() {
        val srcData = tmp.newFolder("src-vp-data")
        val srcPrefs = tmp.newFolder("src-vp-prefs")
        val srcVoiceprint = File(tmp.newFolder("src-vp-ambient"), "user_voiceprint.bin")
        val vpBytes = byteArrayOf(0x01, 0x02, 0x7F, 0x10, 0x55)
        srcVoiceprint.writeBytes(vpBytes)

        val exportEvents = mutableListOf<String>()
        val srcEngine = WalnutBackupEngine(
            dataDir = srcData,
            sharedPrefsDir = srcPrefs,
            voiceprintFile = srcVoiceprint,
            appVersionName = "0.1.0",
            appVersionCode = 1L,
            beforeDataAccess = { exportEvents += "beforeExport" },
            afterDataAccess = { exportEvents += "afterExport" },
        )

        assertTrue(srcEngine.hasExistingData())
        val out = ByteArrayOutputStream()
        val exported = srcEngine.export(out)
        val zipBytes = out.toByteArray()

        assertEquals(listOf("beforeExport", "afterExport"), exportEvents)
        assertTrue(exported.entries.contains(WalnutBackupEngine.VOICEPRINT_ENTRY_PATH))

        val dstData = tmp.newFolder("dst-vp-data")
        val dstPrefs = tmp.newFolder("dst-vp-prefs")
        val dstVoiceprint = File(File(tmp.root, "dst-vp-ambient-new"), "user_voiceprint.bin")
        val importEvents = mutableListOf<String>()

        val dstEngine = WalnutBackupEngine(
            dataDir = dstData,
            sharedPrefsDir = dstPrefs,
            voiceprintFile = dstVoiceprint,
            beforeDataAccess = { importEvents += "beforeImport" },
            afterDataAccess = { importEvents += "afterImport" },
            afterImport = { importEvents += "afterImportCallback" },
        )

        assertFalse(dstEngine.hasExistingData())
        dstEngine.import(ByteArrayInputStream(zipBytes), replace = false)

        assertEquals(listOf("beforeImport", "afterImport", "afterImportCallback"), importEvents)
        assertTrue(dstVoiceprint.isFile)
        assertArrayEquals(vpBytes, dstVoiceprint.readBytes())

        // Restoring a backup without voiceprint with replace=true should remove stale voiceprint
        val emptySrcData = tmp.newFolder("src-empty-vp-data")
        val emptySrcPrefs = tmp.newFolder("src-empty-vp-prefs")
        val emptyOut = ByteArrayOutputStream()
        WalnutBackupEngine(emptySrcData, emptySrcPrefs).export(emptyOut)

        dstEngine.import(ByteArrayInputStream(emptyOut.toByteArray()), replace = true)
        assertFalse(dstVoiceprint.exists())
    }
}
