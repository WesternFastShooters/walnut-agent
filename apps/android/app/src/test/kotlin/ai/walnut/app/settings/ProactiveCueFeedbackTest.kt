package ai.walnut.app.settings

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveCueFeedbackTest {
    @Test
    fun parsesCueWithPolicyFlagsAndId() {
        val raw = """{"cue":{"id":"cue-abc","headline":"你就说下周给方案","detail":"你就说：我们下周一前给方案。","notify":false,"notifyReason":"muted"}}"""
        val cue = ProactiveCueFeedback.parseCue(raw)!!
        assertEquals("cue-abc", cue.id)
        assertFalse("引擎判定静音时不弹系统通知", cue.notify)
        assertEquals("muted", cue.notifyReason)
        assertTrue(ProactiveCueFeedback.supportsFeedback(cue))
    }

    @Test
    fun legacyCueWithoutNotifyStillNotifiesButHasNoFeedback() {
        val cue = ProactiveCueFeedback.parseCue("""{"headline":"","detail":"对方在问价格，你可以先报区间"}""")!!
        assertTrue(cue.notify)
        assertEquals("对方在问价格，你可以先报区间".take(36), cue.headline)
        assertFalse(ProactiveCueFeedback.supportsFeedback(cue))
    }

    @Test
    fun rejectsEmptyOrBrokenCue() {
        assertNull(ProactiveCueFeedback.parseCue("not json"))
        assertNull(ProactiveCueFeedback.parseCue("""{"cue":{"id":"x"}}"""))
    }

    @Test
    fun buildsFeedbackBodyOnlyForValidOutcomes() {
        val body = JSONObject(ProactiveCueFeedback.buildFeedbackJson("cue-1", "ANNOYED")!!)
        assertEquals("cue-1", body.getString("cueId"))
        assertEquals("annoyed", body.getString("outcome"))
        assertEquals("notification", body.getString("source"))
        assertEquals("adopted", JSONObject(ProactiveCueFeedback.buildFeedbackJson("cue-1", "adopted")!!).getString("outcome"))
        assertEquals("ignored", JSONObject(ProactiveCueFeedback.buildFeedbackJson("cue-1", "ignored")!!).getString("outcome"))
        assertNull(ProactiveCueFeedback.buildFeedbackJson("cue-1", "whatever"))
        assertNull(ProactiveCueFeedback.buildFeedbackJson("  ", "adopted"))
        assertEquals("/api/proactive/feedback", ProactiveCueFeedback.FEEDBACK_PATH)
    }
}
