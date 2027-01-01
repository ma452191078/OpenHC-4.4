package io.github.gcbond.openhc.audio

import java.util.ArrayDeque
import kotlin.math.abs

/**
 * 一路音频的到达与放空归因统计（纯 JVM 逻辑，不依赖 Android，方便单测）。
 *
 * 口径说明（所有时间戳用同一单调时钟毫秒值传入，例如 elapsedRealtime）：
 * - 滚动窗口默认 1 秒：记录窗口内收到的包到达时刻、窗口内完成的相邻包间隔，以及窗口内发生的缓冲放空次数。
 * - 最大包间隔 [Snapshot.maxIntervalMs] 同时考虑「窗口内已完成的相邻包间隔」和「距当前时刻还没来下一包的持续空窗」，
 *   这样手机一旦停发，不用等下一包到达也能看出空窗拉长了。
 * - 期望包间隔由调用方按编码与包长估算传入（默认 20ms，约 50 包/秒）。放空时按下面规则归因：
 *   1. 窗口内没有放空 → [Attribution.NO_STARVATION]。
 *   2. 放空时看最低期望包率：min(20 包/秒, 名义包率 × 0.5)。取 20 包/秒封顶是为了不让 16kHz AAC（一包 64ms，
 *      名义约 15.6 包/秒）这类大间隔编码被「不足 20 包/秒」硬误伤；低于这个速率说明包到得太稀。
 *   3. 包率低于最低期望包率，或最大包间隔超过 [MAX_PACKET_INTERVAL_MS]（300ms，能容忍 WiFi 扫描等短时抖动但
 *      不容忍上百毫秒的持续断流/空窗）→ [Attribution.UPSTREAM_OR_NETWORK]（手机发包不足或网络丢包）。
 *   4. 收包速率和间隔都正常却仍然放空 → [Attribution.CAR_SIDE]（车机侧解码、AudioTrack 写入或线程调度延迟）。
 */
internal class AudioArrivalStats(
    private val windowMillis: Long = 1_000L,
    private val summaryIntervalMillis: Long = 1_000L,
    defaultExpectedIntervalMs: Double = DEFAULT_EXPECTED_INTERVAL_MS,
) {
    enum class Attribution(val label: String, val hint: String) {
        NO_STARVATION("窗口内未放空", "未发生缓冲放空"),

        UPSTREAM_OR_NETWORK("上游手机发包不足/网络丢包", "收包速率偏低或出现大间隔空窗，优先查手机发包与无线链路"),

        CAR_SIDE("车机侧消费/调度延迟", "收包速率和间隔正常但仍放空，优先查本机解码/音轨写入/线程调度"),
    }

    private data class IntervalSample(val atMillis: Long, val intervalMs: Long)

    data class Snapshot(
        val windowMillis: Long,
        /** 本次滚动窗口实际被观测覆盖的时长（启动未满一个窗口时小于 [windowMillis]，避免刚起播速率外推失真）。 */
        val coveredMillis: Long,
        val packetCount: Int,
        val packetsPerSecond: Double,
        val maxIntervalMs: Long,
        val avgIntervalMs: Double,
        /** 相邻包间隔相对期望间隔的平均绝对偏差（毫秒），衡量期望包间隔抖动。 */
        val intervalJitterMs: Double,
        val starvations: Int,
        val expectedIntervalMs: Double,
        val attribution: Attribution,
    ) {
        /** 一行中文摘要，供周期汇总和异常告警共用，保证两种日志口径一致。 */
        fun summaryText(): String {
            val pps = "%.1f".format(packetsPerSecond)
            val expected = "%.1f".format(expectedIntervalMs)
            val jitter = "%.1f".format(intervalJitterMs)
            val avg = "%.1f".format(avgIntervalMs)
            return "近${coveredMillis}ms收包 $packetCount 个（${pps}包/秒），期望间隔 ${expected}ms，" +
                "间隔均值/抖动 ${avg}/${jitter}ms，最大包间隔 ${maxIntervalMs}ms，放空 $starvations 次；" +
                "归因：${attribution.label}（${attribution.hint}）"
        }
    }

    private val packetTimes = ArrayDeque<Long>()
    private val intervals = ArrayDeque<IntervalSample>()
    private val starvationTimes = ArrayDeque<Long>()

    private var firstActivityAt: Long? = null
    private var lastPacketAt: Long? = null
    private var expectedIntervalMs: Double =
        if (defaultExpectedIntervalMs.isFinite() && defaultExpectedIntervalMs > 0.0) defaultExpectedIntervalMs
        else DEFAULT_EXPECTED_INTERVAL_MS

    // 摘要轮询用的区间计数：每次 pollSummary 返回非空（或跨区间确认空闲）后清零。
    private var lastSummaryAt: Long? = null
    private var summaryPackets = 0
    private var summaryStarvations = 0

    @Synchronized
    fun onPacket(nowMillis: Long, expectedIntervalMillis: Double? = null) {
        if (expectedIntervalMillis != null && expectedIntervalMillis.isFinite() &&
            expectedIntervalMillis >= MIN_EXPECTED_INTERVAL_MS && expectedIntervalMillis <= MAX_EXPECTED_INTERVAL_MS
        ) {
            this.expectedIntervalMs = expectedIntervalMillis
        }
        val previous = lastPacketAt
        if (firstActivityAt == null) firstActivityAt = nowMillis
        if (previous != null && nowMillis >= previous) {
            intervals.addLast(IntervalSample(nowMillis, nowMillis - previous))
        }
        packetTimes.addLast(nowMillis)
        lastPacketAt = nowMillis
        summaryPackets++
        if (lastSummaryAt == null) lastSummaryAt = nowMillis
        prune(nowMillis)
    }

    @Synchronized
    fun onStarvation(nowMillis: Long) {
        if (firstActivityAt == null) firstActivityAt = nowMillis
        starvationTimes.addLast(nowMillis)
        summaryStarvations++
        if (lastSummaryAt == null) lastSummaryAt = nowMillis
        prune(nowMillis)
    }

    /**
     * 距上次摘要满 [summaryIntervalMillis] 时尝试取一次摘要：该区间内只要有收包或放空就返回 [Snapshot] 并推进窗口；
     * 区间内完全空闲（手机暂停、没发包）则返回 null 且不刷屏。间隔未到也返回 null（每秒最多一条）。
     */
    @Synchronized
    fun pollSummary(nowMillis: Long): Snapshot? {
        prune(nowMillis)
        val last = lastSummaryAt ?: return null
        if (nowMillis - last < summaryIntervalMillis) return null
        lastSummaryAt = nowMillis
        val active = summaryPackets > 0 || summaryStarvations > 0
        summaryPackets = 0
        summaryStarvations = 0
        if (!active) return null
        return buildSnapshot(nowMillis)
    }

    @Synchronized
    fun snapshot(nowMillis: Long): Snapshot {
        prune(nowMillis)
        return buildSnapshot(nowMillis)
    }

    private fun buildSnapshot(nowMillis: Long): Snapshot {
        val coveredMillis = firstActivityAt
            ?.let { (nowMillis - it).coerceIn(1L, windowMillis) }
            ?: windowMillis
        val packetCount = packetTimes.size
        val pps = packetCount * 1000.0 / coveredMillis

        var maxInterval = 0L
        var sumInterval = 0.0
        var sumJitter = 0.0
        var intervalCount = 0
        for (sample in intervals) {
            if (sample.intervalMs > maxInterval) maxInterval = sample.intervalMs
            sumInterval += sample.intervalMs
            sumJitter += abs(sample.intervalMs - expectedIntervalMs)
            intervalCount++
        }
        // 还没来下一包的持续空窗也算进最大包间隔：手机停发后不必等下一包就能看出来。
        val last = lastPacketAt
        if (last != null && nowMillis > last) {
            val ongoingGap = nowMillis - last
            if (ongoingGap > maxInterval) maxInterval = ongoingGap
        }

        val avgInterval = if (intervalCount > 0) sumInterval / intervalCount else expectedIntervalMs
        val jitter = if (intervalCount > 0) sumJitter / intervalCount else 0.0
        val starvations = starvationTimes.size
        val attribution = attribute(starvations, pps, maxInterval)
        return Snapshot(
            windowMillis = windowMillis,
            coveredMillis = coveredMillis,
            packetCount = packetCount,
            packetsPerSecond = pps,
            maxIntervalMs = maxInterval,
            avgIntervalMs = avgInterval,
            intervalJitterMs = jitter,
            starvations = starvations,
            expectedIntervalMs = expectedIntervalMs,
            attribution = attribution,
        )
    }

    private fun attribute(starvations: Int, packetsPerSecond: Double, maxIntervalMs: Long): Attribution {
        if (starvations <= 0) return Attribution.NO_STARVATION
        val nominalRate = 1000.0 / expectedIntervalMs
        val minExpectedRate = minOf(MAX_SPARSE_PACKETS_PER_SECOND, nominalRate * MIN_EXPECTED_RATE_RATIO)
        return if (packetsPerSecond < minExpectedRate || maxIntervalMs > MAX_PACKET_INTERVAL_MS) {
            Attribution.UPSTREAM_OR_NETWORK
        } else {
            Attribution.CAR_SIDE
        }
    }

    private fun prune(nowMillis: Long) {
        val cutoff = nowMillis - windowMillis
        while (packetTimes.isNotEmpty() && packetTimes.first() < cutoff) packetTimes.removeFirst()
        while (intervals.isNotEmpty() && intervals.first().atMillis < cutoff) intervals.removeFirst()
        while (starvationTimes.isNotEmpty() && starvationTimes.first() < cutoff) starvationTimes.removeFirst()
    }

    companion object {
        /** 默认期望包间隔：HiCar 常见 20ms 一包（约 50 包/秒）。 */
        const val DEFAULT_EXPECTED_INTERVAL_MS = 20.0

        /** 名义包率乘以这个比例作为最低期望包率（默认 20ms 时算得 25，再由上限 20 封顶为 20 包/秒）。 */
        const val MIN_EXPECTED_RATE_RATIO = 0.5

        /** 最低期望包率上限（包/秒）：包率低于它就判上游发包稀疏，不被「默认 20ms」硬套到所有编码。 */
        const val MAX_SPARSE_PACKETS_PER_SECOND = 20.0

        /** 最大包间隔阈值（毫秒）：超过它说明链路或发送端出现了明显断档。 */
        const val MAX_PACKET_INTERVAL_MS = 300L

        private const val MIN_EXPECTED_INTERVAL_MS = 1.0
        private const val MAX_EXPECTED_INTERVAL_MS = 2_000.0

        /** AAC-LC 每帧固定解出的采样数（与 platform 的 AacConfig.SAMPLES_PER_FRAME 一致，避免纯 JVM 测试依赖 Android 类）。 */
        private const val AAC_SAMPLES_PER_FRAME = 1024

        /**
         * 按编码和包参数估算相邻两包的理论间隔（毫秒）：
         * - PCM：包内字节数 ÷（采样率 × 每帧字节数）× 1000；
         * - AAC：每帧 1024 个采样 ÷ 采样率 × 1000（如 48kHz 约 21.3ms，16kHz 为 64ms）；
         * - 参数非法（采样率非正、包长非正或算出的间隔离谱）时回退默认 [DEFAULT_EXPECTED_INTERVAL_MS]。
         */
        fun expectedIntervalMillis(
            isAac: Boolean,
            sampleRate: Int,
            bitsPerSample: Int,
            channels: Int,
            lengthBytes: Int,
        ): Double {
            if (sampleRate <= 0) return DEFAULT_EXPECTED_INTERVAL_MS
            val estimate = if (isAac) {
                AAC_SAMPLES_PER_FRAME * 1000.0 / sampleRate
            } else {
                val bits = if (bitsPerSample > 0) bitsPerSample else 16
                val bytesPerFrame = (bits / 8).coerceAtLeast(1) * channels.coerceAtLeast(1)
                if (lengthBytes <= 0) return DEFAULT_EXPECTED_INTERVAL_MS
                lengthBytes * 1000.0 / (sampleRate.toLong() * bytesPerFrame)
            }
            return if (estimate.isFinite() && estimate in MIN_EXPECTED_INTERVAL_MS..MAX_EXPECTED_INTERVAL_MS) {
                estimate
            } else {
                DEFAULT_EXPECTED_INTERVAL_MS
            }
        }
    }
}
