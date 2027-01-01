package io.github.gcbond.openhc.platform.wifi

import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Deferred
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Release
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.Request
import io.github.gcbond.openhc.platform.wifi.HotspotEffect.WakeAt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 热点已不在运行时的 lastOff 保护、sysfs 候选裁剪与系统属性补充键的 JVM 单元测试。 */
class LocalHotspotCloseAndChannelExtraTest {

    private val gap = HotspotRequestMachine.MIN_GAP_MILLIS
    private val answer = HotspotRequestMachine.ANSWER_TIMEOUT_MILLIS

    @Test
    fun hotspotAlreadyOffBeforeCloseDoesNotWriteLastOffOrCooldown() {
        // 明确关着（11/1）、正在关（10）、失败（14）：即便 isWifiApEnabled 误回 true 也判定不在运行，不去关。
        for (offState in listOf(11, 1, 10, 14, 4)) {
            assertFalse(LocalHotspotRules.isHotspotRunningForClose(offState, true), "state=$offState 不应视为在运行")
        }
        // 明确开着（13/3）视为在运行。
        assertTrue(LocalHotspotRules.isHotspotRunningForClose(13, null))
        assertTrue(LocalHotspotRules.isHotspotRunningForClose(3, false))
        // 过渡态（12）或状态未知时看 isWifiApEnabled；两者都读不到按机器内已持有热点处理。
        assertFalse(LocalHotspotRules.isHotspotRunningForClose(12, false))
        assertTrue(LocalHotspotRules.isHotspotRunningForClose(12, true))
        assertTrue(LocalHotspotRules.isHotspotRunningForClose(null, null))
        assertFalse(LocalHotspotRules.isHotspotRunningForClose(null, false))

        // 串联状态机：Release 发出后执行层发现热点已被别人关掉 -> closedByApp=false -> 不写 lastOff、下次申请不等 3.5 秒。
        val m = HotspotRequestMachine()
        m.start(1, 0)
        m.onStarted(500)
        assertEquals(listOf<HotspotEffect>(Release), m.stop(1, 10_000))
        val stillRunning = LocalHotspotRules.isHotspotRunningForClose(11, false)
        assertFalse(stillRunning)
        m.onReleaseResult(10_000, closedByApp = stillRunning)
        assertNull(m.lastOffAtMillis)
        assertEquals(listOf(Request, WakeAt(11_000 + answer)), m.start(2, 11_000))

        // 反过来：本应用真实关掉（系统状态确认在跑且关闭成功）才写 lastOff 并触发冷却。
        val real = HotspotRequestMachine()
        real.start(1, 0)
        real.onStarted(500)
        assertEquals(listOf<HotspotEffect>(Release), real.stop(1, 10_000))
        val running = LocalHotspotRules.isHotspotRunningForClose(13, true)
        assertTrue(running)
        real.onReleaseResult(10_000, closedByApp = running)
        assertEquals(10_000L, real.lastOffAtMillis)
        assertEquals(listOf<HotspotEffect>(Deferred(2, gap - 1_000), WakeAt(10_000 + gap)), real.start(2, 11_000))
    }

    @Test
    fun driverChannelCandidatesAreLimitedToThreeSmallNodes() {
        val paths = LocalHotspotRules.driverChannelPaths("swlan0")
        assertTrue(paths.size in 1..3, "候选节点数不能超过 3 个：$paths")
        assertEquals("/sys/class/net/swlan0/channel", paths.first())
        assertEquals(paths.size, paths.toSet().size)
        assertTrue(LocalHotspotRules.driverChannelPaths(null).size in 1..3)
        assertTrue(LocalHotspotRules.driverChannelPaths("swlan0").all { !it.contains("..") })
        assertTrue(LocalHotspotRules.driverChannelPaths("../bad").size in 1..3)
    }

    @Test
    fun additionalPropertyKeysParseTwoPointFourChannelsToFrequency() {
        assertTrue(LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS.contains("persist.wifi.ap.channel"))
        assertTrue(LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS.contains("persist.sys.wifi.channel"))
        assertEquals(
            2462 to HotspotFrequencySource.SYSTEM_PROPERTY,
            LocalHotspotRules.frequencyFromProperty("persist.wifi.ap.channel", "11")!!
                .let { it.frequencyMhz to it.source },
        )
        assertEquals(2412, LocalHotspotRules.frequencyFromProperty("persist.sys.wifi.channel", "1")!!.frequencyMhz)
        // 0（自动）与非法值一律返回 null，不换算频率。
        assertNull(LocalHotspotRules.frequencyFromProperty("persist.wifi.ap.channel", "0"))
        assertNull(LocalHotspotRules.frequencyFromProperty("persist.sys.wifi.channel", "auto"))
    }
}
