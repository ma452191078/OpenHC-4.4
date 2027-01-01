package io.github.gcbond.openhc.hicar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HicarMetadataPolicyTest {
    @Test
    fun retryDelaysMatchFiveSecondBurstThenFifteenSecondSteadyCadence() {
        assertEquals(0L, HicarMetadataPolicy.delayMs(0))
        assertEquals(2_000L, HicarMetadataPolicy.delayMs(1))
        assertEquals(5_000L, HicarMetadataPolicy.delayMs(2))
        assertEquals(15_000L, HicarMetadataPolicy.delayMs(3))
        assertEquals(15_000L, HicarMetadataPolicy.delayMs(39))
    }

    @Test
    fun retryWindowCoversFortyAttemptsAroundNineMinutes() {
        val steps = (0 until HicarMetadataPolicy.MAX_ATTEMPTS)
        assertEquals(40, steps.count { HicarMetadataPolicy.shouldRequest(it) })
        assertFalse(HicarMetadataPolicy.shouldRequest(HicarMetadataPolicy.MAX_ATTEMPTS))
        // 排程发出时刻累计偏移：0+2+5 秒起步加后续 37 次 15 秒间隔，对应约 9 分钟窗口。
        val totalDelayMs = steps.sumOf { HicarMetadataPolicy.delayMs(it) }
        assertEquals(562_000L, totalDelayMs)
        assertEquals(longArrayOf(1L).toList(), HicarMetadataPolicy.MODULES.toList())
        assertEquals(514, HicarMetadataPolicy.TYPE_METADATA_ABILITY)
    }

    @Test
    fun capabilityReplyWithoutStreamKeepsLowFrequencyRetryWhileStreamStopsIt() {
        // NAVIGATION:false 或 NAVIGATION:true 的能力应答但无 cmdId=5/515/517：都不能停，降为 30s 低频补查。
        val navFalseJson = """{"ResponseAAData":{"MEDIA":true,"NAVIGATION":false}}"""
        val navTrueJson = """{"ResponseAAData":{"MEDIA":true,"NAVIGATION":true}}"""
        assertEquals(false, HicarMetadataPolicy.parseNavCapability(navFalseJson))
        assertEquals(true, HicarMetadataPolicy.parseNavCapability(navTrueJson))
        assertEquals(null, HicarMetadataPolicy.parseNavCapability("not json"))

        // 前三次 0/2/5s 节奏：step0 后 2s、step1 后 3s（累计第 5 秒）、step2 后按能力走 15s/30s。
        assertEquals(2_000L, HicarMetadataPolicy.nextDelayAfterStep(0, capabilityReceived = false, streamAlive = false))
        assertEquals(3_000L, HicarMetadataPolicy.nextDelayAfterStep(1, capabilityReceived = true, streamAlive = false))
        assertEquals(30_000L, HicarMetadataPolicy.nextDelayAfterStep(2, capabilityReceived = true, streamAlive = false))
        assertEquals(15_000L, HicarMetadataPolicy.nextDelayAfterStep(5, capabilityReceived = false, streamAlive = false))
        assertEquals(30_000L, HicarMetadataPolicy.nextDelayAfterStep(20, capabilityReceived = true, streamAlive = false))
        assertEquals(null, HicarMetadataPolicy.nextDelayAfterStep(5, capabilityReceived = true, streamAlive = true))
        assertEquals(null, HicarMetadataPolicy.nextDelayAfterStep(5, capabilityReceived = false, streamAlive = true))
    }

    @Test
    fun watchdogTriggersOnMissingCmd5OrSilentTcpAndRateLimitsKicks() {
        val readyAt = 1_000L
        // 就绪 10 秒不到 20s 窗口不触发；21 秒仍无 cmdId=5 触发。
        assertEquals(null, HicarMetadataPolicy.watchdogKickReason(11_000L, readyAt, null, null, null, false, null))
        val kick = HicarMetadataPolicy.watchdogKickReason(21_000L, readyAt, null, null, null, false, null)
        assertTrue(kick != null && kick.contains("cmdId=5"))
        // 刚补发过（10 秒前）在 20s 限流窗口内不再重复补发。
        assertEquals(null, HicarMetadataPolicy.watchdogKickReason(31_000L, readyAt, null, null, null, false, lastKickAtMs = 21_000L))
        // 端口通告了但 TCP 20 秒没连上：触发。
        assertTrue(
            HicarMetadataPolicy.watchdogKickReason(30_000L, readyAt, portAnnouncedAtMs = 5_000L, tcpConnectedAtMs = null, lastFrameAtMs = null, streamAlive = false, lastKickAtMs = null) != null,
        )
        // TCP 连上 15 秒零帧触发；收到帧且 streamAlive=true 则完全停止看门狗。
        assertTrue(
            HicarMetadataPolicy.watchdogKickReason(40_000L, readyAt, portAnnouncedAtMs = 5_000L, tcpConnectedAtMs = 20_000L, lastFrameAtMs = null, streamAlive = false, lastKickAtMs = null) != null,
        )
        assertEquals(null, HicarMetadataPolicy.watchdogKickReason(60_000L, readyAt, 5_000L, 20_000L, 30_000L, streamAlive = true, null))
    }

    @Test
    fun requestPayloadUsesModelIdAsRequestCaller() {
        val body = String(HicarMetadataPolicy.requestPayload("08WBT001"), Charsets.UTF_8)
        assertEquals("""{"RequestAAData":7,"RequestCaller":"08WBT001","isRequestAllAudio":true}""", body)
        assertEquals("""{"RequestAAData":7,"RequestCaller":"","isRequestAllAudio":true}""", String(HicarMetadataPolicy.requestPayload(""), Charsets.UTF_8))
    }
}
