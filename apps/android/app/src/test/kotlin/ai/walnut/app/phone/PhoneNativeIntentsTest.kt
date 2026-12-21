package ai.walnut.app.phone

import ai.walnut.app.phone.core.SystemAction
import ai.walnut.app.phone.shell.SystemIntents
import android.provider.AlarmClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class PhoneNativeIntentsTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun parsesAlarmDismissSnoozeAndShowKinds() {
        val dismiss = IntentSpec.parse(
            Args(mapOf("kind" to "alarm_dismiss", "search_mode" to "label", "message" to "起床")),
            zone,
        )
        assertTrue(dismiss is Either.Right)
        val d = (dismiss as Either.Right).value as IntentSpec.AlarmDismiss
        assertEquals("label", d.searchMode)
        assertEquals("起床", d.message)

        val snooze = IntentSpec.parse(Args(mapOf("kind" to "alarm_snooze", "snooze_minutes" to 10)), zone)
        assertTrue(snooze is Either.Right)
        assertEquals(10, ((snooze as Either.Right).value as IntentSpec.AlarmSnooze).snoozeMinutes)

        val showAlarms = IntentSpec.parse(Args(mapOf("kind" to "alarms_show")), zone)
        assertTrue(showAlarms is Either.Right && showAlarms.value is IntentSpec.AlarmsShow)

        val dismissTimer = IntentSpec.parse(Args(mapOf("kind" to "timer_dismiss", "message" to "泡茶")), zone)
        assertTrue(dismissTimer is Either.Right)
        assertEquals("泡茶", ((dismissTimer as Either.Right).value as IntentSpec.TimerDismiss).message)

        val showTimers = IntentSpec.parse(Args(mapOf("kind" to "timers_show")), zone)
        assertTrue(showTimers is Either.Right && showTimers.value is IntentSpec.TimersShow)
    }

    @Test
    fun parsesEmailDraftAndContactInsertKinds() {
        val email = IntentSpec.parse(
            Args(mapOf("kind" to "email_draft", "to" to "a@example.com, b@example.com", "subject" to "周报", "text" to "请查收")),
            zone,
        )
        assertTrue(email is Either.Right)
        val e = (email as Either.Right).value as IntentSpec.EmailDraft
        assertEquals(listOf("a@example.com", "b@example.com"), e.to)
        assertEquals("周报", e.subject)
        assertEquals("请查收", e.body)

        val emptyEmail = IntentSpec.parse(Args(mapOf("kind" to "email_draft")), zone)
        assertTrue(emptyEmail is Either.Left)

        val contact = IntentSpec.parse(
            Args(mapOf("kind" to "contact_insert", "name" to "张三", "number" to "138 0013 8000", "email" to "z@example.com")),
            zone,
        )
        assertTrue(contact is Either.Right)
        val c = (contact as Either.Right).value as IntentSpec.ContactInsert
        assertEquals("张三", c.name)
        assertEquals("13800138000", c.phone)
        assertEquals("z@example.com", c.email)

        val emptyContact = IntentSpec.parse(Args(mapOf("kind" to "contact_insert")), zone)
        assertTrue(emptyContact is Either.Left)
    }

    @Test
    fun systemIntentsAllowsNewAlarmAndTimerActions() {
        assertTrue(SystemIntents.allowed(AlarmClock.ACTION_DISMISS_ALARM, null))
        assertTrue(SystemIntents.allowed(AlarmClock.ACTION_SNOOZE_ALARM, null))
        assertTrue(SystemIntents.allowed(AlarmClock.ACTION_SHOW_ALARMS, null))
        assertTrue(SystemIntents.allowed(AlarmClock.ACTION_DISMISS_TIMER, null))
        assertTrue(SystemIntents.allowed(AlarmClock.ACTION_SHOW_TIMERS, null))
        assertFalse(SystemIntents.allowed(AlarmClock.ACTION_DISMISS_ALARM, "content://bad"))

        assertTrue(SystemAction.DismissAlarm().silent)
        assertTrue(SystemAction.SnoozeAlarm().silent)
        assertTrue(SystemAction.DismissTimer().silent)
        assertFalse(SystemAction.ShowAlarms.silent)
        assertFalse(SystemAction.ShowTimers.silent)
    }

    @Test
    fun canonicalToolNameMapsCallLog() {
        assertEquals("call_log", PhoneBridgeServer.canonicalToolName("phone_call_log"))
        assertEquals("call_log", PhoneBridgeServer.canonicalToolName("call_log"))
    }
}
