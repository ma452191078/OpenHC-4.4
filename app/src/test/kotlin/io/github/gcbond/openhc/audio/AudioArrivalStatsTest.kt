package io.github.gcbond.openhc.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioArrivalStatsTest {

    @Test
    fun sufficientPacketsWithStarvationAreAttributedToCarSide() {
        val stats = AudioArrivalStats()
        // 20ms 一包，1 秒 50 包：包率和间隔都正常，中间仍发生一次缓冲放空。
        for (t in 0L..980L step 20L) {
            stats.onPacket(t, expectedIntervalMillis = 20.0)
        }
        stats.onStarvation(500L)
        val snap = stats.snapshot(1_000L)
        assertEquals(AudioArrivalStats.Attribution.CAR_SIDE, snap.attribution)
        assertEquals(50, snap.packetCount)
        assertEquals(20L, snap.maxIntervalMs)
        assertEquals(1, snap.starvations)
        assertTrue(snap.summaryText().contains("车机侧"), snap.summaryText())
    }

    @Test
    fun sparsePacketsWithStarvationAreAttributedToUpstream() {
        val stats = AudioArrivalStats()
        // 100ms 才一包（约 10 包/秒，远低于最低期望 20 包/秒）。
        for (t in 0L..1_000L step 100L) {
            stats.onPacket(t, expectedIntervalMillis = 20.0)
        }
        stats.onStarvation(900L)
        val snap = stats.snapshot(1_000L)
        assertEquals(AudioArrivalStats.Attribution.UPSTREAM_OR_NETWORK, snap.attribution)
        assertTrue(snap.summaryText().contains("上游手机发包不足"), snap.summaryText())
    }

    @Test
    fun singleGapOver300msIsAttributedToUpstreamEvenWhenTotalRateLooksEnough() {
        val stats = AudioArrivalStats()
        // 两段密集小包把平均包率抬得很高，但中间出现一次 455ms 断档。
        for (t in 0L..195L step 5L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        stats.onPacket(650L, expectedIntervalMillis = 20.0)
        for (t in 655L..1_000L step 5L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        stats.onStarvation(700L)

        val snap = stats.snapshot(1_000L)
        assertTrue(snap.packetsPerSecond > 20.0, "包率应高于 20：${snap.packetsPerSecond}")
        assertTrue(snap.maxIntervalMs > 300L, "最大包间隔应超过 300ms：${snap.maxIntervalMs}")
        assertEquals(AudioArrivalStats.Attribution.UPSTREAM_OR_NETWORK, snap.attribution)
    }

    @Test
    fun ongoingSilenceIsMeasuredWithoutWaitingForNextPacket() {
        val stats = AudioArrivalStats()
        for (t in 0L..500L step 20L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        // 500ms 后手机停发，到 900ms 时已经 400ms 没来包。
        stats.onStarvation(880L)
        val snap = stats.snapshot(900L)
        assertEquals(400L, snap.maxIntervalMs)
        assertEquals(AudioArrivalStats.Attribution.UPSTREAM_OR_NETWORK, snap.attribution)
    }

    @Test
    fun longIntervalAacCodecIsNotMisjudgedByFixed20PacketsPerSecondRule() {
        val stats = AudioArrivalStats()
        // 16kHz AAC：1024 采样 / 16kHz = 64ms 一包，名义包率约 15.6 包/秒。
        for (t in 0L..1_000L step 64L) {
            stats.onPacket(t, expectedIntervalMillis = 64.0)
        }
        stats.onStarvation(600L)
        val snap = stats.snapshot(1_000L)
        assertEquals(AudioArrivalStats.Attribution.CAR_SIDE, snap.attribution)
    }

    @Test
    fun startupPartialWindowDoesNotExtrapolateTooFewPacketsIntoFalseUpstream() {
        val stats = AudioArrivalStats()
        // 起播刚 200ms：收到 10 包（50 包/秒），覆盖率只有 200ms。
        for (t in 0L..180L step 20L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        stats.onStarvation(190L)
        val snap = stats.snapshot(200L)
        assertEquals(200L, snap.coveredMillis)
        assertEquals(AudioArrivalStats.Attribution.CAR_SIDE, snap.attribution)
    }

    @Test
    fun noStarvationNeverBlamesEitherSide() {
        val stats = AudioArrivalStats()
        for (t in 0L..1_000L step 20L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        val snap = stats.snapshot(1_000L)
        assertEquals(AudioArrivalStats.Attribution.NO_STARVATION, snap.attribution)
        assertEquals(0, snap.starvations)
    }

    @Test
    fun summaryPollIsAtMostOncePerIntervalAndSilentWhenIdle() {
        val stats = AudioArrivalStats()
        for (t in 0L..980L step 20L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        assertNull(stats.pollSummary(0L))
        assertNull(stats.pollSummary(500L))
        val first = assertNotNull(stats.pollSummary(1_000L))
        assertEquals(50, first.packetCount)
        // 同一时刻或间隔未到不再给第二条。
        assertNull(stats.pollSummary(1_000L))
        assertNull(stats.pollSummary(1_500L))
        // 1000ms 之后没有任何收包：跨过 1 秒摘要边界也不输出空闲摘要。
        assertNull(stats.pollSummary(2_100L))
        for (t in 3_000L..10_000L step 1_000L) {
            assertNull(stats.pollSummary(t), "空闲期不应产出摘要：$t")
        }
    }

    @Test
    fun oldStarvationsAgeOutOfRollingWindow() {
        val stats = AudioArrivalStats()
        stats.onStarvation(100L)
        for (t in 1_500L..2_500L step 20L) stats.onPacket(t, expectedIntervalMillis = 20.0)
        val snap = stats.snapshot(2_500L)
        assertEquals(0, snap.starvations)
        assertEquals(AudioArrivalStats.Attribution.NO_STARVATION, snap.attribution)
    }

    @Test
    fun expectedIntervalEstimationHandlesPcmAacAndInvalidInputs() {
        // 48kHz 16bit 立体声：一帧 4 字节，960 帧 × 4 字节 = 3840 字节 = 20ms。
        assertEquals(20.0, AudioArrivalStats.expectedIntervalMillis(false, 48_000, 16, 2, 3840), 0.001)
        // 16kHz 单声道 AAC：1024 / 16000 = 64ms。
        assertEquals(64.0, AudioArrivalStats.expectedIntervalMillis(true, 16_000, 16, 1, 200), 0.001)
        assertEquals(20.0, AudioArrivalStats.expectedIntervalMillis(false, 0, 16, 2, 3840), 0.001)
        assertEquals(20.0, AudioArrivalStats.expectedIntervalMillis(false, 48_000, 16, 2, 0), 0.001)
    }
}
