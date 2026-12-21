package ai.walnut.app.phone

import ai.walnut.app.phone.core.GateTarget
import ai.walnut.app.phone.core.IrrevAction
import ai.walnut.app.phone.core.IrreversibleDetector
import ai.walnut.app.phone.core.ScreenSnapshot
import ai.walnut.app.phone.core.UiElement
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MikaIrreversibleDetectorTest {
    private fun element(
        ref: String,
        name: String,
        role: String = "button",
        clickable: Boolean = true,
        editable: Boolean = false,
        focused: Boolean = false,
        bounds: List<Int> = listOf(100, 200, 300, 300),
    ) = UiElement(
        ref = ref,
        role = role,
        name = name,
        centerX = (bounds[0] + bounds[2]) / 2,
        centerY = (bounds[1] + bounds[3]) / 2,
        bounds = bounds,
        resourceId = null,
        clickable = clickable,
        editable = editable,
        scrollable = false,
        focused = focused,
    )

    @Test
    fun benignCalculatorAndAmapButtonsNeverTriggerConfirmation() {
        val calcSnap = ScreenSnapshot(
            snapshotId = "s1",
            packageName = "com.miui.calculator",
            width = 900,
            height = 2000,
            elements = listOf(
                element("@e1", "1"),
                element("@e2", "2"),
                element("@e3", "×"),
                element("@e4", "="),
                element("@e5", "清除"),
            ),
        )
        for (ref in listOf("@e1", "@e2", "@e3", "@e4", "@e5")) {
            val args = JSONObject().put("ref", ref).put("snapshotId", "s1")
            assertNull("Expected no confirmation for $ref", IrreversibleDetector.classify(GateTarget.Tap, args, calcSnap, calcSnap))
        }

        val amapSnap = ScreenSnapshot(
            snapshotId = "s2",
            packageName = "com.autonavi.minimap",
            width = 900,
            height = 2000,
            elements = listOf(
                element("@e1", "北京南站", role = "textbox", clickable = true, editable = true, focused = true),
                element("@e2", "搜索"),
                element("@e3", "查看详情"),
            ),
        )
        assertNull(IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e2").put("snapshotId", "s2"), amapSnap, amapSnap))
        assertNull(IrreversibleDetector.classify(GateTarget.Enter, JSONObject().put("pressEnter", true).put("ref", "@e1").put("snapshotId", "s2"), amapSnap, amapSnap))
    }

    @Test
    fun highRiskActionsAreClassifiedCorrectly() {
        val paySnap = ScreenSnapshot(
            snapshotId = "s3",
            packageName = "com.eg.android.AlipayGphone",
            width = 900,
            height = 2000,
            elements = listOf(
                element("@e1", "确认支付"),
                element("@e2", "发送"),
                element("@e3", "删除"),
                element("@e4", "提交订单"),
            ),
        )
        assertEquals(IrrevAction.pay, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e1").put("snapshotId", "s3"), paySnap, paySnap)?.action)
        assertEquals(IrrevAction.send, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e2").put("snapshotId", "s3"), paySnap, paySnap)?.action)
        assertEquals(IrrevAction.delete, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e3").put("snapshotId", "s3"), paySnap, paySnap)?.action)
        assertEquals(IrrevAction.order, IrreversibleDetector.classify(GateTarget.Tap, JSONObject().put("ref", "@e4").put("snapshotId", "s3"), paySnap, paySnap)?.action)
    }
}
