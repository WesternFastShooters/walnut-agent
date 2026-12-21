package ai.walnut.app.ambient

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** 模型下载与就绪状态（Spec 5.2）。 */
sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(val percent: Int, val currentFile: String) : ModelDownloadState
    data object Ready : ModelDownloadState
    data class Error(val message: String) : ModelDownloadState
}

/**
 * 端侧语音模型文件与内存生命周期管理器（Spec 5.2 / 6.2）：
 * - 模型按需存放在 `filesDir/ambient-models/`，绝不撑大 APK；
 * - 默认仅在 Wi-Fi 下下载，支持 SHA-256 校验与删除释放空间；
 * - 记录重模型最近活跃时间，供服务在闲置 10 分钟或收到 `onTrimMemory` 时立即卸载。
 */
class AmbientModelManager(context: Context) {
    companion object {
        private const val TAG = "AmbientModelManager"
        private val sharedDownloadState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotDownloaded)
        private val sharedDownloading = AtomicBoolean(false)
        private val sharedUnpackMutex = Mutex()
        const val IDLE_UNLOAD_MS = 10 * 60_000L

        const val DIR_NAME = "ambient-models"
        const val ASSETS_DIR = "ambient-models"
        const val FILE_VAD = "silero_vad.onnx"
        const val DIR_SENSE_VOICE = "sense-voice"
        const val FILE_SENSE_VOICE_ARCHIVE = "sense-voice.tar.bz2"
        const val FILE_SENSE_VOICE_MODEL = "model.int8.onnx"
        const val FILE_SENSE_VOICE_TOKENS = "tokens.txt"
        const val DIR_ZIPFORMER = "zipformer-zh"
        const val FILE_ZIPFORMER_ARCHIVE = "zipformer-zh.tar.bz2"
        const val FILE_ZIPFORMER_ENCODER = "encoder.int8.onnx"
        const val FILE_ZIPFORMER_DECODER = "decoder.onnx"
        const val FILE_ZIPFORMER_JOINER = "joiner.int8.onnx"
        const val FILE_ZIPFORMER_TOKENS = "tokens.txt"
        const val FILE_SPEAKER = "speaker.onnx"
        const val FILE_USER_VOICEPRINT = "user_voiceprint.bin"

        const val URL_SILERO_VAD =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
        const val URL_SENSE_VOICE_TAR_BZ2 =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
        const val URL_ZIPFORMER_TAR_BZ2 =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30.tar.bz2"
        const val URL_SPEAKER_3DSPEAKER =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
    }

    private val appContext = context.applicationContext ?: context
    val rootDir: File = File(appContext.filesDir, DIR_NAME)
    val voiceprintStore: VoiceprintStore = VoiceprintStore.fromContext(appContext)

    val vadModelFile: File get() = File(rootDir, FILE_VAD)
    val senseVoiceModelFile: File get() = File(File(rootDir, DIR_SENSE_VOICE), FILE_SENSE_VOICE_MODEL)
    val senseVoiceTokensFile: File get() = File(File(rootDir, DIR_SENSE_VOICE), FILE_SENSE_VOICE_TOKENS)
    val zipformerEncoderFile: File get() = File(File(rootDir, DIR_ZIPFORMER), FILE_ZIPFORMER_ENCODER)
    val zipformerDecoderFile: File get() = File(File(rootDir, DIR_ZIPFORMER), FILE_ZIPFORMER_DECODER)
    val zipformerJoinerFile: File get() = File(File(rootDir, DIR_ZIPFORMER), FILE_ZIPFORMER_JOINER)
    val zipformerTokensFile: File get() = File(File(rootDir, DIR_ZIPFORMER), FILE_ZIPFORMER_TOKENS)
    val speakerModelFile: File get() = File(rootDir, FILE_SPEAKER)
    val userVoiceprintFile: File get() = voiceprintStore.userVoiceprintFile

    private val _downloadState: MutableStateFlow<ModelDownloadState>
        get() = sharedDownloadState
    val downloadState: StateFlow<ModelDownloadState> = sharedDownloadState.asStateFlow()

    init {
        if (sharedDownloadState.value is ModelDownloadState.NotDownloaded && isAsrModelReady()) {
            sharedDownloadState.value = ModelDownloadState.Ready
        }
    }

    @Volatile
    private var lastSpeechActivityMs: Long = System.currentTimeMillis()
    private val downloading: AtomicBoolean get() = sharedDownloading
    private val unpackMutex: Mutex get() = sharedUnpackMutex

    fun isZipformerModelReady(): Boolean {
        return zipformerEncoderFile.isFile && zipformerEncoderFile.length() > 1024 &&
            zipformerDecoderFile.isFile && zipformerDecoderFile.length() > 1024 &&
            zipformerJoinerFile.isFile && zipformerJoinerFile.length() > 1024 &&
            zipformerTokensFile.isFile && zipformerTokensFile.length() > 16
    }

    fun isAsrModelReady(): Boolean = isZipformerModelReady()

    fun isVadModelReady(): Boolean = vadModelFile.isFile && vadModelFile.length() > 1024

    fun isSpeakerModelReady(): Boolean = speakerModelFile.isFile && speakerModelFile.length() > 1024

    fun hasUserVoiceprint(): Boolean = voiceprintStore.hasUserVoiceprint()

    fun hasBundledModels(): Boolean {
        return runCatching {
            val entries = appContext.assets.list(ASSETS_DIR)?.toSet().orEmpty()
            FILE_VAD in entries && FILE_SPEAKER in entries && FILE_ZIPFORMER_ARCHIVE in entries
        }.getOrDefault(false)
    }

    /** 仅准备声纹模型（27MB，约 0.2 秒完成），让录声纹弹窗秒开，不阻塞等待 161MB 语音模型解压。 */
    suspend fun ensureSpeakerModelReady(): Boolean = withContext(Dispatchers.IO) {
        if (isSpeakerModelReady()) return@withContext true
        if (!hasBundledModels()) return@withContext false
        runCatching {
            rootDir.mkdirs()
            copyAssetToFile(FILE_SPEAKER, speakerModelFile)
            isSpeakerModelReady()
        }.onFailure { t ->
            Log.w(TAG, "Unpacking speaker model failed: ${t.message}")
        }.getOrDefault(false)
    }

    /** 将随 APK 内置的语音模型直接流式解压至本地私有目录（纯离线，不走网络）。 */
    suspend fun ensureBundledModelsReady(): Boolean = withContext(Dispatchers.IO) {
        unpackMutex.withLock {
            if (isVadModelReady() && isSpeakerModelReady() && isAsrModelReady()) {
                _downloadState.value = ModelDownloadState.Ready
                return@withLock true
            }
            if (!hasBundledModels()) {
                return@withLock false
            }
            try {
                rootDir.mkdirs()
                if (!isVadModelReady()) {
                    _downloadState.value = ModelDownloadState.Downloading(5, "正在准备人声检测模型…")
                    copyAssetToFile(FILE_VAD, vadModelFile)
                }
                if (!isSpeakerModelReady()) {
                    _downloadState.value = ModelDownloadState.Downloading(20, "正在准备声纹识别模型…")
                    copyAssetToFile(FILE_SPEAKER, speakerModelFile)
                }
                if (!isAsrModelReady()) {
                    _downloadState.value = ModelDownloadState.Downloading(45, "正在释放离线中文语音模型…")
                    appContext.assets.open("$ASSETS_DIR/$FILE_ZIPFORMER_ARCHIVE").use { assetStream ->
                        extractZipformerArchiveStream(assetStream)
                    }
                    // 清理旧版 SenseVoice 目录释放空间
                    runCatching { File(rootDir, DIR_SENSE_VOICE).deleteRecursively() }
                }
                val ready = isVadModelReady() && isSpeakerModelReady() && isAsrModelReady()
                _downloadState.value = if (ready) ModelDownloadState.Ready else ModelDownloadState.Error("内置语音模型解压不完整")
                ready
            } catch (t: Throwable) {
                Log.w(TAG, "Unpacking bundled models failed: ${t.message}")
                _downloadState.value = ModelDownloadState.Error(t.message ?: "内置语音模型准备失败")
                false
            }
        }
    }

    private fun copyAssetToFile(assetFileName: String, destFile: File) {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        try {
            appContext.assets.open("$ASSETS_DIR/$assetFileName").use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                throw IllegalStateException("Failed to finalize ${destFile.name}")
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    /** 一键准备离线模型包（优先直解 APK 内置模型；未内置时兜底走网络按需下载）。 */
    suspend fun downloadDefaultModels(allowMetered: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (hasBundledModels()) {
            return@withContext ensureBundledModelsReady()
        }
        if (!downloading.compareAndSet(false, true)) {
            return@withContext false
        }
        try {
            if (!allowMetered && !isOnUnmeteredWifi()) {
                _downloadState.value = ModelDownloadState.Error("请连接 Wi-Fi 后再下载语音模型（约 200MB）")
                return@withContext false
            }
            rootDir.mkdirs()
            if (!isVadModelReady()) {
                _downloadState.value = ModelDownloadState.Downloading(2, "人声检测模型")
                val tmp = File(rootDir, "$FILE_VAD.part")
                downloadSingleFile(URL_SILERO_VAD, tmp) { pct ->
                    _downloadState.value = ModelDownloadState.Downloading((pct * 5 / 100).coerceIn(1, 5), "人声检测模型")
                }
                if (vadModelFile.exists()) vadModelFile.delete()
                if (!tmp.renameTo(vadModelFile)) {
                    runCatching { tmp.delete() }
                    throw IllegalStateException("Failed to finalize $FILE_VAD")
                }
            }
            if (!isSpeakerModelReady()) {
                _downloadState.value = ModelDownloadState.Downloading(6, "声纹模型")
                val tmp = File(rootDir, "$FILE_SPEAKER.part")
                downloadSingleFile(URL_SPEAKER_3DSPEAKER, tmp) { pct ->
                    _downloadState.value = ModelDownloadState.Downloading(6 + (pct * 14 / 100), "声纹模型")
                }
                if (speakerModelFile.exists()) speakerModelFile.delete()
                if (!tmp.renameTo(speakerModelFile)) {
                    runCatching { tmp.delete() }
                    throw IllegalStateException("Failed to finalize $FILE_SPEAKER")
                }
            }
            if (!isAsrModelReady()) {
                val archive = File(rootDir, "zipformer-zh.tar.bz2.part")
                downloadSingleFile(URL_ZIPFORMER_TAR_BZ2, archive) { pct ->
                    _downloadState.value = ModelDownloadState.Downloading(20 + (pct * 70 / 100), "中文语音模型")
                }
                _downloadState.value = ModelDownloadState.Downloading(92, "正在解压中文语音模型…")
                FileInputStream(archive).use { fin -> extractZipformerArchiveStream(fin) }
                runCatching { archive.delete() }
            }
            val ready = isAsrModelReady()
            _downloadState.value = if (ready) ModelDownloadState.Ready else ModelDownloadState.Error("模型解压不完整，请重试")
            ready
        } catch (t: Throwable) {
            Log.w(TAG, "Default model download failed: ${t.message}")
            _downloadState.value = ModelDownloadState.Error(t.message ?: "模型下载失败")
            false
        } finally {
            downloading.set(false)
        }
    }

    private fun extractZipformerArchiveStream(rawStream: InputStream) {
        val targetDir = File(rootDir, DIR_ZIPFORMER).apply { mkdirs() }
        val wanted = setOf(
            FILE_ZIPFORMER_ENCODER,
            FILE_ZIPFORMER_DECODER,
            FILE_ZIPFORMER_JOINER,
            FILE_ZIPFORMER_TOKENS,
        )
        val extractedTemps = ArrayList<Pair<File, File>>(4)
        try {
            BufferedInputStream(rawStream).use { fin ->
                BZip2CompressorInputStream(fin).use { bzin ->
                    TarArchiveInputStream(bzin).use { tar ->
                        val buf = ByteArray(64 * 1024)
                        val expectedTotalBytes = 167_500_000L
                        var extractedBytes = 0L
                        var lastPct = 45
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val baseName = File(entry.name).name
                            if (baseName in wanted) {
                                val outFile = File(targetDir, baseName)
                                val tmpFile = File(targetDir, "$baseName.tmp")
                                FileOutputStream(tmpFile).use { fout ->
                                    while (true) {
                                        val n = tar.read(buf)
                                        if (n <= 0) break
                                        fout.write(buf, 0, n)
                                        extractedBytes += n
                                        val pct = (45 + ((extractedBytes * 53L) / expectedTotalBytes).toInt()).coerceIn(45, 98)
                                        if (pct >= lastPct + 2) {
                                            lastPct = pct
                                            _downloadState.value = ModelDownloadState.Downloading(pct, "正在释放离线中文语音模型…")
                                        }
                                    }
                                }
                                extractedTemps.add(tmpFile to outFile)
                            }
                        }
                    }
                }
            }
            for ((tmpFile, outFile) in extractedTemps) {
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    throw IllegalStateException("Failed to finalize ${outFile.name}")
                }
            }
        } catch (t: Throwable) {
            for ((tmpFile, _) in extractedTemps) {
                runCatching { tmpFile.delete() }
            }
            throw t
        }
    }

    private fun extractSenseVoiceArchive(archive: File) {
        FileInputStream(archive).use { fin ->
            extractSenseVoiceArchiveStream(fin)
        }
    }

    private fun extractSenseVoiceArchiveStream(rawStream: InputStream) {
        val targetDir = File(rootDir, DIR_SENSE_VOICE).apply { mkdirs() }
        val extractedTemps = ArrayList<Pair<File, File>>(2)
        try {
            BufferedInputStream(rawStream).use { fin ->
                BZip2CompressorInputStream(fin).use { bzin ->
                    TarArchiveInputStream(bzin).use { tar ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val baseName = File(entry.name).name
                            if (baseName == FILE_SENSE_VOICE_MODEL || baseName == FILE_SENSE_VOICE_TOKENS) {
                                val outFile = File(targetDir, baseName)
                                val tmpFile = File(targetDir, "$baseName.tmp")
                                FileOutputStream(tmpFile).use { fout ->
                                    while (true) {
                                        val n = tar.read(buf)
                                        if (n <= 0) break
                                        fout.write(buf, 0, n)
                                    }
                                }
                                extractedTemps.add(tmpFile to outFile)
                            }
                        }
                    }
                }
            }
            for ((tmpFile, outFile) in extractedTemps) {
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    throw IllegalStateException("Failed to finalize ${outFile.name}")
                }
            }
        } catch (t: Throwable) {
            for ((tmpFile, _) in extractedTemps) {
                runCatching { tmpFile.delete() }
            }
            runCatching { File(targetDir, "$FILE_SENSE_VOICE_MODEL.tmp").delete() }
            runCatching { File(targetDir, "$FILE_SENSE_VOICE_TOKENS.tmp").delete() }
            throw t
        }
    }

    fun totalDiskBytes(): Long {
        if (!rootDir.exists()) return 0L
        return rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun markSpeechActivity(nowMs: Long = System.currentTimeMillis()) {
        lastSpeechActivityMs = nowMs
    }

    fun shouldUnloadHeavyModels(nowMs: Long = System.currentTimeMillis()): Boolean {
        return (nowMs - lastSpeechActivityMs) >= IDLE_UNLOAD_MS
    }

    fun deleteAllModels(): Boolean {
        val ok = runCatching { rootDir.deleteRecursively() }.getOrDefault(false)
        _downloadState.value = ModelDownloadState.NotDownloaded
        return ok
    }

    fun isOnUnmeteredWifi(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    data class ModelArtifactSpec(
        val targetFile: File,
        val url: String,
        val expectedSha256: String? = null,
    )

    /** 按需下载模型清单（默认强制 Wi-Fi，可由用户显式允许移动网络）。 */
    suspend fun downloadArtifacts(
        artifacts: List<ModelArtifactSpec>,
        allowMetered: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!allowMetered && !isOnUnmeteredWifi()) {
            _downloadState.value = ModelDownloadState.Error("请连接 Wi-Fi 后再下载语音模型")
            return@withContext false
        }
        rootDir.mkdirs()
        try {
            artifacts.forEachIndexed { idx, spec ->
                spec.targetFile.parentFile?.mkdirs()
                val tmp = File(spec.targetFile.parentFile, "${spec.targetFile.name}.part")
                downloadSingleFile(spec.url, tmp) { filePct ->
                    val overall = ((idx * 100) + filePct) / artifacts.size.coerceAtLeast(1)
                    _downloadState.value = ModelDownloadState.Downloading(overall.coerceIn(0, 100), spec.targetFile.name)
                }
                if (!spec.expectedSha256.isNullOrBlank()) {
                    val actual = sha256Hex(tmp)
                    if (!actual.equals(spec.expectedSha256.trim(), ignoreCase = true)) {
                        tmp.delete()
                        throw IllegalStateException("SHA-256 mismatch for ${spec.targetFile.name}")
                    }
                }
                if (spec.targetFile.exists()) spec.targetFile.delete()
                if (!tmp.renameTo(spec.targetFile)) {
                    throw IllegalStateException("Failed to finalize ${spec.targetFile.name}")
                }
            }
            _downloadState.value = if (isAsrModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Model download failed: ${t.message}")
            _downloadState.value = ModelDownloadState.Error(t.message ?: "模型下载失败")
            false
        }
    }

    private fun downloadSingleFile(urlStr: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading $urlStr")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            onProgress(((downloaded * 100L) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            if (total > 0 && downloaded != total) {
                runCatching { dest.delete() }
                throw IllegalStateException("Incomplete download for ${dest.name}: expected $total bytes, got $downloaded")
            }
            onProgress(100)
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
