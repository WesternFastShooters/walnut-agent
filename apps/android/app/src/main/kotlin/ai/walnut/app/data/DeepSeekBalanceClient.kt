package ai.walnut.app.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

const val DEEPSEEK_BALANCE_URL = "https://api.deepseek.com/user/balance"
const val DEEPSEEK_TOP_UP_URL = "https://platform.deepseek.com/top_up"
const val DEFAULT_LOW_BALANCE_THRESHOLD = 5.0
val LOW_BALANCE_THRESHOLDS = listOf(0.0, 1.0, 5.0, 10.0, 20.0, 50.0)

data class DeepSeekBalance(
    val currency: String,
    val total: Double,
    val granted: Double? = null,
    val toppedUp: Double? = null,
    val available: Boolean = true,
) {
    val symbol: String
        get() = if (currency == "USD") "$" else "¥"

    fun formatAmount(amount: Double = total): String =
        "$symbol${String.format(Locale.US, "%.2f", amount)}"
}

sealed class BalanceResult {
    data class Ok(val balance: DeepSeekBalance) : BalanceResult()
    data object InvalidKey : BalanceResult()
    data object Unavailable : BalanceResult()
}

enum class BalanceStatus {
    NoKey,
    Loading,
    Ok,
    InvalidKey,
    Unavailable,
}

data class BalanceUiState(
    val status: BalanceStatus = BalanceStatus.NoKey,
    val balance: DeepSeekBalance? = null,
    val threshold: Double = DEFAULT_LOW_BALANCE_THRESHOLD,
    val bannerDismissed: Boolean = false,
    val loading: Boolean = false,
) {
    val isLow: Boolean
        get() = balance != null && (!balance.available || (threshold > 0.0 && balance.total < threshold))

    val showLowBanner: Boolean
        get() = !bannerDismissed && isLow
}

fun parseDeepSeekBalance(rawBody: String): DeepSeekBalance? {
    val root = runCatching { JSONObject(rawBody) }.getOrNull() ?: return null
    val infos = root.optJSONArray("balance_infos") ?: return null
    if (infos.length() == 0) return null

    var chosen: JSONObject? = null
    for (i in 0 until infos.length()) {
        val item = infos.optJSONObject(i) ?: continue
        if (chosen == null) chosen = item
        if (item.optString("currency") == "CNY") {
            chosen = item
            break
        }
    }
    val info = chosen ?: return null

    fun optAmount(key: String): Double? {
        if (!info.has(key) || info.isNull(key)) return null
        val raw = info.opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }?.takeIf { it.isFinite() }
    }

    val total = optAmount("total_balance") ?: return null
    val currency = info.optString("currency", "CNY").ifBlank { "CNY" }
    val available = if (root.has("is_available")) root.optBoolean("is_available", true) else true
    return DeepSeekBalance(
        currency = currency,
        total = total,
        granted = optAmount("granted_balance"),
        toppedUp = optAmount("topped_up_balance"),
        available = available,
    )
}

fun balanceResultOf(statusCode: Int, rawBody: String): BalanceResult {
    if (statusCode == 401 || statusCode == 403) return BalanceResult.InvalidKey
    if (statusCode != 200) return BalanceResult.Unavailable
    val parsed = parseDeepSeekBalance(rawBody) ?: return BalanceResult.Unavailable
    return BalanceResult.Ok(parsed)
}

fun formatBalanceThreshold(value: Double, symbol: String = "¥"): String {
    val formatted = if (value == value.toLong().toDouble()) {
        value.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
    return "$symbol$formatted"
}

/**
 * Fetches the user's real DeepSeek balance directly from `https://api.deepseek.com/user/balance`.
 * Never logs or rethrows the API key.
 */
open class DeepSeekBalanceClient(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    open suspend fun fetchBalance(apiKey: String): BalanceResult = withContext(ioDispatcher) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return@withContext BalanceResult.Unavailable
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(DEEPSEEK_BALANCE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 12_000
                setRequestProperty("Authorization", "Bearer $trimmed")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            balanceResultOf(code, body)
        } catch (_: Throwable) {
            BalanceResult.Unavailable
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
