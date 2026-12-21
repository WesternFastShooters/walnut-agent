package ai.walnut.app.sandbox

import ai.walnut.app.phone.SmsPolicyHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveDataRedactorTest {

    @Test
    fun redactsLuhnValidBankCardsAndRegistersInVaultWithEmptyAllowedDomains() {
        val vault = SandboxSecretVault()
        val redactor = SensitiveDataRedactor(vault)

        val plainCard = "4111111111111111"
        val spacedCard = "4111 1111 1111 1111"
        val hyphenCard = "4111-1111-1111-1111"

        val out1 = redactor.redact("卡号 $plainCard 请勿泄露")
        assertEquals("卡号 \${BANK_CARD_1} 请勿泄露", out1)
        assertFalse(vault.isEmpty())

        // Both placeholder and raw secret must be blocked on ANY domain (even trusted LLM hosts)
        val placeholderCheck = vault.inspectAndSubstitute("api.openai.com", "card=\${BANK_CARD_1}")
        assertTrue(placeholderCheck is SandboxSecretVault.InspectResult.Block)
        val rawCheck = vault.inspectAndSubstitute("api.deepseek.com", "card=$plainCard")
        assertTrue(rawCheck is SandboxSecretVault.InspectResult.Block)

        // Space-separated and hyphen-separated Luhn-valid cards are also redacted
        val out2 = redactor.redact("Visa: $spacedCard / $hyphenCard")
        assertEquals("Visa: \${BANK_CARD_2} / \${BANK_CARD_3}", out2)
    }

    @Test
    fun doesNotRedactNonLuhnOrderNumbersPhoneNumbersDatesOrMaskedOtp() {
        val vault = SandboxSecretVault()
        val redactor = SensitiveDataRedactor(vault)

        val nonLuhnOrder = "订单号 1234567890123456 手机号 13812345678 下单日期 2026-12-16 14:30:00"
        assertEquals(nonLuhnOrder, redactor.redact(nonLuhnOrder))
        assertTrue("No secrets should be registered for non-sensitive text", vault.isEmpty())

        // All-zero 16-digit placeholder must not false-positive
        val zeros = "编号 0000000000000000"
        assertEquals(zeros, redactor.redact(zeros))
        assertTrue(vault.isEmpty())

        // SMS OTP masking stays asterisks and is not vaulted
        val otpSms = "【示例】您的验证码是 482910，5分钟内有效。"
        val masked = SmsPolicyHelper.maskVerificationCode(otpSms)
        assertEquals("【示例】您的验证码是 ******，5分钟内有效。", masked)
        assertEquals(masked, redactor.redact(masked))
        assertTrue(vault.isEmpty())
    }

    @Test
    fun redactsValidChineseResidentIdAndIgnoresInvalidCheckDigit() {
        val vault = SandboxSecretVault()
        val redactor = SensitiveDataRedactor(vault)

        val validDigitId = "110105199003071239"
        val validXId = "11010519900307128X"
        val invalidCheckDigitId = "110105199003071230"
        val invalidDateId = "110105199002301234"

        assertTrue(SensitiveDataRedactor.isValidChineseId(validDigitId))
        assertTrue(SensitiveDataRedactor.isValidChineseId(validXId))
        assertFalse(SensitiveDataRedactor.isValidChineseId(invalidCheckDigitId))
        assertFalse(SensitiveDataRedactor.isValidChineseId(invalidDateId))

        val input = "身份证A=$validDigitId 身份证B=$validXId 无效=$invalidCheckDigitId"
        val output = redactor.redact(input)
        assertEquals("身份证A=\${ID_CARD_1} 身份证B=\${ID_CARD_2} 无效=$invalidCheckDigitId", output)

        // Vault blocks both placeholder and raw ID
        assertTrue(vault.inspectAndSubstitute("example.com", "\${ID_CARD_1}") is SandboxSecretVault.InspectResult.Block)
        assertTrue(vault.inspectAndSubstitute("example.com", validXId) is SandboxSecretVault.InspectResult.Block)
    }

    @Test
    fun redactsApiKeysAndBearerTokensPreservingBearerPrefix() {
        val vault = SandboxSecretVault()
        val redactor = SensitiveDataRedactor(vault)

        val openaiKey = "sk-proj-1234567890abcdefghij123456"
        val ghToken = "ghp_AbCdEfGhIjKlMnOpQrStUvWxYz1234"
        val ghPat = "github_pat_11ABCDEFG_0123456789abcdef"
        val awsKey = "AKIAIOSFODNN7EXAMPLE"
        val googleKey = "AIzaSyDaGmWKa4JsXZ-HjGw7ISLn_3namBGewQe"
        val slackKey = "xoxb-123456789012-1234567890123"
        val bearerJwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0"

        val input = buildString {
            append("Authorization: Bearer $bearerJwt\n")
            append("openai=$openaiKey\n")
            append("gh=$ghToken\n")
            append("pat=$ghPat\n")
            append("aws=$awsKey\n")
            append("google=$googleKey\n")
            append("slack=$slackKey")
        }

        val out = redactor.redact(input)
        assertTrue("Bearer prefix must be preserved, got: $out", out.contains("Authorization: Bearer \${SECRET_1}"))
        assertTrue(out.contains("openai=\${SECRET_2}"))
        assertTrue(out.contains("gh=\${SECRET_3}"))
        assertTrue(out.contains("pat=\${SECRET_4}"))
        assertTrue(out.contains("aws=\${SECRET_5}"))
        assertTrue(out.contains("google=\${SECRET_6}"))
        assertTrue(out.contains("slack=\${SECRET_7}"))

        assertFalse(out.contains(bearerJwt))
        assertFalse(out.contains(openaiKey))
        assertFalse(out.contains(ghToken))
        assertFalse(out.contains(awsKey))
    }

    @Test
    fun duplicateSecretsReuseSamePlaceholderAcrossSharedVault() {
        val vault = SandboxSecretVault()
        val redactor1 = SensitiveDataRedactor(vault)
        val redactor2 = SensitiveDataRedactor(vault)

        val card = "4111111111111111"
        val key = "sk-test-1234567890abcdefghijkl"

        assertEquals("first=\${BANK_CARD_1}", redactor1.redact("first=$card"))
        assertEquals("again=\${BANK_CARD_1}", redactor1.redact("again=$card"))
        assertEquals("other-redactor=\${BANK_CARD_1}", redactor2.redact("other-redactor=$card"))

        assertEquals("k1=\${SECRET_1}", redactor1.redact("k1=$key"))
        assertEquals("k2=\${SECRET_1}", redactor2.redact("k2=$key"))
    }
}
