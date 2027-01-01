package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartStopPolicyTest {

    @Test
    fun rapidFiveSecondStartStopStormCreatesListenerAtMostTwice() {
        // 模拟 GUG7Y7：5 秒内用户/回调交替 start/stop 10 轮（每 500ms 一轮），每次会话都没手机连上。
        var t = 1_000L
        var listenerCreations = 0
        var lastStartRequestedAt = 0L
        var currentSessionStartedAt = 0L
        var currentSessionAlive = false
        var currentHasProgress = false

        repeat(10) {
            // 手动开始
            if (!StartStopPolicy.isDuplicateManualStart(t, lastStartRequestedAt)) {
                lastStartRequestedAt = t
                if (!currentSessionAlive) {
                    listenerCreations++
                    currentSessionStartedAt = t
                    currentSessionAlive = true
                }
            }
            // 用户停止（3 秒无进展会话收尾后不立刻重建监听）
            if (currentSessionAlive) {
                currentSessionAlive = false
                if (StartStopPolicy.shouldRebuildQrAfterUserStop(t + 500, currentSessionStartedAt, currentHasProgress)) {
                    listenerCreations++
                    currentSessionStartedAt = t + 500
                    currentSessionAlive = true
                } else {
                    // 空闲页停在原处，不重建蓝牙监听
                }
            }
            t += 500L
        }
        assertTrue(listenerCreations <= 2, "5 秒内 10 轮猛点，蓝牙监听创建次数应 ≤ 2，实际 $listenerCreations")
    }

    @Test
    fun validManualClickAfterCooldownStillStarts() {
        assertFalse(StartStopPolicy.isDuplicateManualStart(10_000L, 6_900L))
        assertTrue(StartStopPolicy.isDuplicateManualStart(9_500L, 7_000L))
        assertTrue(StartStopPolicy.shouldRebuildQrAfterUserStop(10_000L, 5_000L, stoppedSessionHadProgress = false))
        assertTrue(StartStopPolicy.shouldRebuildQrAfterUserStop(6_000L, 5_500L, stoppedSessionHadProgress = true))
    }

    @Test
    fun peerTeardownOnlySuppressesReconnectForExplicitUserDisconnectOne() {
        assertTrue(WirelessRetryBackoff.peerTeardownSuppressesReconnect(userDisconnectFlag = true))
        assertFalse(WirelessRetryBackoff.peerTeardownSuppressesReconnect(userDisconnectFlag = false), "518 isUserDisconnect=0 要自动回连")
        assertFalse(WirelessRetryBackoff.peerTeardownSuppressesReconnect(userDisconnectFlag = null), "没收到 518 的 PEER_TEARDOWN 也允许自动回连")

        assertEquals(5_000L, WirelessRetryBackoff.peerDisconnectDelayMs(1))
        assertEquals(15_000L, WirelessRetryBackoff.peerDisconnectDelayMs(2))
        assertEquals(40_000L, WirelessRetryBackoff.peerDisconnectDelayMs(3))
        assertEquals(80_000L, WirelessRetryBackoff.peerDisconnectDelayMs(4))
        assertNull(WirelessRetryBackoff.peerDisconnectDelayMs(5))
        assertFalse(WirelessRetryBackoff.canRunRecovery(attemptActive = false, userStopped = true, wiredOnly = false, wiredActive = false))
    }
}
