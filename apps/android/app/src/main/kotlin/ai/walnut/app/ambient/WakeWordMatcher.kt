package ai.walnut.app.ambient

/**
 * 本地自定义唤醒词匹配器（纯 JVM 可测）：
 * - 支持忽略标点、空格、大小写的精确包含匹配；
 * - 对 3 字及以上中文唤醒词支持 1 字编辑距离容错（兼容离线 ASR 同音/近音误识，如「罗汉果」→「罗汉国」）；
 * - 命中后自动剥离唤醒词前的杂音，并提取唤醒词后面紧跟的指令文本（如「罗汉果帮我定个闹钟」→「帮我定个闹钟」）。
 */
object WakeWordMatcher {
    data class MatchResult(
        val matched: Boolean,
        val trailingCommand: String = "",
    )

    private val STRIP_REGEX = Regex("[\\s\\p{Punct}，。！？、；：“”‘’（）【】《》·…—~～]+")

    fun normalize(text: String): String =
        STRIP_REGEX.replace(text.trim().lowercase(), "")

    fun match(transcript: String, wakePhrase: String): MatchResult {
        val rawPhrase = wakePhrase.trim()
        val normPhrase = normalize(rawPhrase)
        if (normPhrase.length < 2) return MatchResult(false)

        val rawText = transcript.trim()
        if (rawText.isEmpty()) return MatchResult(false)

        // Build normalized string + index map back to rawText so we can slice trailingCommand cleanly
        val normBuilder = StringBuilder(rawText.length)
        val rawIndices = IntArray(rawText.length)
        var normLen = 0
        for (i in rawText.indices) {
            val ch = rawText[i]
            val single = normalize(ch.toString())
            if (single.isNotEmpty()) {
                for (c in single) {
                    if (normLen < rawIndices.size) {
                        rawIndices[normLen] = i
                    }
                    normBuilder.append(c)
                    normLen++
                }
            }
        }
        val normText = normBuilder.toString()
        if (normText.length < normPhrase.length) return MatchResult(false)

        // 1) 精确子串匹配
        val exactIdx = normText.indexOf(normPhrase)
        if (exactIdx >= 0) {
            val endNormIdx = exactIdx + normPhrase.length
            val trailing = extractTrailing(rawText, rawIndices, endNormIdx, normLen)
            return MatchResult(true, trailing)
        }

        // 2) 3 字及以上允许最多 1 个字符差异（滑窗匹配）
        if (normPhrase.length >= 3) {
            val w = normPhrase.length
            for (start in 0..(normText.length - w)) {
                var diff = 0
                for (j in 0 until w) {
                    if (normText[start + j] != normPhrase[j]) {
                        diff++
                        if (diff > 1) break
                    }
                }
                if (diff <= 1) {
                    val endNormIdx = start + w
                    val trailing = extractTrailing(rawText, rawIndices, endNormIdx, normLen)
                    return MatchResult(true, trailing)
                }
            }
        }

        return MatchResult(false)
    }

    private fun extractTrailing(
        rawText: String,
        rawIndices: IntArray,
        endNormIdx: Int,
        normLen: Int,
    ): String {
        if (endNormIdx >= normLen) return ""
        val rawStart = rawIndices[endNormIdx]
        return rawText.substring(rawStart).trimStart(
            ' ', '\t', '\n', ',', '.', '!', '?', '，', '。', '！', '？', '、', '：', ':', '；', ';', '啊', '呀', '喂', '嘿',
        ).trim()
    }
}
