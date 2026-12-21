package ai.walnut.app.phone

import ai.walnut.app.phone.core.ApprovalDecision
import ai.walnut.app.phone.core.GateTarget
import ai.walnut.app.phone.core.HighRiskCategory
import ai.walnut.app.phone.core.IrrevAction
import ai.walnut.app.phone.core.IrreversibleDetector
import ai.walnut.app.phone.core.PhoneApprovalPolicy
import ai.walnut.app.phone.core.PhoneHighRiskBlacklist
import ai.walnut.app.phone.core.PhoneRiskJudge
import ai.walnut.app.phone.core.RunAttendance
import ai.walnut.app.phone.core.SensitiveAppRegistry
import ai.walnut.app.phone.core.SensitiveAppZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P0-2 / P1-5：钱类「词根 + 金额上下文」、应用商店安装、设置页只拦开关与提交。 */
class MoneyAndSettingsBlacklistTest {
    private val shop = screen(
        "com.shop.app",
        el("@e1", "耳机", listOf(0, 100, 999, 160), role = "TextView", clickable = false),
        el("@e2", "加入购物车", listOf(0, 900, 480, 990)),
        el("@e3", "立即购买¥1,299.00", listOf(500, 900, 999, 990)),
    )

    private fun hit(text: String, s: ai.walnut.app.phone.core.ScreenSnapshot = shop) =
        PhoneHighRiskBlacklist.matchScreenAction(null, text, null, s)

    private fun assertMoney(text: String, s: ai.walnut.app.phone.core.ScreenSnapshot = shop) {
        val h = hit(text, s)
        assertNotNull("Expected money hit for 「$text」", h)
        assertTrue(
            "Expected money/financial category for 「$text」 but was ${h!!.category}",
            h.category in setOf(HighRiskCategory.MONEY_PAYMENT, HighRiskCategory.MONEY_ORDER, HighRiskCategory.FINANCIAL_CONTRACT),
        )
        // 钱类一律禁止 AI 执行、不给确认按钮
        assertEquals(ApprovalDecision.ForbidHandoff, PhoneApprovalPolicy.decide(null, PhoneRiskJudge.assess(null, s), RunAttendance.Attended, h))
    }

    @Test
    fun priceButtonsAndLongCtaCopyAreMoney() {
        assertMoney("立即购买¥1,299.00")
        assertMoney("¥1,299.00 立即购买")
        assertMoney("立即购买，到手价1299元，支持花呗分期，下单立减50元，限时优惠仅剩今天")
        assertMoney("立即购买到手价1299元支持花呗分期付款")
        assertMoney("去结算(3)")
        assertMoney("待付款 去支付")
        assertMoney("微信支付")
    }

    @Test
    fun englishPurchaseVerbsAreMoney() {
        val play = screen("com.example.game")
        for (t in listOf("Buy", "Buy ₹100.00", "Buy now", "Purchase", "Subscribe", "Subscribe for $9.99/month", "Start free trial",
            "Pay $4.99", "Place order", "Checkout", "Order now", "Book now", "Reserve", "Renew", "Top up", "Send gift", "Donate")) {
            assertMoney(t, play)
        }
    }

    @Test
    fun membershipRenewalBookingAndGiftsAreMoney() {
        val s = screen("com.video.app")
        for (t in listOf("立即开通", "确认开通", "开通会员", "开通超级会员 ¥25/月", "0元试用（到期自动续费）", "立即续费", "续费",
            "立即预订", "预订", "预定酒店", "送礼", "赠送", "打赏", "充值", "刷礼物", "免费试用7天")) {
            assertMoney(t, s)
        }
    }

    @Test
    fun statusLabelsAndHeadlinesAreNotMoney() {
        val s = screen("com.news.app")
        for (t in listOf("已支付", "待付款", "支付方式", "购买记录", "我的订单", "Order history", "Track order", "Payment methods",
            "已开通", "加入购物车", "查看详情", "商品详情", "支付宝", "搜索",
            "微信支付推出新功能，今天起可以在小程序里直接分期", "Apple to buy startup for one billion dollars in record deal")) {
            assertNull("Unexpected money hit for 「$t」", hit(t, s))
        }
    }

    @Test
    fun confirmCtaOnScreenWithPayableAmountIsMoney() {
        val checkout = screen(
            "com.food.app",
            el("@e1", "合计 ¥58.00", listOf(0, 880, 500, 940), role = "TextView", clickable = false),
            el("@e2", "确认", listOf(600, 880, 999, 960)),
        )
        assertMoney("确认", checkout)
        val paywall = screen(
            "com.music.app",
            el("@e1", "¥25/月 连续包月，可随时取消", listOf(0, 500, 999, 560), role = "TextView", clickable = false),
            el("@e2", "Continue", listOf(100, 880, 900, 960)),
        )
        assertMoney("Continue", paywall)
        // 同样的「确认」在没有金额的普通弹窗里放行
        val dialog = screen("com.notes.app", el("@e1", "确定要退出编辑吗？", listOf(0, 400, 999, 460), role = "TextView", clickable = false), el("@e2", "确认", listOf(600, 600, 999, 660)))
        assertNull(hit("确认", dialog))
    }

    @Test
    fun detectorNoLongerSkipsLongCtaLabels() {
        val s = screen(
            "com.shop.app",
            el("@e1", "立即购买¥1,299.00", listOf(500, 900, 999, 990)),
            el("@e2", "立即购买到手价1299元支持花呗分期付款", listOf(0, 700, 999, 780)),
            el("@e3", "微信支付推出新功能今天起可以在小程序里直接分期", listOf(0, 300, 999, 360), role = "TextView"),
        )
        assertEquals(IrrevAction.order, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e1").put("snapshotId", "s1"), s, s)?.action)
        assertEquals(IrrevAction.order, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e2").put("snapshotId", "s1"), s, s)?.action)
        assertNull(IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e3").put("snapshotId", "s1"), s, s))
    }

    @Test
    fun allMajorAppStoresAreInstallZonesAndInstallVerbsAreForbidden() {
        val stores = mapOf(
            "com.android.vending" to "Install",
            "com.xiaomi.market" to "安装",
            "com.tencent.android.qqdownloader" to "下载",
            "com.bbk.appstore" to "安装",
            "com.heytap.market" to "安装",
            "com.huawei.appmarket" to "安装",
            "com.hihonor.appmarket" to "获取",
            "com.sec.android.app.samsungapps" to "Get",
        )
        for ((pkg, verb) in stores) {
            assertEquals(pkg, SensitiveAppZone.APP_STORE, SensitiveAppRegistry.classify(pkg))
            val h = hit(verb, screen(pkg))
            assertEquals("$pkg / $verb", HighRiskCategory.SYSTEM_PERMISSION_INSTALL, h?.category)
        }
        // 浏览/打开已装应用放行
        assertNull(hit("打开", screen("com.xiaomi.market")))
        assertNull(hit("Open", screen("com.android.vending")))
        assertNull(hit("已安装", screen("com.xiaomi.market")))
        assertNull(hit("排行榜", screen("com.xiaomi.market")))
    }

    @Test
    fun settingsOnlyBlocksTogglesAndCommitButtons() {
        val sw = el("@sw", "", listOf(820, 300, 999, 380), role = "Switch")
        val row = el("@row", "", listOf(0, 300, 999, 380), role = "LinearLayout")
        val settings = screen(
            "com.android.settings",
            el("@e1", "允许来自此来源的应用", listOf(0, 300, 800, 380), role = "TextView", clickable = false),
            row,
            sw,
        )
        // 菜单导航放行
        for (menu in listOf("通知", "无障碍", "应用权限", "安装未知应用", "显示在其他应用的上层", "开发者选项", "默认应用", "WLAN", "设备管理应用")) {
            assertNull("menu 「$menu」 should be allowed", hit(menu, settings))
        }
        // 开关与提交拦截
        assertEquals(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, PhoneHighRiskBlacklist.matchScreenAction(null, listOf(""), null, settings, sw)?.category)
        assertEquals(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, PhoneHighRiskBlacklist.matchScreenAction(null, listOf("允许来自此来源的应用"), null, settings, row)?.category)
        for (t in listOf("允许来自此来源的应用", "允许显示在其他应用的上层", "USB 调试", "设为默认", "允许", "确定", "开启", "Turn on", "OK")) {
            assertNotNull("「$t」 should be blocked", hit(t, settings))
        }
        assertEquals(HighRiskCategory.DESTRUCTIVE_APP_DATA, hit("强行停止", settings)?.category)
        assertEquals(HighRiskCategory.DESTRUCTIVE_APP_DATA, hit("清除数据", settings)?.category)
    }

    @Test
    fun okCueIsWholeWordOnly() {
        val installer = screen("com.android.packageinstaller")
        assertNotNull(hit("OK", installer))
        assertNull(hit("Book", installer))
        assertNull(hit("token", installer))
    }
}
