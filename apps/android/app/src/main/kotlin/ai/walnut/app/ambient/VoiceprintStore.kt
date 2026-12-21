package ai.walnut.app.ambient

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToInt

/** 已入库的熟人声纹条目（持久化在独立用户数据目录，不随模型清理而丢失）。 */
data class KnownVoiceprint(
    val id: String,
    val name: String,
    val note: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val hasSampleAudio: Boolean,
    val embedding: FloatArray,
)

/** 24 小时内听到的未认领旁人条目（仅保留 1 段 3~5 秒清晰代表片段供试听认领）。 */
data class PendingVoiceprint(
    val id: String,
    val clusterLabel: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val sampleCount: Int,
    val sampleText: String = "",
    val hasSampleAudio: Boolean,
    val embedding: FloatArray,
)

/**
 * 独立声纹库与 3~5 秒代表语音片段存储（物理隔离于 `filesDir/ambient-models/`）：
 * - 目录：`filesDir/ambient-voiceprints/`
 * - 本人声纹：`user_voiceprint.bin` + 可选 `user_sample.wav`
 * - 熟人声纹：`known_index.json` + `known_<id>.bin` + `known_<id>.wav`
 * - 24 小时待认领旁人：`pending_index.json` + `pending_<id>.bin` + `pending_<id>.wav`
 * - 自动兼容迁移旧版 `filesDir/ambient-models/user_voiceprint.bin`。
 */
class VoiceprintStore(
    val rootDir: File,
    private val legacyUserVoiceprintFile: File? = null,
    private val pendingTtlMs: Long = DEFAULT_PENDING_TTL_MS,
    private val maxPendingEntries: Int = DEFAULT_MAX_PENDING_ENTRIES,
) {
    companion object {
        const val DIR_NAME = "ambient-voiceprints"
        const val FILE_USER_VOICEPRINT = "user_voiceprint.bin"
        const val FILE_USER_SAMPLE = "user_sample.wav"
        private const val FILE_KNOWN_INDEX = "known_index.json"
        private const val FILE_PENDING_INDEX = "pending_index.json"

        const val DEFAULT_PENDING_TTL_MS = 24L * 60L * 60L * 1000L
        const val DEFAULT_MAX_PENDING_ENTRIES = 20
        private const val MAX_SAMPLE_SECONDS = 5
        private const val PENDING_MATCH_THRESHOLD = 0.55f

        private val _revision = MutableStateFlow(0L)
        /** 声纹库发生增删改时单调递增，供 UI 实时订阅刷新。 */
        val revision: StateFlow<Long> = _revision.asStateFlow()

        internal fun notifyChanged() {
            _revision.update { it + 1L }
        }

        fun fromContext(context: Context): VoiceprintStore {
            val app = context.applicationContext ?: context
            val storeDir = File(app.filesDir, DIR_NAME)
            val legacyFile = File(File(app.filesDir, AmbientModelManager.DIR_NAME), AmbientModelManager.FILE_USER_VOICEPRINT)
            return VoiceprintStore(rootDir = storeDir, legacyUserVoiceprintFile = legacyFile)
        }

        fun userVoiceprintFile(context: Context): File {
            val app = context.applicationContext ?: context
            return File(File(app.filesDir, DIR_NAME), FILE_USER_VOICEPRINT)
        }

        /** 将单声道 [-1, 1] 浮点 PCM 裁切至最多 5 秒并写入标准 16-bit WAV 文件（可直接由 MediaPlayer 播放）。 */
        fun writePcmToWav(file: File, pcm: FloatArray, sampleRate: Int = 16_000): Boolean {
            if (pcm.isEmpty() || sampleRate <= 0) return false
            val maxSamples = sampleRate * MAX_SAMPLE_SECONDS
            val count = minOf(pcm.size, maxSamples)
            val dataBytes = count * 2
            val tmp = File(file.parentFile ?: return false, "${file.name}.tmp")
            return runCatching {
                file.parentFile?.mkdirs()
                BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                    header.put("RIFF".toByteArray(Charsets.US_ASCII))
                    header.putInt(36 + dataBytes)
                    header.put("WAVE".toByteArray(Charsets.US_ASCII))
                    header.put("fmt ".toByteArray(Charsets.US_ASCII))
                    header.putInt(16) // PCM chunk size
                    header.putShort(1) // PCM format
                    header.putShort(1) // mono
                    header.putInt(sampleRate)
                    header.putInt(sampleRate * 2) // byte rate
                    header.putShort(2) // block align
                    header.putShort(16) // bits per sample
                    header.put("data".toByteArray(Charsets.US_ASCII))
                    header.putInt(dataBytes)
                    out.write(header.array())

                    val sampleBuf = ByteArray(dataBytes)
                    var bi = 0
                    for (i in 0 until count) {
                        val clamped = pcm[i].coerceIn(-1f, 1f)
                        val s = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767)
                        sampleBuf[bi++] = (s and 0xFF).toByte()
                        sampleBuf[bi++] = ((s ushr 8) and 0xFF).toByte()
                    }
                    out.write(sampleBuf)
                }
                if (file.exists()) file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
                true
            }.onFailure {
                tmp.delete()
            }.getOrDefault(false)
        }
    }

    private val lock = Any()

    val userVoiceprintFile: File get() = File(rootDir, FILE_USER_VOICEPRINT)
    val userSampleFile: File get() = File(rootDir, FILE_USER_SAMPLE)
    private val knownIndexFile: File get() = File(rootDir, FILE_KNOWN_INDEX)
    private val pendingIndexFile: File get() = File(rootDir, FILE_PENDING_INDEX)

    fun knownEmbeddingFile(id: String): File = File(rootDir, "known_${sanitizeId(id)}.bin")
    fun knownSampleFile(id: String): File = File(rootDir, "known_${sanitizeId(id)}.wav")
    fun pendingEmbeddingFile(id: String): File = File(rootDir, "pending_${sanitizeId(id)}.bin")
    fun pendingSampleFile(id: String): File = File(rootDir, "pending_${sanitizeId(id)}.wav")

    /** 若旧路径 `ambient-models/user_voiceprint.bin` 存在且新目录还没有，则自动迁移一次。 */
    fun migrateLegacyUserVoiceprintIfNeeded() {
        synchronized(lock) {
            val legacy = legacyUserVoiceprintFile ?: return
            if (!userVoiceprintFile.isFile && legacy.isFile && legacy.length() >= 8) {
                runCatching {
                    rootDir.mkdirs()
                    legacy.copyTo(userVoiceprintFile, overwrite = false)
                }
            }
        }
    }

    fun hasUserVoiceprint(): Boolean {
        migrateLegacyUserVoiceprintIfNeeded()
        return userVoiceprintFile.isFile && userVoiceprintFile.length() >= 64
    }

    fun hasUserSampleAudio(): Boolean = userSampleFile.isFile && userSampleFile.length() > 44

    fun loadUserVoiceprint(): FloatArray? {
        migrateLegacyUserVoiceprintIfNeeded()
        return SpeakerRouter.loadVoiceprint(userVoiceprintFile)
    }

    fun saveUserVoiceprint(
        embedding: FloatArray,
        samplePcm: FloatArray? = null,
        sampleRate: Int = 16_000,
    ) {
        synchronized(lock) {
            rootDir.mkdirs()
            SpeakerRouter.saveVoiceprint(userVoiceprintFile, embedding)
            if (samplePcm != null && samplePcm.isNotEmpty()) {
                writePcmToWav(userSampleFile, samplePcm, sampleRate)
            }
            notifyChanged()
        }
    }

    fun deleteUserVoiceprint() {
        synchronized(lock) {
            userVoiceprintFile.delete()
            userSampleFile.delete()
            legacyUserVoiceprintFile?.takeIf { it.exists() }?.delete()
            notifyChanged()
        }
    }

    fun listKnown(): List<KnownVoiceprint> = synchronized(lock) {
        val arr = readJsonArray(knownIndexFile)
        val out = mutableListOf<KnownVoiceprint>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val emb = SpeakerRouter.loadVoiceprint(knownEmbeddingFile(id)) ?: continue
            val wav = knownSampleFile(id)
            out += KnownVoiceprint(
                id = id,
                name = name,
                note = obj.optString("note").trim(),
                createdAtMs = obj.optLong("createdAtMs", 0L),
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
                hasSampleAudio = wav.isFile && wav.length() > 44,
                embedding = emb,
            )
        }
        out.sortedByDescending { it.updatedAtMs }
    }

    fun addKnown(
        name: String,
        note: String = "",
        embedding: FloatArray,
        samplePcm: FloatArray? = null,
        sampleRate: Int = 16_000,
        nowMs: Long = System.currentTimeMillis(),
    ): KnownVoiceprint = synchronized(lock) {
        val cleanName = sanitizeName(name)
        require(cleanName.isNotEmpty()) { "Voiceprint name must not be blank" }
        val cleanNote = sanitizeNote(note)
        val id = "vp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        rootDir.mkdirs()
        SpeakerRouter.saveVoiceprint(knownEmbeddingFile(id), embedding)
        val hasAudio = if (samplePcm != null && samplePcm.isNotEmpty()) {
            writePcmToWav(knownSampleFile(id), samplePcm, sampleRate)
        } else {
            false
        }
        val list = readKnownMetadataMutable()
        list.add(
            KnownMeta(
                id = id,
                name = cleanName,
                note = cleanNote,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            ),
        )
        writeKnownMetadata(list)
        notifyChanged()
        KnownVoiceprint(
            id = id,
            name = cleanName,
            note = cleanNote,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            hasSampleAudio = hasAudio,
            embedding = SpeakerRouter.l2Normalize(embedding),
        )
    }

    fun updateKnown(
        id: String,
        name: String,
        note: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        val cleanName = sanitizeName(name)
        if (cleanName.isEmpty()) return false
        val cleanNote = sanitizeNote(note)
        val list = readKnownMetadataMutable()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val prev = list[idx]
        list[idx] = prev.copy(name = cleanName, note = cleanNote, updatedAtMs = nowMs)
        writeKnownMetadata(list)
        notifyChanged()
        true
    }

    fun deleteKnown(id: String): Boolean = synchronized(lock) {
        val list = readKnownMetadataMutable()
        val removed = list.removeAll { it.id == id }
        if (removed) {
            writeKnownMetadata(list)
        }
        knownEmbeddingFile(id).delete()
        knownSampleFile(id).delete()
        if (removed) notifyChanged()
        removed
    }

    fun listPending(nowMs: Long = System.currentTimeMillis()): List<PendingVoiceprint> = synchronized(lock) {
        val pruned = pruneExpiredPendingLocked(nowMs)
        val out = mutableListOf<PendingVoiceprint>()
        for (m in pruned) {
            val emb = SpeakerRouter.loadVoiceprint(pendingEmbeddingFile(m.id)) ?: continue
            val wav = pendingSampleFile(m.id)
            out += PendingVoiceprint(
                id = m.id,
                clusterLabel = m.clusterLabel,
                firstSeenMs = m.firstSeenMs,
                lastSeenMs = m.lastSeenMs,
                sampleCount = m.sampleCount,
                sampleText = m.sampleText,
                hasSampleAudio = wav.isFile && wav.length() > 44,
                embedding = emb,
            )
        }
        out.sortedByDescending { it.lastSeenMs }
    }

    /**
     * 捕获未入库旁人的代表声纹与 3~5 秒试听片段：
     * - 若 24 小时待认领收件箱中已有高度相似声纹，则合并更新（保留更清晰/更合适的试听片段），避免刷屏重复条目；
     * - 自动清理超过 24 小时或超出上限的旧条目。
     */
    fun upsertPending(
        clusterLabel: String,
        embedding: FloatArray,
        samplePcm: FloatArray?,
        sampleRate: Int = 16_000,
        sampleText: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): PendingVoiceprint = synchronized(lock) {
        rootDir.mkdirs()
        val norm = SpeakerRouter.l2Normalize(embedding)
        val list = pruneExpiredPendingLocked(nowMs).toMutableList()

        // 查找是否已有高度相似的待认领声音
        var matchedIdx = -1
        var matchedSim = -1f
        var matchedEmb: FloatArray? = null
        for (i in list.indices) {
            val existingEmb = SpeakerRouter.loadVoiceprint(pendingEmbeddingFile(list[i].id)) ?: continue
            val sim = SpeakerRouter.cosineSimilarity(norm, existingEmb)
            if (sim > matchedSim) {
                matchedSim = sim
                matchedIdx = i
                matchedEmb = existingEmb
            }
        }

        val cleanLabel = clusterLabel.trim().uppercase().take(1).ifEmpty { "A" }
        val cleanText = sampleText.trim().take(60)

        val resultMeta: PendingMeta
        val resultEmb: FloatArray
        if (matchedIdx >= 0 && matchedSim >= PENDING_MATCH_THRESHOLD && matchedEmb != null) {
            val prev = list[matchedIdx]
            val nextCount = prev.sampleCount + 1
            val blended = FloatArray(norm.size) { idx ->
                (matchedEmb[idx] * prev.sampleCount + norm[idx]) / nextCount
            }
            resultEmb = SpeakerRouter.l2Normalize(blended)
            SpeakerRouter.saveVoiceprint(pendingEmbeddingFile(prev.id), resultEmb)
            val wavFile = pendingSampleFile(prev.id)
            val shouldReplaceWav = samplePcm != null && samplePcm.isNotEmpty() && (
                !wavFile.isFile || wavFile.length() <= 44 ||
                    (samplePcm.size >= sampleRate * 2 && wavFile.length() < sampleRate * 2 * 2)
                )
            if (shouldReplaceWav && samplePcm != null) {
                writePcmToWav(wavFile, samplePcm, sampleRate)
            }
            resultMeta = prev.copy(
                clusterLabel = cleanLabel,
                lastSeenMs = nowMs,
                sampleCount = nextCount,
                sampleText = if (cleanText.isNotEmpty() && (prev.sampleText.isEmpty() || shouldReplaceWav)) cleanText else prev.sampleText,
            )
            list[matchedIdx] = resultMeta
        } else {
            val id = "pend_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            resultEmb = norm
            SpeakerRouter.saveVoiceprint(pendingEmbeddingFile(id), resultEmb)
            if (samplePcm != null && samplePcm.isNotEmpty()) {
                writePcmToWav(pendingSampleFile(id), samplePcm, sampleRate)
            }
            resultMeta = PendingMeta(
                id = id,
                clusterLabel = cleanLabel,
                firstSeenMs = nowMs,
                lastSeenMs = nowMs,
                sampleCount = 1,
                sampleText = cleanText,
            )
            list.add(resultMeta)
        }

        // 超出最大容量时淘汰最久未出现的条目
        if (list.size > maxPendingEntries) {
            list.sortByDescending { it.lastSeenMs }
            val evicted = list.subList(maxPendingEntries, list.size).toList()
            list.subList(maxPendingEntries, list.size).clear()
            for (e in evicted) {
                pendingEmbeddingFile(e.id).delete()
                pendingSampleFile(e.id).delete()
            }
        }
        writePendingMetadata(list)
        notifyChanged()
        val wav = pendingSampleFile(resultMeta.id)
        PendingVoiceprint(
            id = resultMeta.id,
            clusterLabel = resultMeta.clusterLabel,
            firstSeenMs = resultMeta.firstSeenMs,
            lastSeenMs = resultMeta.lastSeenMs,
            sampleCount = resultMeta.sampleCount,
            sampleText = resultMeta.sampleText,
            hasSampleAudio = wav.isFile && wav.length() > 44,
            embedding = resultEmb,
        )
    }

    /** 将 24 小时待认领条目一键转正为永久熟人声纹（保留原声纹特征与 3~5 秒试听 WAV）。 */
    fun claimPending(
        pendingId: String,
        name: String,
        note: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): KnownVoiceprint? = synchronized(lock) {
        val cleanName = sanitizeName(name)
        if (cleanName.isEmpty()) return null
        val cleanNote = sanitizeNote(note)
        val pendingList = readPendingMetadataMutable()
        val idx = pendingList.indexOfFirst { it.id == pendingId }
        if (idx < 0) return null
        val emb = SpeakerRouter.loadVoiceprint(pendingEmbeddingFile(pendingId)) ?: return null

        val newId = "vp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        rootDir.mkdirs()
        SpeakerRouter.saveVoiceprint(knownEmbeddingFile(newId), emb)
        val srcWav = pendingSampleFile(pendingId)
        val dstWav = knownSampleFile(newId)
        val hasAudio = if (srcWav.isFile && srcWav.length() > 44) {
            runCatching {
                srcWav.copyTo(dstWav, overwrite = true)
                true
            }.getOrDefault(false)
        } else {
            false
        }

        val knownList = readKnownMetadataMutable()
        knownList.add(
            KnownMeta(
                id = newId,
                name = cleanName,
                note = cleanNote,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            ),
        )
        writeKnownMetadata(knownList)

        pendingList.removeAt(idx)
        writePendingMetadata(pendingList)
        pendingEmbeddingFile(pendingId).delete()
        pendingSampleFile(pendingId).delete()
        notifyChanged()

        KnownVoiceprint(
            id = newId,
            name = cleanName,
            note = cleanNote,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            hasSampleAudio = hasAudio,
            embedding = SpeakerRouter.l2Normalize(emb),
        )
    }

    fun deletePending(pendingId: String): Boolean = synchronized(lock) {
        val list = readPendingMetadataMutable()
        val removed = list.removeAll { it.id == pendingId }
        if (removed) {
            writePendingMetadata(list)
        }
        pendingEmbeddingFile(pendingId).delete()
        pendingSampleFile(pendingId).delete()
        if (removed) notifyChanged()
        removed
    }

    fun pruneExpiredPending(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val before = readPendingMetadataMutable().size
        val after = pruneExpiredPendingLocked(nowMs).size
        (before - after).coerceAtLeast(0)
    }

    private fun pruneExpiredPendingLocked(nowMs: Long): List<PendingMeta> {
        val list = readPendingMetadataMutable()
        if (list.isEmpty()) return emptyList()
        val cutoff = nowMs - pendingTtlMs
        val keep = mutableListOf<PendingMeta>()
        var changed = false
        for (item in list) {
            if (item.lastSeenMs < cutoff || !pendingEmbeddingFile(item.id).isFile) {
                pendingEmbeddingFile(item.id).delete()
                pendingSampleFile(item.id).delete()
                changed = true
            } else {
                keep += item
            }
        }
        if (changed) {
            writePendingMetadata(keep)
            notifyChanged()
        }
        return keep
    }

    private data class KnownMeta(
        val id: String,
        val name: String,
        val note: String,
        val createdAtMs: Long,
        val updatedAtMs: Long,
    )

    private data class PendingMeta(
        val id: String,
        val clusterLabel: String,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val sampleCount: Int,
        val sampleText: String,
    )

    private fun readKnownMetadataMutable(): MutableList<KnownMeta> {
        val arr = readJsonArray(knownIndexFile)
        val out = mutableListOf<KnownMeta>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            out += KnownMeta(
                id = id,
                name = name,
                note = o.optString("note").trim(),
                createdAtMs = o.optLong("createdAtMs", 0L),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
            )
        }
        return out
    }

    private fun writeKnownMetadata(list: List<KnownMeta>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("note", m.note)
                    .put("createdAtMs", m.createdAtMs)
                    .put("updatedAtMs", m.updatedAtMs),
            )
        }
        writeAtomically(knownIndexFile, arr.toString())
    }

    private fun readPendingMetadataMutable(): MutableList<PendingMeta> {
        val arr = readJsonArray(pendingIndexFile)
        val out = mutableListOf<PendingMeta>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            out += PendingMeta(
                id = id,
                clusterLabel = o.optString("clusterLabel", "A").trim().ifEmpty { "A" },
                firstSeenMs = o.optLong("firstSeenMs", 0L),
                lastSeenMs = o.optLong("lastSeenMs", 0L),
                sampleCount = o.optInt("sampleCount", 1).coerceAtLeast(1),
                sampleText = o.optString("sampleText", "").trim(),
            )
        }
        return out
    }

    private fun writePendingMetadata(list: List<PendingMeta>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("clusterLabel", m.clusterLabel)
                    .put("firstSeenMs", m.firstSeenMs)
                    .put("lastSeenMs", m.lastSeenMs)
                    .put("sampleCount", m.sampleCount)
                    .put("sampleText", m.sampleText),
            )
        }
        writeAtomically(pendingIndexFile, arr.toString())
    }

    private fun readJsonArray(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return runCatching { JSONArray(file.readText(Charsets.UTF_8)) }.getOrDefault(JSONArray())
    }

    private fun writeAtomically(file: File, text: String) {
        rootDir.mkdirs()
        val tmp = File(rootDir, "${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun sanitizeId(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "unknown" }

    private fun sanitizeName(raw: String): String =
        raw.replace(Regex("[\\r\\n\\[\\]<>]"), " ").trim().take(32)

    private fun sanitizeNote(raw: String): String =
        raw.replace(Regex("[\\r\\n\\[\\]<>]"), " ").trim().take(64)
}
