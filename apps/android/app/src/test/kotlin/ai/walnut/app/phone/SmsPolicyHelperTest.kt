package ai.walnut.app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsPolicyHelperTest {
    @Test
    fun detectsVerificationCodesAndNeverTreatsThemAsMarketing() {
        assertTrue(SmsPolicyHelper.isVerificationCode("【支付宝】您的验证码是 482910，5分钟内有效，请勿泄露。"))
        assertTrue(SmsPolicyHelper.isVerificationCode("Your login verification code is 991234."))
        assertFalse(SmsPolicyHelper.isMarketing("【银行】您的验证码是 482910，回T退订"))

        assertFalse(SmsPolicyHelper.isVerificationCode("【顺丰】您的包裹已到达丰巢柜，取件码 8821。"))
        assertFalse(SmsPolicyHelper.isVerificationCode("【招商银行】您尾号1234信用卡消费人民币 268.00 元。"))
    }

    @Test
    fun filtersObviousMarketingMessages() {
        assertTrue(SmsPolicyHelper.isMarketing("【某商城】双十一限时特惠满300减50，点击抢购，回T退订"))
        assertTrue(SmsPolicyHelper.isMarketing("您有一笔20万免息额度待领取，回复TD拒收"))
        assertFalse(SmsPolicyHelper.isMarketing("【中国国航】您预订的CA1831航班登机口变更为B12，请提前前往。"))
        assertFalse(SmsPolicyHelper.isMarketing("【顺丰速运】快件已放至菜鸟驿站，取件码 12-3-4567。"))
    }

    @Test
    fun canonicalToolNameMapsAllFiveSpecChapter1NativeTools() {
        assertEquals("sms_list", PhoneBridgeServer.canonicalToolName("phone_sms_list"))
        assertEquals("contacts_search", PhoneBridgeServer.canonicalToolName("phone_contacts_search"))
        assertEquals("location", PhoneBridgeServer.canonicalToolName("phone_location"))
        assertEquals("system_state", PhoneBridgeServer.canonicalToolName("phone_system_state"))
        assertEquals("recorder", PhoneBridgeServer.canonicalToolName("phone_recorder"))
    }

    @Test
    fun verificationCodesAreMaskedByDefault() {
        val masked = SmsPolicyHelper.maskVerificationCode("【支付宝】您的验证码是 482910，5分钟内有效，请勿泄露。")
        assertFalse(masked.contains("482910"))
        assertTrue(masked.contains("******"))
        val plain = "【顺丰】您的包裹已到达丰巢柜，取件码 8821。"
        assertEquals(plain, SmsPolicyHelper.maskVerificationCode(plain))
    }
}
