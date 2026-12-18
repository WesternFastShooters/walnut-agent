package ai.pieto.app.phone

import ai.pieto.app.phone.core.LaunchChooser
import ai.pieto.app.phone.core.SplashAd
import ai.pieto.app.phone.core.UiElement
import ai.pieto.app.phone.core.normalize
import ai.pieto.app.phone.display.FrameMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaDisplayMathTest {
    @Test
    fun blackFrameAndNormalizeWorkAccurately() {
        assertTrue(FrameMath.isBlack(100, 200) { _, _ -> 0xFF000000.toInt() })
        assertFalse(FrameMath.isBlack(100, 200) { _, _ -> 0xFFFFFFFF.toInt() })
        assertEquals(0, normalize(0, 1080))
        assertEquals(999, normalize(1079, 1080))
    }

    @Test
    fun splashSkipTextAndLaunchChooserMatchExpectedPatterns() {
        assertTrue(SplashAd.isSkipText("跳过"))
        assertTrue(SplashAd.isSkipText("3s 跳过广告"))
        assertTrue(SplashAd.isSkipText("Skip Ad"))
        assertFalse(SplashAd.isSkipText("立即购买会员享优惠"))

        val opts = LaunchChooser.options(
            appLabel = "微信",
            elements = listOf(
                UiElement("@e1", "text", "微信", 200, 800, listOf(100, 750, 300, 850), null, true, false, false),
                UiElement("@e2", "text", "微信（分身）", 600, 800, listOf(500, 750, 700, 850), null, true, false, false),
            ),
            profiles = listOf("分身"),
        )
        assertNotNull(opts)
        assertEquals(2, opts!!.size)
        assertEquals(false, opts[0].clone)
        assertEquals(true, opts[1].clone)
    }
}
