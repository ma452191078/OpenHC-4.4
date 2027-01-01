package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WiredAudioRecoveryPolicyTest {
    @Test
    fun softRetryLadderIs16s30s60sAboveWiredStopTimeoutAndBounded() {
        // 旧链路 WiredSession 的 15s 停链超时兜底（WIRED_STOP_TIMEOUT_MS）必须先完成。
        assertTrue(WiredAudioRecoveryPolicy.SOFT_RETRY_DELAYS_MS.all { it > 15_000L })
        assertEquals(16_000L, WiredAudioRecoveryPolicy.nextDelayMsOrNull(0))
        assertEquals(30_000L, WiredAudioRecoveryPolicy.nextDelayMsOrNull(1))
        assertEquals(60_000L, WiredAudioRecoveryPolicy.nextDelayMsOrNull(2))
        assertNull(WiredAudioRecoveryPolicy.nextDelayMsOrNull(3))
    }

    @Test
    fun startsOnlyWhenAudioSuspectThresholdMetAndSessionHealthy() {
        assertTrue(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(3, false, false, true, false))
        assertFalse(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(2, false, false, true, false), "未到阈值不动作")
        assertFalse(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(3, true, false, true, false), "已在收尾不重复触发")
        assertFalse(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(3, false, true, true, false), "已结束不触发")
        assertFalse(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(3, false, false, false, false), "用户已不要连接不触发")
        assertFalse(WiredAudioRecoveryPolicy.shouldStartSoftRecovery(3, false, false, true, true), "插着线按过停止不触发")
    }

    @Test
    fun fallsBackToReplugGateWhenSoftRetryExhaustedOrUserStops() {
        assertTrue(WiredAudioRecoveryPolicy.shouldScheduleSoftRetry(true, false, false, true, false, 0))
        assertFalse(WiredAudioRecoveryPolicy.shouldScheduleSoftRetry(true, false, false, true, false, 3), "3 次软重试耗尽后返回 false，回退 ReplugGate")
        assertFalse(WiredAudioRecoveryPolicy.shouldScheduleSoftRetry(false, false, false, true, false, 0), "非软恢复会话不走软重试")
        assertFalse(WiredAudioRecoveryPolicy.shouldScheduleSoftRetry(true, true, false, true, false, 0), "用户停止禁止软重试")
        assertFalse(WiredAudioRecoveryPolicy.shouldScheduleSoftRetry(true, false, true, true, false, 0), "未信任认证错误不做软重试")
    }
}
