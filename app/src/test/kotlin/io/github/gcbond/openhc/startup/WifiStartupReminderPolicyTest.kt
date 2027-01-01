package io.github.gcbond.openhc.startup

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WifiStartupReminderPolicyTest {
    @Test
    fun wifiEnabledAndNotRemindedTriggersReminder() {
        assertTrue(WifiStartupReminderPolicy.shouldRemind(wifiEnabled = true, alreadyReminded = false))
    }

    @Test
    fun wifiDisabledNeverTriggersReminder() {
        assertFalse(WifiStartupReminderPolicy.shouldRemind(wifiEnabled = false, alreadyReminded = false))
        assertFalse(WifiStartupReminderPolicy.shouldRemind(wifiEnabled = false, alreadyReminded = true))
    }

    @Test
    fun sameProcessStartOnlyRemindsOnce() {
        assertFalse(WifiStartupReminderPolicy.shouldRemind(wifiEnabled = true, alreadyReminded = true))
    }
}
