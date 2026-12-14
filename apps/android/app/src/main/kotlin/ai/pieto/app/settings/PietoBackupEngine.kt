package ai.pieto.app.settings

import ai.pieto.app.BuildConfig
import ai.pieto.app.i18n.AppLanguage
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupException(message: String) : Exception(message)

data class PietoBackupManifest(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val appId: String = EXPECTED_APP_ID,
    val appVersionName: String,
    val appVersionCode: Long,
    val exportedAtEpochMs: Long,
    val entries: List<String>,
    val excluded: List<String> = emptyList(),
    val appLanguageTag: String? = null,
) {
    fun toJsonString(): String {
        val obj = JSONObject()
        obj.put("formatVersion", formatVersion)
        obj.put("appId", appId)
        obj.put("appVersionName", appVersionName)
        obj.put("appVersionCode", appVersionCode)
        obj.put("exportedAtEpochMs", exportedAtEpochMs)
        obj.put("entries", JSONArray(entries))
        obj.put("excluded", JSONArray(excluded))
        if (appLanguageTag != null) {
            obj.put("appLanguageTag", appLanguageTag)
        } else {
            obj.put("appLanguageTag", JSONObject.NULL)
        }
        return obj.toString(2)
    }

    companion object {
        const val CURRENT_FORMAT_VERSION = 1
        const val EXPECTED_APP_ID = "ai.pieto.app"

        fun fromJsonString(raw: String): PietoBackupManifest {
            val obj = try {
                JSONObject(raw)
            } catch (e: Exception) {
                throw BackupException("备份清单格式无效：${e.message}")
            }
            val version = obj.optInt("formatVersion", -1)
            if (version != CURRENT_FORMAT_VERSION) {
                throw BackupException("不支持的备份格式版本：$version")
            }
            val appId = obj.optString("appId", "")
            if (appId != EXPECTED_APP_ID) {
                throw BackupException("该文件不是撇脱（Pieto）的备份包")
            }
            val entriesArr = obj.optJSONArray("entries")
                ?: throw BackupException("备份清单缺少 entries 字段")
            val entries = (0 until entriesArr.length()).map { entriesArr.getString(it) }
            val excludedArr = obj.optJSONArray("excluded")
            val excluded = if (excludedArr != null) {
                (0 until excludedArr.length()).map { excludedArr.getString(it) }
            } else {
                emptyList()
            }
            val langTag = if (obj.isNull("appLanguageTag")) null else obj.optString("appLanguageTag", "").ifBlank { null }
            return PietoBackupManifest(
                formatVersion = version,
                appId = appId,
                appVersionName = obj.optString("appVersionName", ""),
                appVersionCode = obj.optLong("appVersionCode", 0L),
                exportedAtEpochMs = obj.optLong("exportedAtEpochMs", 0L),
                entries = entries,
                excluded = excluded,
                appLanguageTag = langTag,
            )
        }
    }
}

/**
 * 撇脱本地全量备份引擎（纯 JVM 实现，便于直接做单元测试；参考 Mika BackupEngine）：
 * - 导出 `dataDir`（`files/pieto-data/` 下的聊天、摘要、任务、附件等）与 `shared_prefs` 下的 XML（API Key、外观、通知免打扰、语言）；
 * - 排除大型可重建目录（`pieto-runtime/`、`sandbox/`）；
 * - 导入时做清单校验、Zip-Slip 路径防穿越、大小上限防护，先全部解包校验成功再原子落盘替换。
 */
class PietoBackupEngine(
    private val dataDir: File,
    private val sharedPrefsDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val appVersionName: String = "",
    private val appVersionCode: Long = 0L,
    private val readAppLanguage: () -> String? = { null },
    private val applyAppLanguage: (String?) -> Unit = {},
    private val afterImport: () -> Unit = {},
) {
    companion object {
        const val MAX_BACKUP_BYTES: Long = 128L * 1024 * 1024
        private const val MANIFEST_PATH = "manifest.json"
        private const val DATA_PREFIX = "data/"
        private const val PREFS_PREFIX = "shared_prefs/"
        private val EXCLUDED_LABELS = listOf(
            "pieto-runtime/ (re-extracted from app bundle)",
            "sandbox/ (re-extracted from app bundle)",
        )

        fun create(
            context: Context,
            afterImport: () -> Unit = {},
        ): PietoBackupEngine {
            val app = context.applicationContext ?: context
            return PietoBackupEngine(
                dataDir = File(app.filesDir, "pieto-data"),
                sharedPrefsDir = File(app.applicationInfo.dataDir, "shared_prefs"),
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                readAppLanguage = { AppLanguage.current(app).tag },
                applyAppLanguage = { tag -> AppLanguage.set(app, AppLanguage.fromTag(tag)) },
                afterImport = afterImport,
            )
        }
    }

    /** 当前安装是否已有数据（用于导入前提示是否覆盖）。 */
    fun hasExistingData(): Boolean {
        if (dataDir.isDirectory && collectDataFiles().isNotEmpty()) return true
        val prefs = sharedPrefsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".xml") }.orEmpty()
        return prefs.isNotEmpty()
    }

    /** 导出全部本地数据与配置为未加密 ZIP，写入 [output] 并返回清单。 */
    fun export(output: OutputStream): PietoBackupManifest {
        val payloads = mutableListOf<Pair<String, ByteArray>>()
        val entryPaths = mutableListOf<String>()
        var totalBytes = 0L

        fun addPayload(zipPath: String, file: File) {
            val len = file.length()
            if (totalBytes + len > MAX_BACKUP_BYTES) {
                throw BackupException("备份体积超过上限（${MAX_BACKUP_BYTES / (1024 * 1024)} MB）：$zipPath")
            }
            val bytes = try {
                file.readBytes()
            } catch (e: Exception) {
                throw BackupException("读取文件失败（${file.name}）：${e.message}")
            }
            totalBytes += bytes.size
            if (totalBytes > MAX_BACKUP_BYTES) {
                throw BackupException("备份体积超过上限（${MAX_BACKUP_BYTES / (1024 * 1024)} MB）：$zipPath")
            }
            payloads += zipPath to bytes
            entryPaths += zipPath
        }

        collectDataFiles().forEach { (relPath, file) ->
            addPayload("$DATA_PREFIX$relPath", file)
        }

        sharedPrefsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                addPayload("$PREFS_PREFIX${file.name}", file)
            }

        val manifest = PietoBackupManifest(
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            exportedAtEpochMs = clock(),
            entries = entryPaths,
            excluded = EXCLUDED_LABELS,
            appLanguageTag = readAppLanguage(),
        )

        val zos = ZipOutputStream(output)
        try {
            zos.putNextEntry(ZipEntry(MANIFEST_PATH))
            zos.write(manifest.toJsonString().toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            for ((path, bytes) in payloads) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
            zos.finish()
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("写入 ZIP 备份失败：${e.message}")
        }

        return manifest
    }

    /** 仅校验 ZIP 与 manifest.json，不改动磁盘任何文件。 */
    fun inspect(input: InputStream): PietoBackupManifest {
        val (manifest, _) = readAndValidateZip(input)
        return manifest
    }

    /**
     * 从 ZIP 恢复所有数据与配置。
     * - [replace] 为 false 且本地已有数据时拒绝覆盖；
     * - 全量校验通过后才清理旧文件并写入，避免半截损坏。
     */
    fun import(input: InputStream, replace: Boolean): PietoBackupManifest {
        if (!replace && hasExistingData()) {
            throw BackupException("当前设备已有数据，请确认覆盖后再恢复")
        }
        val (manifest, filesByPath) = readAndValidateZip(input)

        if (replace) {
            if (dataDir.exists()) {
                dataDir.deleteRecursively()
            }
            sharedPrefsDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".xml") }
                ?.forEach { it.delete() }
        }

        dataDir.mkdirs()
        sharedPrefsDir.mkdirs()

        for (entryPath in manifest.entries) {
            val bytes = filesByPath[entryPath]
                ?: throw BackupException("备份包缺少清单声明的文件：$entryPath")
            val target = resolveSafeTarget(entryPath)
            target.parentFile?.mkdirs()
            writeAtomically(target, bytes)
        }

        runCatching { applyAppLanguage(manifest.appLanguageTag) }
        runCatching { afterImport() }
        return manifest
    }

    private fun collectDataFiles(): List<Pair<String, File>> {
        if (!dataDir.isDirectory) return emptyList()
        val result = mutableListOf<Pair<String, File>>()
        val rootCanonical = dataDir.canonicalFile
        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                // Skip symlinks or files escaping dataDir
                if (!child.canonicalPath.startsWith(rootCanonical.path)) continue
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    walk(child, rel)
                } else if (child.isFile) {
                    result += rel to child
                }
            }
        }
        walk(dataDir, "")
        return result
    }

    private fun readAndValidateZip(input: InputStream): Pair<PietoBackupManifest, Map<String, ByteArray>> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L

        val zis = ZipInputStream(input)
        try {
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val name = entry.name
                validateZipPath(name)
                if (entries.containsKey(name)) {
                    throw BackupException("备份包包含重复条目：$name")
                }
                val bytes = readBoundedBytes(zis, MAX_BACKUP_BYTES - totalBytes, name)
                totalBytes += bytes.size
                entries[name] = bytes
                zis.closeEntry()
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("无法读取 ZIP 备份文件：${e.message}")
        }

        val manifestBytes = entries[MANIFEST_PATH]
            ?: throw BackupException("无效的备份文件：缺少 manifest.json")
        val manifest = PietoBackupManifest.fromJsonString(String(manifestBytes, Charsets.UTF_8))

        for (path in manifest.entries) {
            validateDataOrPrefsPath(path)
            if (!entries.containsKey(path)) {
                throw BackupException("备份包不完整，缺少文件：$path")
            }
        }
        return manifest to entries
    }

    private fun validateZipPath(path: String) {
        if (path == MANIFEST_PATH) return
        validateDataOrPrefsPath(path)
    }

    private fun validateDataOrPrefsPath(path: String) {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains('\u0000')) {
            throw BackupException("备份包包含非法路径：$path")
        }
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw BackupException("备份包包含不安全路径：$path")
        }
        val okPrefix = path.startsWith(DATA_PREFIX) ||
            (path.startsWith(PREFS_PREFIX) && segments.size == 2 && path.endsWith(".xml"))
        if (!okPrefix) {
            throw BackupException("备份包包含未授权条目：$path")
        }
    }

    private fun resolveSafeTarget(entryPath: String): File {
        validateDataOrPrefsPath(entryPath)
        val (baseDir, rel) = when {
            entryPath.startsWith(DATA_PREFIX) -> dataDir to entryPath.removePrefix(DATA_PREFIX)
            entryPath.startsWith(PREFS_PREFIX) -> sharedPrefsDir to entryPath.removePrefix(PREFS_PREFIX)
            else -> throw BackupException("非法条目：$entryPath")
        }
        val baseCanonical = baseDir.canonicalFile
        val target = File(baseCanonical, rel).canonicalFile
        if (target != baseCanonical && !target.path.startsWith(baseCanonical.path + File.separator)) {
            throw BackupException("目标路径越界：$entryPath")
        }
        return target
    }

    private fun readBoundedBytes(input: InputStream, remainingBudget: Long, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var readTotal = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            readTotal += n
            if (readTotal > remainingBudget) {
                throw BackupException("备份文件解压体积超过上限：$name")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }
}
