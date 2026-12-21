package ai.walnut.app.sandbox

import java.time.LocalDate
import java.util.WeakHashMap

/**
 * Deterministic structured-secret redactor backed by [SandboxSecretVault].
 *
 * Redacts:
 * - API keys / Bearer tokens -> `${SECRET_N}` (keeping `Bearer ` prefix for Bearer tokens)
 * - Valid 18-digit Chinese Resident ID numbers (ISO 7064 Mod 11-2 check digit) -> `${ID_CARD_N}`
 * - Luhn-valid 16-19 digit bank card numbers (plain or 4-digit space/hyphen separated) -> `${BANK_CARD_N}`
 *
 * Every redacted secret is registered into [vault] (when provided) with `allowedDomains = emptySet()`
 * so neither the placeholder nor the raw secret can ever be exfiltrated through [SandboxNetworkProxy].
 *
 * Deduplication is stable per [SandboxSecretVault] instance: redacting the exact same secret twice
 * reuses the same placeholder.
 */
class SensitiveDataRedactor(
    private val vault: SandboxSecretVault? = null,
) {
    private class VaultState {
        val counters = HashMap<String, Int>()
        val valueToPlaceholder = HashMap<String, String>()
    }

    private val localState = VaultState()

    private fun state(): VaultState =
        if (vault == null) {
            localState
        } else {
            synchronized(vaultStates) {
                vaultStates.getOrPut(vault) { VaultState() }
            }
        }

    private fun placeholderFor(prefix: String, rawSecret: String): String {
        val st = state()
        synchronized(st) {
            st.valueToPlaceholder[rawSecret]?.let { return it }
            val next = (st.counters[prefix] ?: 0) + 1
            st.counters[prefix] = next
            val placeholder = "\${${prefix}_$next}"
            st.valueToPlaceholder[rawSecret] = placeholder
            if (vault != null && rawSecret.length <= 65_536) {
                vault.register(placeholder, rawSecret, emptySet())
            }
            return placeholder
        }
    }

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text

        // 1. Bearer tokens (preserve "Bearer " prefix, replace token only)
        out = BEARER_TOKEN_REGEX.replace(out) { m ->
            val prefix = m.groupValues[1]
            val token = m.groupValues[2]
            prefix + placeholderFor("SECRET", token)
        }

        // 2. Known API key / token formats
        out = API_KEY_REGEX.replace(out) { m ->
            placeholderFor("SECRET", m.value)
        }

        // 3. Valid 18-digit Chinese Resident ID numbers (before bank cards so 18-digit IDs get ID_CARD)
        out = CHINESE_ID_REGEX.replace(out) { m ->
            val candidate = m.value
            if (isValidChineseId(candidate)) {
                placeholderFor("ID_CARD", candidate)
            } else {
                candidate
            }
        }

        // 4. Luhn-valid 16-19 digit bank card numbers (plain or 4-digit space/hyphen separated)
        out = BANK_CARD_REGEX.replace(out) { m ->
            val candidate = m.value
            val digits = candidate.filter { it.isDigit() }
            if (isValidLuhn(digits)) {
                placeholderFor("BANK_CARD", candidate)
            } else {
                candidate
            }
        }

        return out
    }

    companion object {
        private val vaultStates = WeakHashMap<SandboxSecretVault, VaultState>()

        private val BEARER_TOKEN_REGEX = Regex(
            "(?i)\\b(Bearer\\s+)([A-Za-z0-9._-]{24,})(?![A-Za-z0-9._-])",
        )

        private val API_KEY_REGEX = Regex(
            "(?<![A-Za-z0-9_-])(?:" +
                "sk-[A-Za-z0-9_-]{20,}" +
                "|ghp_[A-Za-z0-9]{20,}" +
                "|github_pat_[A-Za-z0-9_]{20,}" +
                "|AKIA[0-9A-Z]{16}(?![A-Za-z0-9])" +
                "|AIza[0-9A-Za-z_-]{30,}" +
                "|xox[baprs]-[0-9A-Za-z-]{10,}" +
                ")",
        )

        private val CHINESE_ID_REGEX = Regex(
            "(?<!\\d)[1-9]\\d{5}(19|20)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?![\\dA-Za-z])",
        )

        private val BANK_CARD_REGEX = Regex(
            "(?<!\\d)(?:\\d{16,19}|\\d{4}(?: \\d{4}){3}(?: \\d{1,3})?|\\d{4}(?:-\\d{4}){3}(?:-\\d{1,3})?)(?!\\d)",
        )

        private val ID_WEIGHTS = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        private const val ID_CHECK_CHARS = "10X98765432"

        /** Validates Luhn checksum for 16-19 digit bank card numbers (rejects all-identical digits). */
        fun isValidLuhn(digits: String): Boolean {
            if (digits.length !in 16..19 || !digits.all { it.isDigit() }) return false
            if (digits.all { it == digits[0] }) return false
            var sum = 0
            var doubleDigit = false
            for (i in digits.length - 1 downTo 0) {
                var d = digits[i] - '0'
                if (doubleDigit) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                doubleDigit = !doubleDigit
            }
            return sum % 10 == 0
        }

        /** Validates 18-char Chinese Resident ID format, calendar date, and ISO 7064 Mod 11-2 check digit. */
        fun isValidChineseId(id: String): Boolean {
            if (id.length != 18) return false
            if (id[0] !in '1'..'9') return false
            for (i in 0 until 17) {
                if (!id[i].isDigit()) return false
            }
            val year = id.substring(6, 10).toIntOrNull() ?: return false
            val month = id.substring(10, 12).toIntOrNull() ?: return false
            val day = id.substring(12, 14).toIntOrNull() ?: return false
            if (year !in 1900..2099) return false
            if (runCatching { LocalDate.of(year, month, day) }.isFailure) return false

            var sum = 0
            for (i in 0 until 17) {
                sum += (id[i] - '0') * ID_WEIGHTS[i]
            }
            val expected = ID_CHECK_CHARS[sum % 11]
            return id[17].uppercaseChar() == expected
        }
    }
}
