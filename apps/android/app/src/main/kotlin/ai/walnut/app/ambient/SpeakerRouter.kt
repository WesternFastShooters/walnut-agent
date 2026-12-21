package ai.walnut.app.ambient

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.sqrt

/** 说话人识别判定结果（支持 user / known / other / unknown 四类身份）。 */
data class SpeakerDecision(
    val speaker: String,
    val speakerLabel: String? = null,
    val speakerNote: String? = null,
    val speakerId: String? = null,
    val speakerScore: Float? = null,
)

/** 已命名熟人声纹特征（由 VoiceprintStore 加载并传入 SpeakerRouter）。 */
data class KnownSpeakerProfile(
    val id: String,
    val name: String,
    val note: String = "",
    val embedding: FloatArray,
)

/**
 * 纯 JVM 可测的说话人路由器（三层匹配 + 场内临时聚类）：
 * 1. 先比对本人声纹：余弦相似度 >= [userHighThreshold] (默认 0.45) → `user`（你）
 * 2. 再比对已入库熟人声纹：最高余弦相似度 >= [knownThreshold] (默认 0.58) → `known`（带真名 + 关系备注）
 * 3. 若未命中熟人且落在本人模糊区（(0.35, 0.45)）或片段 < [minDurationMs] (1.2s) → `unknown`
 * 4. 其余确认为旁人：在内存里实时聚类贴上 `A..F` 临时编号，连续 [clusterResetSilenceMs] (默认 20 分钟) 无语音自动清零本场编号表。
 */
class SpeakerRouter(
    private val userHighThreshold: Float = 0.45f,
    private val userLowThreshold: Float = 0.35f,
    private val knownThreshold: Float = 0.58f,
    private val otherClusterThreshold: Float = 0.55f,
    private val maxOtherClusters: Int = 6,
    private val minDurationMs: Long = 1_200L,
    private val clusterResetSilenceMs: Long = 20 * 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        fun l2Normalize(vec: FloatArray): FloatArray {
            var sumSq = 0.0
            for (v in vec) sumSq += (v * v).toDouble()
            val norm = sqrt(sumSq).toFloat()
            if (norm <= 1e-8f) return vec.copyOf()
            return FloatArray(vec.size) { vec[it] / norm }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.isEmpty() || a.size != b.size) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                val va = a[i].toDouble()
                val vb = b[i].toDouble()
                dot += va * vb
                na += va * va
                nb += vb * vb
            }
            val denom = sqrt(na) * sqrt(nb)
            if (denom <= 1e-8) return 0f
            return (dot / denom).toFloat().coerceIn(-1f, 1f)
        }

        fun averageEmbeddings(vectors: List<FloatArray>): FloatArray? {
            if (vectors.isEmpty()) return null
            val dim = vectors[0].size
            if (dim == 0 || vectors.any { it.size != dim }) return null
            val acc = FloatArray(dim)
            for (v in vectors) {
                val n = l2Normalize(v)
                for (i in 0 until dim) acc[i] += n[i]
            }
            return l2Normalize(acc)
        }

        fun saveVoiceprint(file: File, embedding: FloatArray) {
            file.parentFile?.mkdirs()
            val norm = l2Normalize(embedding)
            DataOutputStream(FileOutputStream(file)).use { out ->
                out.writeInt(norm.size)
                for (v in norm) out.writeFloat(v)
            }
        }

        fun loadVoiceprint(file: File): FloatArray? {
            if (!file.isFile || file.length() < 8) return null
            return runCatching {
                DataInputStream(FileInputStream(file)).use { input ->
                    val dim = input.readInt()
                    if (dim <= 0 || dim > 4096) return null
                    FloatArray(dim) { input.readFloat() }
                }
            }.getOrNull()
        }
    }

    private data class OtherCluster(
        val label: String,
        var centroid: FloatArray,
        var count: Int,
    )

    private val lock = Any()
    private var userVoiceprint: FloatArray? = null
    private var knownProfiles: List<KnownSpeakerProfile> = emptyList()
    private val otherClusters = ArrayList<OtherCluster>()
    private var lastActivityMs: Long = 0L

    fun setUserVoiceprint(embedding: FloatArray?) {
        synchronized(lock) {
            userVoiceprint = embedding?.let { l2Normalize(it) }
            otherClusters.clear()
        }
    }

    fun setKnownVoiceprints(profiles: List<KnownSpeakerProfile>) {
        synchronized(lock) {
            knownProfiles = profiles
                .filter { it.name.isNotBlank() && it.embedding.isNotEmpty() }
                .map { it.copy(embedding = l2Normalize(it.embedding)) }
            otherClusters.clear()
        }
    }

    fun hasUserVoiceprint(): Boolean = synchronized(lock) { userVoiceprint != null }

    /** 直接计算任意音频片段与主用户声纹的余弦相似度（不做 1.2s 最小长度拒判，专供短唤醒词校验）。 */
    fun scoreAgainstUser(embedding: FloatArray?): Float? {
        if (embedding == null || embedding.isEmpty()) return null
        val user = synchronized(lock) { userVoiceprint } ?: return null
        return cosineSimilarity(l2Normalize(embedding), user)
    }

    fun hasKnownVoiceprints(): Boolean = synchronized(lock) { knownProfiles.isNotEmpty() }

    fun resetOtherClusters() {
        synchronized(lock) {
            otherClusters.clear()
            lastActivityMs = 0L
        }
    }

    fun activeOtherCount(): Int = synchronized(lock) { otherClusters.size }

    fun resolve(embedding: FloatArray?, durationMs: Long, nowMs: Long = clock()): SpeakerDecision {
        synchronized(lock) {
            if (lastActivityMs > 0L && (nowMs - lastActivityMs) >= clusterResetSilenceMs) {
                otherClusters.clear()
            }
            lastActivityMs = nowMs

            val userVec = userVoiceprint
            if (embedding == null || durationMs < minDurationMs) {
                return SpeakerDecision(speaker = "unknown")
            }

            val norm = l2Normalize(embedding)

            // 1. 先比对本人声纹
            val userScore: Float? = if (userVec != null && embedding.size == userVec.size) {
                cosineSimilarity(norm, userVec)
            } else {
                null
            }
            if (userScore != null && userScore >= userHighThreshold) {
                return SpeakerDecision(speaker = "user", speakerScore = userScore)
            }

            // 2. 再比对已入库的熟人声纹库
            var bestKnown: KnownSpeakerProfile? = null
            var bestKnownSim = -1f
            for (profile in knownProfiles) {
                if (profile.embedding.size != norm.size) continue
                val sim = cosineSimilarity(norm, profile.embedding)
                if (sim > bestKnownSim) {
                    bestKnownSim = sim
                    bestKnown = profile
                }
            }
            if (bestKnown != null && bestKnownSim >= knownThreshold) {
                return SpeakerDecision(
                    speaker = "known",
                    speakerLabel = bestKnown.name,
                    speakerNote = bestKnown.note.ifBlank { null },
                    speakerId = bestKnown.id,
                    speakerScore = bestKnownSim,
                )
            }

            // 未注册本人声纹时不盲目聚类旁人，避免把用户自己误判成旁人A
            if (userVec == null || userScore == null) {
                return SpeakerDecision(speaker = "unknown")
            }

            // 3. 本人模糊区（宁可标未知，绝不误把旁人标成你）
            if (userScore > userLowThreshold) {
                return SpeakerDecision(speaker = "unknown", speakerScore = userScore)
            }

            // 确认是旁人：在内存旁人表里做实时聚类
            var bestIdx = -1
            var bestSim = -1f
            for (i in otherClusters.indices) {
                val sim = cosineSimilarity(norm, otherClusters[i].centroid)
                if (sim > bestSim) {
                    bestSim = sim
                    bestIdx = i
                }
            }

            if (bestIdx >= 0 && bestSim >= otherClusterThreshold) {
                val cluster = otherClusters[bestIdx]
                val nextCount = cluster.count + 1
                val updated = FloatArray(norm.size) { idx ->
                    (cluster.centroid[idx] * cluster.count + norm[idx]) / nextCount
                }
                cluster.centroid = l2Normalize(updated)
                cluster.count = nextCount
                return SpeakerDecision(speaker = "other", speakerLabel = cluster.label, speakerScore = userScore)
            }

            if (otherClusters.size < maxOtherClusters) {
                val label = ('A'.code + otherClusters.size).toChar().toString()
                otherClusters.add(OtherCluster(label = label, centroid = norm, count = 1))
                return SpeakerDecision(speaker = "other", speakerLabel = label, speakerScore = userScore)
            }

            return SpeakerDecision(speaker = "unknown", speakerScore = userScore)
        }
    }
}
