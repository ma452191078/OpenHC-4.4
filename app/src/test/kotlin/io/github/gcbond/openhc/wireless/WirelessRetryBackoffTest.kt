package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WirelessRetryBackoffTest {
    @Test
    fun audioDeadBackoffIsFiveFifteenFortyEightyThenCapsAndEventuallyGivesUp() {
        assertEquals(5_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(1))
        assertEquals(15_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(2))
        assertEquals(40_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(3))
        assertEquals(80_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(4))
        assertEquals(80_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(5))
        assertEquals(80_000L, WirelessRetryBackoff.audioDeadRetryDelayMs(6))
        assertNull(WirelessRetryBackoff.audioDeadRetryDelayMs(7), "超过上限必须放弃自愈，防止无限打断画面")
        assertNull(WirelessRetryBackoff.audioDeadRetryDelayMs(0))
    }

    @Test
    fun silentRetryDoublesFromFourSecondsAndCapsAtSixty() {
        assertEquals(8_000L, WirelessRetryBackoff.nextSilentDelay(WirelessRetryBackoff.SILENT_RETRY_MIN_MS))
        assertEquals(16_000L, WirelessRetryBackoff.nextSilentDelay(8_000L))
        assertEquals(32_000L, WirelessRetryBackoff.nextSilentDelay(16_000L))
        assertEquals(60_000L, WirelessRetryBackoff.nextSilentDelay(32_000L))
        assertEquals(60_000L, WirelessRetryBackoff.nextSilentDelay(60_000L))
    }

    @Test
    fun recoveryCallbackIsBlockedByAnyConflict() {
        assertTrue(WirelessRetryBackoff.canRunRecovery(false, false, false, false))
        assertFalse(WirelessRetryBackoff.canRunRecovery(attemptActive = true, false, false, false))
        assertFalse(WirelessRetryBackoff.canRunRecovery(attemptActive = false, userStopped = true, false, false), "用户停止后不得恢复重连")
        assertFalse(WirelessRetryBackoff.canRunRecovery(attemptActive = false, userStopped = false, wiredOnly = true, false))
        assertFalse(WirelessRetryBackoff.canRunRecovery(attemptActive = false, userStopped = false, wiredOnly = false, wiredActive = true), "有线在播时不得自动重连无线")
    }
}
