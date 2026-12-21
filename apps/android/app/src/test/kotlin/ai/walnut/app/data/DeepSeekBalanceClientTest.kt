package ai.walnut.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekBalanceClientTest {

    @Test
    fun parseDeepSeekBalancePrefersCnyAndFallsBackToFirstEntry() {
        val multiCurrency = """
            {
              "is_available": true,
              "balance_infos": [
                {"currency": "USD", "total_balance": "15.00", "granted_balance": "0.00", "topped_up_balance": "15.00"},
                {"currency": "CNY", "total_balance": "110.50", "granted_balance": "10.00", "topped_up_balance": "100.50"}
              ]
            }
        """.trimIndent()
        val cny = parseDeepSeekBalance(multiCurrency)
        assertNotNull(cny)
        assertEquals("CNY", cny!!.currency)
        assertEquals("¥", cny.symbol)
        assertEquals(110.50, cny.total, 1e-6)
        assertEquals(10.00, cny.granted!!, 1e-6)
        assertEquals(100.50, cny.toppedUp!!, 1e-6)
        assertTrue(cny.available)
        assertEquals("¥110.50", cny.formatAmount())

        val usdOnly = """
            {
              "is_available": false,
              "balance_infos": [
                {"currency": "USD", "total_balance": "0.00", "granted_balance": "0.00", "topped_up_balance": "0.00"}
              ]
            }
        """.trimIndent()
        val usd = parseDeepSeekBalance(usdOnly)
        assertNotNull(usd)
        assertEquals("USD", usd!!.currency)
        assertEquals("$", usd.symbol)
        assertFalse(usd.available)
        assertEquals("$0.00", usd.formatAmount())

        assertNull(parseDeepSeekBalance("""{"is_available":true,"balance_infos":[]}"""))
        assertNull(parseDeepSeekBalance("not-json"))
    }

    @Test
    fun balanceResultOfMapsHttpStatusCodesCleanly() {
        val ok = balanceResultOf(
            200,
            """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"42.00"}]}""",
        )
        assertTrue(ok is BalanceResult.Ok)
        assertEquals(42.0, (ok as BalanceResult.Ok).balance.total, 1e-6)

        assertEquals(BalanceResult.InvalidKey, balanceResultOf(401, """{"error":"unauthorized"}"""))
        assertEquals(BalanceResult.InvalidKey, balanceResultOf(403, """{"error":"forbidden"}"""))
        assertEquals(BalanceResult.Unavailable, balanceResultOf(500, "internal error"))
        assertEquals(BalanceResult.Unavailable, balanceResultOf(200, "corrupt"))
    }

    @Test
    fun balanceUiStateComputesLowAndBannerVisibility() {
        val lowBal = DeepSeekBalance(currency = "CNY", total = 3.2, available = true)
        val state = BalanceUiState(
            status = BalanceStatus.Ok,
            balance = lowBal,
            threshold = 5.0,
            bannerDismissed = false,
        )
        assertTrue(state.isLow)
        assertTrue(state.showLowBanner)

        // Dismissed banner stays hidden without losing isLow
        val dismissed = state.copy(bannerDismissed = true)
        assertTrue(dismissed.isLow)
        assertFalse(dismissed.showLowBanner)

        // Threshold 0 disables low alert unless API reports unavailable
        val alertOff = state.copy(threshold = 0.0)
        assertFalse(alertOff.isLow)
        assertFalse(alertOff.showLowBanner)

        val depleted = state.copy(threshold = 0.0, balance = lowBal.copy(total = 0.0, available = false))
        assertTrue(depleted.isLow)
        assertTrue(depleted.showLowBanner)
    }

    @Test
    fun formatBalanceThresholdFormatsWholeAndDecimalValues() {
        assertEquals("¥5", formatBalanceThreshold(5.0))
        assertEquals("$10", formatBalanceThreshold(10.0, "$"))
        assertEquals("¥0.5", formatBalanceThreshold(0.5))
    }
}
