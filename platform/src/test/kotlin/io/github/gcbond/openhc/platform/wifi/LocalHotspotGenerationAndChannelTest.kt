package io.github.gcbond.openhc.platform.wifi

import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Deferred
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Release
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Request
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Started
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.WakeAt
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ISS-03 代次保护 / lastOff 只真实关闭后写入，ISS-06 信道只读探测解析的 JVM 单元测试。 */
class LocalHotspotGenerationAndChannelTest {

    private val answer = HotspotRequestMachine.ANSWER_TIMEOUT_MILLIS
    private val gap = HotspotRequestMachine.MIN_GAP_MILLIS

    // ---------------------------------------------------------------- ISS-03：代次保护

    @Test
    fun closeGateAdvancesMonotonicallyAndDropsStaleCloseTasks() {
        val gate = HotspotCloseGate()
        assertEquals(0L, gate.current())
        val genA = gate.nextGeneration()
        assertEquals(1L, genA)
        assertTrue(gate.canClose(genA, hasActiveOwner = false))
        assertNull(gate.skipReason(genA, hasActiveOwner = false))

        // 新会话接管（keepWarm 或 create）：代次前进，旧代次的延迟关热点立即过期。
        val genB = gate.nextGeneration()
        assertEquals(2L, genB)
        assertFalse(gate.canClose(genA, hasActiveOwner = false))
        val reason = gate.skipReason(genA, hasActiveOwner = false)
        assertNotNull(reason)
        assertTrue(reason.contains("忽略过期会话的热点关闭任务"), reason)

        // 同代次但已有连接在用热点，同样不许关。
        assertFalse(gate.canClose(genB, hasActiveOwner = true))
        assertNotNull(gate.skipReason(genB, hasActiveOwner = true))
        assertTrue(gate.canClose(genB, hasActiveOwner = false))
    }

    @Test
    fun closeGateGenerationsAreThreadSafeAndUnique() {
        val gate = HotspotCloseGate()
        val values = Collections.synchronizedList(ArrayList<Long>())
        val threads = (1..8).map {
            Thread {
                repeat(200) { values.add(gate.nextGeneration()) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1_600, values.size)
        assertEquals(1_600, values.toSet().size)
        assertEquals(1_600L, gate.current())
        assertFalse(gate.canClose(1L, hasActiveOwner = false))
    }

    @Test
    fun staleDrainAfterNewSessionCreateRelinquishesOwnerWithoutReleasingHotspot() {
        // 复刻 LocalHotspotOwner：会话 A 没开 keepWarm（或 held 已被关掉），Run.stop 排了 200ms drain 尚未执行；
        // 新会话 B 先 create（代次 +1），A 的 drain 到点时执行：绝不能 Release 热点，也不写 lastOff，B 直接接手。
        val gate = HotspotCloseGate()
        val m = HotspotRequestMachine()
        val genA = gate.nextGeneration() // A 的 Run 句柄代次

        assertEquals(listOf(Request, WakeAt(answer)), m.start(1, 0))
        assertEquals(listOf<HotspotEffect>(Started(1)), m.onStarted(500))

        // A 调用 stop()，drain 延迟任务还没跑；此刻 B create 产生新句柄。
        val genB = gate.nextGeneration()
        assertTrue(genB > genA)

        // 时间推进过 A 的 drain 延迟点：按 LocalHotspotOwner.finish 的规则执行。
        val allowClose = LocalHotspotRules.isCloseGenerationCurrent(genA, gate.current())
        assertFalse(allowClose)
        val drainEffects = m.stop(1, 1_000, allowClose = allowClose)
        assertEquals(emptyList(), drainEffects, "过期 drain 绝不能发出 Release")
        assertNull(m.owner, "旧主人名额要让出来，避免新会话被判 BUSY")
        assertEquals(HotspotRequestMachine.Phase.ACTIVE, m.phase, "热点保持开着")
        assertNull(m.lastOffAtMillis, "没关热点就不写 lastOff")

        // B 随后 start：直接接手已开好的热点，不走申请、不等 3.5 秒间隔。
        assertEquals(listOf<HotspotEffect>(Started(2)), m.start(2, 1_050))
        assertEquals(2, m.owner)
        assertNull(m.lastOffAtMillis)
    }

    @Test
    fun sessionACoolDownSkippedAfterSessionBTakesOverPerVerificationScenario() {
        // 问题清单 ISS-03 验证标准原文场景：会话 A 停止触发延迟关热点（未执行）→ 会话 B 立即启动 →
        // 时间推进过 A 的关热点延迟点，断言 B 的热点不被关闭、不触发 3.5s 冷却延迟。
        val gate = HotspotCloseGate()
        val m = HotspotRequestMachine()
        val effects = ArrayList<HotspotEffect>()

        fun drive(step: () -> List<HotspotEffect>) {
            val out = step()
            effects += out
        }

        // 无线开着先预热热点（keepWarm → hold，代次 genWarm）。
        val genWarm = gate.nextGeneration()
        drive { m.hold(0) }
        drive { m.onStarted(800) }
        assertEquals(HotspotRequestMachine.Phase.ACTIVE, m.phase)

        // 会话 A 接手并在 t=5000 结束：连接结束不关（held=true），coolDown 绑定了当时的代次 genWarm，排了延迟任务未执行。
        drive { m.start(10, 1_000) }
        drive { m.stop(10, 5_000) }
        val coolDownBoundGeneration = gate.current()
        assertEquals(genWarm, coolDownBoundGeneration)

        // 会话 B 在 A 的延迟关热点执行前就启动：先 keepWarm（推进代次），认证后 create（再推进代次）并 start。
        gate.nextGeneration() // B 的 keepWarm
        drive { m.hold(5_100) }
        gate.nextGeneration() // B 的 create
        drive { m.start(20, 5_200) }
        assertEquals(20, m.owner)

        // 推进过 A 的 coolDown 延迟执行点：coolDown 检查代次 → 跳过（不调用 machine.unhold）。
        val skipAtCooldownDeadline = gate.skipReason(
            coolDownBoundGeneration,
            hasActiveOwner = m.owner != null,
        )
        assertNotNull(skipAtCooldownDeadline)
        assertTrue(skipAtCooldownDeadline.contains("忽略过期会话的热点关闭任务"), skipAtCooldownDeadline)

        assertEquals(HotspotRequestMachine.Phase.ACTIVE, m.phase)
        assertEquals(20, m.owner)
        assertTrue(effects.none { it is Release }, "新会话 B 启动全程不能对热点发出 Release：$effects")
        assertTrue(effects.none { it is Deferred }, "新会话 B 全程不能触发 3.5 秒冷却延迟：$effects")
        assertNull(m.lastOffAtMillis)
        assertTrue(m.hold(5_300).isEmpty(), "已经留着的预热不需要重开")
    }

    @Test
    fun oldOwnerInDrainHandsOverDirectlyToNewRunWithoutReleaseOrGap() {
        val m = HotspotRequestMachine()
        m.start(1, 0)
        m.onStarted(500)
        // 旧连接已 stop 但在 drain 中（owner 还是 1）：新连接直接 takeOver。
        assertEquals(listOf<HotspotEffect>(Started(2)), m.takeOver(2, previousOwner = 1, now = 600))
        assertEquals(2, m.owner)
        // 旧连接的迟到 stop 不再有任何效果。
        assertEquals(emptyList(), m.stop(1, 700))
        assertEquals(2, m.owner)
        assertEquals(HotspotRequestMachine.Phase.ACTIVE, m.phase)
        assertNull(m.lastOffAtMillis)
        // 非当前主人不能 takeOver。
        assertNull(m.takeOver(3, previousOwner = 1, now = 750))
    }

    // ---------------------------------------------------------------- ISS-03：车主预开热点与 lastOff

    @Test
    fun lastOffOnlyWrittenWhenAppOwnedApActuallyClosed() {
        assertNull(LocalHotspotRules.nextLastOffAt(null, 1_000, ownedByApp = true, closedByApp = false))
        assertNull(LocalHotspotRules.nextLastOffAt(null, 1_000, ownedByApp = false, closedByApp = true))
        assertNull(LocalHotspotRules.nextLastOffAt(null, 1_000, ownedByApp = false, closedByApp = false))
        assertEquals(1_000L, LocalHotspotRules.nextLastOffAt(null, 1_000, ownedByApp = true, closedByApp = true))
        assertEquals(1_000L, LocalHotspotRules.nextLastOffAt(1_000L, 2_000, ownedByApp = true, closedByApp = false))
        assertEquals(1_000L, LocalHotspotRules.nextLastOffAt(1_000L, 2_000, ownedByApp = false, closedByApp = false))
    }

    @Test
    fun borrowedOwnerHotspotReleaseSkipsCloseAndNeverTriggersCooldown() {
        // HKE84R 复现：先判「热点是车主自己开的，不关」，随后绝不能再报「刚关掉热点 3.5 秒内」。
        val m = HotspotRequestMachine()
        m.hold(0)
        m.onStarted(500)
        // 会话接手再结束，因未 unhold 时不关；之后无线停了 unhold 触发 Release 动作。
        m.start(1, 1_000)
        m.stop(1, 2_000)
        assertEquals(listOf<HotspotEffect>(Release), m.unhold(2_500))
        // 执行层发现是车主预开的热点（ownedByApp=false）：不调 setWifiApEnabled(false)，回执 closedByApp=false。
        m.onReleaseResult(2_500, closedByApp = false)

        assertNull(m.lastOffAtMillis)
        // 1.1 秒后新会话立即预热：直接申请（不进入 GAP、没有 Deferred）。
        assertEquals(listOf(Request, WakeAt(3_600 + answer)), m.hold(3_600))
        assertEquals(HotspotRequestMachine.Phase.REQUESTED, m.phase)
    }

    @Test
    fun borrowedHotspotUnholdWhileOwnerActiveAndLaterStopNeverCoolsNextSession() {
        val m = HotspotRequestMachine()
        m.hold(0)
        m.onStarted(500)
        m.start(1, 1_000)
        // 无线停时连接还在用热点：unhold 只撤掉 held，不立即关。
        assertEquals(emptyList(), m.unhold(2_000))
        // 连接结束时触发 Release，但执行层因 borrowedHotspot=true 跳过反射关热点。
        assertEquals(listOf<HotspotEffect>(Release), m.stop(1, 3_000))
        m.onReleaseResult(3_000, closedByApp = false)
        assertNull(m.lastOffAtMillis)
        // 新会话马上 start：无 3.5 秒冷却。
        assertEquals(listOf(Request, WakeAt(3_100 + answer)), m.start(2, 3_100))
        assertEquals(HotspotRequestMachine.Phase.REQUESTED, m.phase)
    }

    @Test
    fun genuineAppCloseStillEnforcesMinGapAfterConfirmation() {
        val m = HotspotRequestMachine()
        m.start(1, 0)
        m.onStarted(500)
        assertEquals(listOf<HotspotEffect>(Release), m.stop(1, 10_000))
        m.onReleaseResult(10_000, closedByApp = true)
        // 真实关掉了本应用热点：下次 1 秒内申请仍按 3.5 秒间隔保护系统。
        assertEquals(listOf(Deferred(2, gap - 1_000), WakeAt(10_000 + gap)), m.start(2, 11_000))
        assertEquals(HotspotRequestMachine.Phase.GAP, m.phase)
        assertEquals(10_000L, m.lastOffAtMillis)
    }

    // ---------------------------------------------------------------- ISS-06：信道/频率换算与解析

    @Test
    fun standardChannelToFrequencyMapping() {
        assertEquals(2412 to WifiBand.GHZ_2, LocalHotspotRules.channelFrequency(1))
        assertEquals(2437 to WifiBand.GHZ_2, LocalHotspotRules.channelFrequency(6))
        assertEquals(2462 to WifiBand.GHZ_2, LocalHotspotRules.channelFrequency(11))
        assertEquals(2472 to WifiBand.GHZ_2, LocalHotspotRules.channelFrequency(13))
        assertEquals(2484 to WifiBand.GHZ_2, LocalHotspotRules.channelFrequency(14))
        assertEquals(5180 to WifiBand.GHZ_5, LocalHotspotRules.channelFrequency(36))
        assertEquals(5500 to WifiBand.GHZ_5, LocalHotspotRules.channelFrequency(100))
        assertEquals(5745 to WifiBand.GHZ_5, LocalHotspotRules.channelFrequency(149))
        assertEquals(5825 to WifiBand.GHZ_5, LocalHotspotRules.channelFrequency(165))

        for (bad in listOf(-1, 0, 15, 16, 22, 31, 178, 200, 2437)) {
            assertNull(LocalHotspotRules.channelFrequency(bad), "信道 $bad 应视为非法")
        }
        assertEquals(WifiBand.GHZ_2, LocalHotspotRules.bandOfChannel(11))
        assertEquals(WifiBand.GHZ_5, LocalHotspotRules.bandOfChannel(149))
        assertNull(LocalHotspotRules.bandOfChannel(0))
    }

    @Test
    fun configFieldsFrequencyExtraction() {
        // apChannel + apBand 正常组合。
        assertEquals(
            2462,
            LocalHotspotRules.frequencyFromConfigFields(0, 11, null, null)!!.frequencyMhz,
        )
        assertEquals(
            HotspotFrequencySource.CONFIGURED,
            LocalHotspotRules.frequencyFromConfigFields(1, 149, null, null)!!.source,
        )
        // apBand 缺失或 -1（任选）时按信道号自身判频段（API 19 常见：apChannel 有值但 apBand 没有）。
        assertEquals(5745, LocalHotspotRules.frequencyFromConfigFields(null, 149, null, null)!!.frequencyMhz)
        assertEquals(2412, LocalHotspotRules.frequencyFromConfigFields(-1, 1, null, null)!!.frequencyMhz)
        assertEquals(2484, LocalHotspotRules.frequencyFromConfigFields(null, 14, null, null)!!.frequencyMhz)

        // apChannel=0 表示系统自动挑：继续看 apFrequency、channel 字段，而不是直接报信道 6。
        val byFreq = LocalHotspotRules.frequencyFromConfigFields(0, 0, 5180, null)!!
        assertEquals(5180, byFreq.frequencyMhz)
        assertEquals(HotspotFrequencySource.CONFIGURED, byFreq.source)

        val byChannel = LocalHotspotRules.frequencyFromConfigFields(0, 0, 0, 13)!!
        assertEquals(2472, byChannel.frequencyMhz)

        // 字段冲突或全部非法：返回 null，交给属性/sysfs/推测兜底，绝不硬填 6。
        assertNull(LocalHotspotRules.frequencyFromConfigFields(0, 22, 0, 0))
        assertNull(LocalHotspotRules.frequencyFromConfigFields(0, 149, 0, 0), "2.4G 频段配 5G 信道属于冲突，不信信道")
        assertNull(LocalHotspotRules.frequencyFromConfigFields(null, null, 1234, null))
        assertNull(LocalHotspotRules.frequencyFromConfigFields(null, null, null, null))
        assertNull(LocalHotspotRules.frequencyFromConfigFields(0, 0, 5955, 0), "6GHz 频率不属于本协议支持的频段")
    }

    @Test
    fun systemPropertyChannelAndFrequencyParsing() {
        val ch6 = LocalHotspotRules.frequencyFromProperty("persist.sys.ap_channel", "6")!!
        assertEquals(2437, ch6.frequencyMhz)
        assertEquals(HotspotFrequencySource.SYSTEM_PROPERTY, ch6.source)
        assertTrue(ch6.source.verified)
        assertTrue(ch6.detail.contains("persist.sys.ap_channel"))

        assertEquals(2462, LocalHotspotRules.frequencyFromProperty("wifi.ap.channel", " 11 ")!!.frequencyMhz)
        assertEquals(2412, LocalHotspotRules.frequencyFromProperty("persist.sys.hotspot.channel", "channel=1")!!.frequencyMhz)
        assertEquals(5745, LocalHotspotRules.frequencyFromProperty("persist.sys.ap_channel", "149")!!.frequencyMhz)
        assertEquals(5180, LocalHotspotRules.frequencyFromProperty("wifi.ap.frequency", "5180")!!.frequencyMhz)
        assertEquals(2484, LocalHotspotRules.frequencyFromProperty("persist.sys.ap_channel", "14")!!.frequencyMhz)

        for (bad in listOf<String?>("", "  ", null, "auto", "AUTO", "0", "-1", "22", "999", "1234", "2400", "99999", "channel is 6", "6abc", "baud115200")) {
            assertNull(LocalHotspotRules.frequencyFromProperty("persist.sys.ap_channel", bad), "属性值 [$bad] 应被忽略")
        }
    }

    @Test
    fun sysfsAndIwTextParsing() {
        assertEquals(6, LocalHotspotRules.parseChannelFromSysfs("channel 6\n"))
        assertEquals(11, LocalHotspotRules.parseChannelFromSysfs("Channel: 11 (2462 MHz)"))
        assertEquals(149, LocalHotspotRules.parseChannelFromSysfs("channel=149"))
        assertEquals(6, LocalHotspotRules.parseChannelFromSysfs("6"))
        assertNull(LocalHotspotRules.parseChannelFromSysfs("channel 0"))
        assertNull(LocalHotspotRules.parseChannelFromSysfs("channel 999"))
        assertNull(LocalHotspotRules.parseChannelFromSysfs(null))
        assertNull(LocalHotspotRules.parseChannelFromSysfs("auto"))

        val fromIw = LocalHotspotRules.frequencyFromDriverText(
            "/sys/class/net/wlan0/channel",
            "Interface wlan0\n\ttype AP\n\tchannel 11 (2462 MHz), width: 20 MHz, center1: 2462 MHz\n",
        )!!
        assertEquals(2462, fromIw.frequencyMhz)
        assertEquals(HotspotFrequencySource.DRIVER_NODE, fromIw.source)
        assertTrue(fromIw.source.verified)

        val lowChannel = LocalHotspotRules.frequencyFromDriverText("/sys/class/net/ap0/device/channel", "channel 36")!!
        assertEquals(5180, lowChannel.frequencyMhz)
        assertTrue(lowChannel.detail.contains("信道 36"))

        val freqOnly = LocalHotspotRules.frequencyFromDriverText("/sys/class/net/wlan0/channel", "freq: 5745\n")!!
        assertEquals(5745, freqOnly.frequencyMhz)

        assertEquals(2437, LocalHotspotRules.frequencyFromDriverText("/sys/x", "6\n")!!.frequencyMhz)
        assertEquals(5745, LocalHotspotRules.frequencyFromDriverText("/sys/x", "5745\n")!!.frequencyMhz)
        assertEquals(5180, LocalHotspotRules.parseFrequencyFromText("channel 36 (5180 MHz)"))
        assertNull(LocalHotspotRules.parseFrequencyFromText("1234 MHz"))

        for (bad in listOf<String?>("", "   ", null, "auto", "channel 0", "channel abc", "0")) {
            assertNull(LocalHotspotRules.frequencyFromDriverText("/sys/x", bad), "sysfs 文本 [$bad] 应被忽略")
        }
    }

    @Test
    fun driverPathsAndTimeoutHint() {
        val paths = LocalHotspotRules.driverChannelPaths("ap0")
        assertTrue(paths.first().startsWith("/sys/class/net/ap0/"), paths.first())
        assertEquals(paths.size, paths.toSet().size, "路径候选不应重复")
        assertTrue(LocalHotspotRules.driverChannelPaths(null).isNotEmpty())
        // 非法网卡名（带路径分隔符）不拼进路径。
        assertTrue(LocalHotspotRules.driverChannelPaths("wl../../etc").none { it.contains("..") })

        assertEquals(
            "若热点信道为推测值或手机连着外部 WLAN，请确认手机是否弹出『是否切换 WLAN』确认框并点允许",
            LocalHotspotRules.JOIN_WIFI_TIMEOUT_HINT,
        )
        assertTrue(LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS.contains("persist.sys.ap_channel"))
        assertTrue(LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS.contains("wifi.ap.channel"))
        assertTrue(LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS.contains("persist.sys.hotspot.channel"))
    }
}
