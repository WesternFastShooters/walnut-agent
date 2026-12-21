package ai.walnut.app.sandbox

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Verifies bundled Alpine 3.22.7 rootfs, packages.json, build script WANT list, and full offline extraction. */
class BundledRuntimeTest {
    private val asset = File("src/main/assets/${BundledRuntime.ASSET}")
    private val manifest = JSONObject(File("src/main/assets/${BundledRuntime.PACKAGES_ASSET}").readText())

    @Test
    fun assetMatchesGeneratedConstants() {
        assertTrue("Missing bundled rootfs asset at ${asset.absolutePath}", asset.isFile)
        assertEquals(BundledRuntime.BYTES, asset.length())
        assertEquals(BundledRuntime.SHA256, Sha256.ofFile(asset))
        assertEquals(BundledRuntime.VERSION, manifest.getString("version"))
    }

    @Test
    fun buildScriptAndManifestMatchSandboxPackages() {
        val script = File("../sandbox-tools/build-runtime.py").readText()
        val want = Regex("""^WANT = \[(.*)]""", RegexOption.MULTILINE)
            .find(script)!!
            .groupValues[1]
            .split(',')
            .map { it.trim().trim('"') }
        assertEquals(SANDBOX_PACKAGES, want)
        val arr = manifest.getJSONArray("packages")
        val names = buildSet {
            for (i in 0 until arr.length()) add(arr.getJSONObject(i).getString("name"))
        }
        SANDBOX_PACKAGES.forEach { assertTrue("$it missing from packages.json", it in names) }
    }

    @Test
    fun prebuiltArm64SandboxBinariesExist() {
        for (name in listOf("libproot.so", "libproot_loader.so", "libmikarun.so")) {
            val f = File("src/main/jniLibs/arm64-v8a/$name")
            assertTrue("Missing native sandbox executable $name", f.isFile && f.length() > 0L)
        }
    }

    @Test
    fun bundledRuntimeInstallsOffline() = runBlocking {
        val tmp = Files.createTempDirectory("walnut-bundled-runtime").toFile()
        try {
            val dirs = SandboxDirs(
                root = File(tmp, "files/sandbox"),
                tmp = File(tmp, "cache/proot-tmp"),
                nativeDir = File(tmp, "lib"),
                gate = NioFdSys.gate,
                tree = SandboxTree(),
            )
            val state = SandboxState(dirs, File(tmp, "files/sandbox-settings.json")) { listOf("arm64-v8a") }
            val bundle = RuntimeBundle(
                version = BundledRuntime.VERSION,
                sha256 = BundledRuntime.SHA256,
                maxBytes = BundledRuntime.FILE_BYTES + BundledRuntime.FILE_BYTES / 4 + (64L shl 20),
                maxEntries = BundledRuntime.ENTRIES + 1000,
            ) { asset.inputStream() }

            RootfsInstaller(
                dirs = dirs,
                state = state,
                bundle = bundle,
                abis = { listOf("arm64-v8a") },
                freeBytes = { 8L shl 30 },
                selfTest = { 0 to "mikarun ok\nseccomp ok\npty ok\n" },
                procReadable = { true },
                prepareDev = {},
            ).install()

            assertEquals(SandboxStatus.Ready(network = false), state.status.value)
            for (p in listOf(
                "bin/sh",
                "usr/bin/python3",
                "usr/bin/node",
                "etc/apk/world",
                "etc/hosts",
                "etc/resolv.conf",
                "work",
                "usr/share/zoneinfo/Asia/Shanghai",
            )) {
                assertTrue("Expected $p in extracted rootfs", Files.exists(File(dirs.rootfs, p).toPath(), LinkOption.NOFOLLOW_LINKS))
            }
            val installed = File(dirs.rootfs, "lib/apk/db/installed").readText()
            SANDBOX_PACKAGES.forEach { assertTrue("Missing package $it", installed.contains("\nP:$it\n")) }
            assertEquals(BundledRuntime.ALPINE_VERSION, File(dirs.rootfs, "etc/alpine-release").readText().trim())
        } finally {
            RootfsExtractor.deleteTree(tmp)
        }
    }
}
