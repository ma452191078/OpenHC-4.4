package io.github.gcbond.openhc.diagnostics

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyEventFilterTest {
    @Test
    fun keepsHandshakeMetadataAndTeardownLines() {
        val filter = KeyEventFilter()
        val keep = listOf(
            "01-01 12:00:00.000 I/OpenHC-Wireless(123): [1] 第 1 次无线连接（用户开始）",
            "01-01 12:00:01.000 I/OpenHC-Wireless(123): [1] PairingReady(channel=2)",
            "01-01 12:00:05.000 I/OpenHC-Wireless(123): [1] 请求 HiCar 元数据能力（module=1 type=514，第 1 次）",
            "01-01 12:00:06.000 I/OpenHC-Wireless(123): [1] MetadataCapability(module=1, {\"ResponseAAData\":{\"NAVIGATION\":true}})",
            "01-01 12:00:08.000 I/OpenHC-Wireless(123): [1] 手机通告元数据端口 37243，车机发起 TCP 连接",
            "01-01 12:00:09.000 I/OpenHC-Wireless(123): [1] MetadataChannelState(connected=true, port=37243)",
            "01-01 12:00:10.000 I/OpenHC-Wireless(123): [1] MediaMetadata(module=1, {\"MediaData\":{\"Name\":\"歌名\"}})",
            "01-01 12:00:20.000 I/OpenHC-Wireless(123): UnhandledDeviceData(module=1, type=518) isUserDisconnect=0",
            "01-01 12:00:21.000 I/OpenHC-Wireless(123): [1] 投屏结束（PEER_TEARDOWN）",
            "01-01 12:00:22.000 I/OpenHC-Boot(123): 忽略运行中重发的开机广播，无线状态=PROJECTING",
        )
        keep.forEachIndexed { index, line ->
            assertTrue(filter.accept(line, 100_000L + index * 10L), "应保留：$line")
        }
    }

    @Test
    fun dropsHighVolumePeriodicAndElapsedTimeLines() {
        val filter = KeyEventFilter()
        val drop = listOf(
            "01-01 12:00:00.000 I/OpenHC-Audio(123): 收到 RTP 统计",
            "01-01 12:00:00.000 I/OpenHC-Video(123): 周期统计 已解码 100 帧",
            "01-01 12:00:00.000 I/OpenHC-Wireless(123): [1] MediaMetadata(module=1, {\"ElapsedTime\":12})",
            "01-01 12:00:00.000 I/OpenHC-Wireless(123): 元数据 socket 读到 1024 字节",
            "01-01 12:00:00.000 I/OpenHC-Display(123): 画布区域 1280x720",
            "01-01 12:00:00.000 I/dalvikvm-heap(123): Grow heap",
            "01-01 12:00:00.000 I/OpenHC-Wireless(123): HardwareManagementReplied(cmdId=1)",
            "01-01 12:00:00.000 I/OpenHC-Wireless(123): UnhandledDeviceData(module=1, type=544, 电量)",
        )
        drop.forEach { line ->
            assertFalse(filter.accept(line, 100_000L), "不应保留：$line")
        }
    }

    @Test
    fun rateLimitsNavigationProgressToOncePerThreeSeconds() {
        val filter = KeyEventFilter()
        assertTrue(filter.accept("I/OpenHC-HiCarMedia(1): 仪表盘导航已更新：arrow=109", 10_000L))
        assertFalse(filter.accept("I/OpenHC-HiCarMedia(1): 仪表盘导航已更新：arrow=109", 11_000L))
        assertFalse(filter.accept("I/OpenHC-Wireless(1): NavigationMetadata(module=1, ...)", 12_999L))
        assertTrue(filter.accept("I/OpenHC-Wireless(1): NavigationMetadata(module=1, ...)", 13_000L))
    }
}
