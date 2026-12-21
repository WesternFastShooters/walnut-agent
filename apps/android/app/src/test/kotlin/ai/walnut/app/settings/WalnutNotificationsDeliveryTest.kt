package ai.walnut.app.settings

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalTime

class WalnutNotificationsDeliveryTest {
    private val nightQuietOn = ScheduledQuietHours(
        enabled = true,
        start = LocalTime.of(23, 0),
        end = LocalTime.of(7, 0),
    )

    private val nightQuietOff = ScheduledQuietHours(
        enabled = false,
        start = LocalTime.of(23, 0),
        end = LocalTime.of(7, 0),
    )

    @Test
    fun masterSwitchOffAlwaysBlocksRegardlessOfQuietHours() {
        assertEquals(
            DeliveryDecision.DisabledByUser,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = false,
                quietHours = nightQuietOff,
                now = LocalTime.of(12, 0),
            ),
        )
        assertEquals(
            DeliveryDecision.DisabledByUser,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = false,
                quietHours = nightQuietOn,
                now = LocalTime.of(23, 30),
            ),
        )
    }

    @Test
    fun quietHoursBlocksCrossMidnightWindowOnlyWhenEnabled() {
        assertEquals(
            DeliveryDecision.QuietHours,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = true,
                quietHours = nightQuietOn,
                now = LocalTime.of(23, 0),
            ),
        )
        assertEquals(
            DeliveryDecision.QuietHours,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = true,
                quietHours = nightQuietOn,
                now = LocalTime.of(2, 15),
            ),
        )
        assertEquals(
            DeliveryDecision.Allowed,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = true,
                quietHours = nightQuietOn,
                now = LocalTime.of(7, 0),
            ),
        )
        assertEquals(
            DeliveryDecision.Allowed,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = true,
                quietHours = nightQuietOn,
                now = LocalTime.of(22, 59),
            ),
        )
        assertEquals(
            DeliveryDecision.Allowed,
            WalnutNotifications.evaluateDelivery(
                remindersEnabled = true,
                quietHours = nightQuietOff,
                now = LocalTime.of(23, 30),
            ),
        )
    }
}
