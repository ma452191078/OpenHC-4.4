package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WiredPreCarRetryPolicyTest {
    @Test
    fun backoffIsTwoFiveTenSecondsThenBoundedOut() {
        assertEquals(2_000L, WiredPreCarRetryPolicy.nextDelayMsOrNull(0))
        assertEquals(5_000L, WiredPreCarRetryPolicy.nextDelayMsOrNull(1))
        assertEquals(10_000L, WiredPreCarRetryPolicy.nextDelayMsOrNull(2))
        assertNull(WiredPreCarRetryPolicy.nextDelayMsOrNull(3))
        assertNull(WiredPreCarRetryPolicy.nextDelayMsOrNull(-1))
    }

    @Test
    fun onlyTransientPreCarFailuresScheduleRetry() {
        val base = WiredPreCarRetryPolicy.shouldSchedule(
            replugRequired = false, causeIsUserStop = false, authNotTrusted = false,
            connectionWanted = true, stoppedWhilePlugged = false, retriesDone = 0,
        )
        assertTrue(base)

        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(true, false, false, true, false, 0), "已发 carInfo 走 ReplugGate 不走原地重试")
        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(false, true, false, true, false, 0), "用户停止不重试")
        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(false, false, true, true, false, 0), "未信任认证失败重试无意义")
        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(false, false, false, false, false, 0), "connectionWanted=false 不重试")
        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(false, false, false, true, true, 0), "插着线按过停止不重试")
        assertFalse(WiredPreCarRetryPolicy.shouldSchedule(false, false, false, true, false, WiredPreCarRetryPolicy.MAX_RETRIES), "达到上限后停止重试")
    }
}
