package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.dmsdp.DmsdpChannel
import io.github.gcbond.openhc.core.dmsdp.DmsdpEvent
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 主动回连 RFCOMM 候选串行切换与旧候选隔离（ISS-10），以及 WiFi 阶段透传新会话事件。 */
class WirelessCandidateIsolationTest {

    private class Driver {
        val layers = FakeWirelessLayers()
        val session = WirelessReceiverSession(WirelessSynthetic.config(), AccessUnitSink { }, layers)
        var now = 1_000L
        val rfcomm = HashMap<WirelessChannel, WirelessAction.ListenRfcomm>()
        val rfcommConnects = HashMap<WirelessChannel, WirelessAction.ConnectRfcomm>()
        val listens = HashMap<SessionChannel, SessionAction.Listen>()
        var network: WirelessAction.StartWifiNetwork? = null
        val all = ArrayList<WirelessOutput>()

        fun record(list: List<WirelessOutput>): List<WirelessOutput> {
            for (o in list) {
                all += o
                when (o) {
                    is WirelessAction.ListenRfcomm -> rfcomm[o.channel] = o
                    is WirelessAction.ConnectRfcomm -> rfcommConnects[o.channel] = o
                    is WirelessAction.StartWifiNetwork -> network = o
                    is WirelessOutput.Common -> when (val c = o.output) {
                        is SessionAction.Listen -> listens[c.channel] = c
                        else -> Unit
                    }
                    else -> Unit
                }
            }
            return list
        }

        fun startReconnect() = record(session.startReconnect(WirelessSynthetic.PHONE_BLUETOOTH, "Phone", now))
        fun controlConnectId() = rfcommConnects.getValue(WirelessChannel.BLUETOOTH_CONTROL).id

        fun btData(channel: WirelessChannel, text: String): List<WirelessOutput> {
            val bytes = "xx$text".bytes()
            val id = rfcommConnects[channel]?.id ?: rfcomm.getValue(channel).acceptId
            return record(session.onData(id, bytes, 2, bytes.size - 2, now))
        }

        fun wifiData(channel: SessionChannel, text: String): List<WirelessOutput> {
            val bytes = text.bytes()
            val id = listens[channel]?.acceptId ?: error("监听尚未记录: $channel")
            return record(session.onData(id, bytes, 0, bytes.size, now))
        }

        fun toWifiDmsdpControlReady() {
            record(session.start(now))
            record(session.onListening(rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL).id, 0, now))
            record(session.onAccepted(rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL).acceptId, WirelessSynthetic.PHONE_BLUETOOTH, now))
            btData(WirelessChannel.BLUETOOTH_CONTROL, "hello")
            record(session.onListening(rfcomm.getValue(WirelessChannel.BLUETOOTH_AUTH).id, 5, now))
            record(session.onAccepted(rfcomm.getValue(WirelessChannel.BLUETOOTH_AUTH).acceptId, WirelessSynthetic.PHONE_BLUETOOTH, now))
            btData(WirelessChannel.BLUETOOTH_AUTH, "hello")
            btData(WirelessChannel.BLUETOOTH_AUTH, "done")
            record(session.onWifiNetworkReady(network!!.id, WirelessSynthetic.hotspot(5745), now))
            btData(WirelessChannel.BLUETOOTH_CONTROL, "nego")
            btData(WirelessChannel.BLUETOOTH_CONTROL, "confirm")
            record(session.onListening(listens.getValue(SessionChannel.CONTROL).id, 40100, now))
            btData(WirelessChannel.BLUETOOTH_CONTROL, "mac")
            record(session.onAccepted(listens.getValue(SessionChannel.CONTROL).acceptId, WirelessSynthetic.PHONE_WIFI_IP, now))
            wifiData(SessionChannel.CONTROL, "dmsdp?")
            record(session.onListening(listens.getValue(SessionChannel.DMSDP_SESSION).id, 40200, now))
            record(session.onAccepted(listens.getValue(SessionChannel.DMSDP_SESSION).acceptId, WirelessSynthetic.PHONE_WIFI_IP, now))
            wifiData(SessionChannel.DMSDP_SESSION, "nego")
            record(session.onListening(listens.getValue(SessionChannel.DMSDP_CONTROL).id, 40201, now))
            record(session.onAccepted(listens.getValue(SessionChannel.DMSDP_CONTROL).acceptId, WirelessSynthetic.PHONE_WIFI_IP, now))
        }
    }

    private fun List<WirelessOutput>.diagnostics(): List<SessionEvent.Diagnostic> =
        mapNotNull { (it as? WirelessOutput.Common)?.output as? SessionEvent.Diagnostic }

    @Test
    fun candidateOrderPrioritizesSixThenSevenAndPassesNoSdpFallback() {
        assertContentEquals(
            intArrayOf(6, 7, 8, 9, 10, 11, 12, 5, 13, 14),
            WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS,
        )
        val d = Driver()
        val first = d.startReconnect()
        val connect1 = first.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(WirelessChannel.BLUETOOTH_CONTROL, connect1.channel)
        assertEquals(6, connect1.rfcommChannel)
        assertFalse(connect1.sdpFallback, "控制候选直连禁止内部退回 SDP")

        // 候选 1 在连接阶段就失败：输出先关旧连接，再拨候选 2（通道 7），不并发两路。
        val switched = d.record(d.session.onIoError(connect1.id, "连接失败", d.now))
        val closeIdx = switched.indexOfFirst { it is WirelessAction.RfcommClose && it.id == connect1.id }
        val connect2Idx = switched.indexOfFirst { it is WirelessAction.ConnectRfcomm }
        assertTrue(closeIdx in 0 until connect2Idx, "先发出旧候选关闭再发新候选拨号")
        val connect2 = switched.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(7, connect2.rfcommChannel)
        assertFalse(connect2.sdpFallback)
        assertNotEquals(connect1.id, connect2.id)
    }

    @Test
    fun lateCallbacksFromOldCandidateNeverEnterNewCandidateParser() {
        val d = Driver()
        d.startReconnect()
        val id1 = d.controlConnectId()
        d.record(d.session.onConnected(id1, d.now))
        d.record(d.session.onTick(d.now + WirelessReceiverSession.RECONNECT_CHANNEL_HANDSHAKE_MILLIS)) // 握手窗口内没成功，切到候选 2（通道 7）
        val id2 = d.controlConnectId()
        assertNotEquals(id1, id2)
        assertEquals(7, d.rfcommConnects.getValue(WirelessChannel.BLUETOOTH_CONTROL).rfcommChannel)

        val callsBefore = d.layers.calls.size
        assertTrue(d.session.onData(id1, byteArrayOf(0x01, 0x02, 0x7F, 0x7F), 0, 4, d.now).isEmpty())
        assertTrue(d.session.onData(id1, "hs".bytes(), 0, 2, d.now).isEmpty())
        assertTrue(d.session.onConnected(id1, d.now).isEmpty())
        assertTrue(d.session.onClosed(id1, d.now).isEmpty())
        assertTrue(d.session.onIoError(id1, "旧 socket 迟到错误", d.now).isEmpty())
        assertTrue(d.layers.calls.drop(callsBefore).none { it.startsWith("bt.feed") }, "旧候选迟到字节绝不进入新解析层")
        assertFalse(d.session.isEnded)

        // 候选 2 正常握手完成，不受候选 1 干扰。
        d.now += 3_000L
        d.record(d.session.onConnected(id2, d.now))
        val hsOut = d.btData(WirelessChannel.BLUETOOTH_CONTROL, "hs")
        assertTrue(hsOut.filterIsInstance<WirelessEvent.BluetoothHandshakeCompleted>().isNotEmpty(), hsOut.toString())
        assertTrue(d.all.diagnostics().none { "InputDiscarded" in it.message })
    }

    @Test
    fun leftoverOutputsFromOldLayerTickAreNotWrittenToNewCandidate() {
        val d = Driver()
        d.startReconnect()
        val id1 = d.controlConnectId()
        d.record(d.session.onConnected(id1, d.now))
        d.layers.bluetooth.onTickHandler = {
            listOf(
                BluetoothOutput.HandshakeTimedOut,
                BluetoothOutput.Send("stale-from-old-layer".bytes()),
            )
        }
        val out = d.record(d.session.onTick(d.now + 3_000L))
        assertTrue(out.any { it is WirelessAction.RfcommClose && it.id == id1 })
        assertTrue(out.any { it is WirelessAction.ConnectRfcomm })
        assertTrue(out.none { it is WirelessAction.RfcommWrite && String(it.bytes, Charsets.UTF_8) == "stale-from-old-layer" })
        assertFalse(d.session.isEnded)
    }

    @Test
    fun inputDiscardedDiagnosticCarriesCurrentCandidateChannel() {
        val d = Driver()
        d.startReconnect()
        val id1 = d.controlConnectId()
        d.record(d.session.onConnected(id1, d.now))
        d.layers.bluetooth.onFeed = { text ->
            if (text == "bad") listOf(BluetoothOutput.Note("InputDiscarded(EA 解析失败)")) else emptyList()
        }

        val diag1 = d.btData(WirelessChannel.BLUETOOTH_CONTROL, "bad").diagnostics()
        assertTrue(diag1.any { "InputDiscarded" in it.message && "当前候选 RFCOMM 通道 6" in it.message }, diag1.toString())

        d.record(d.session.onTick(d.now + WirelessReceiverSession.RECONNECT_CHANNEL_HANDSHAKE_MILLIS))
        val id2 = d.controlConnectId()
        d.record(d.session.onConnected(id2, d.now))
        val diag2 = d.btData(WirelessChannel.BLUETOOTH_CONTROL, "bad").diagnostics()
        assertTrue(diag2.any { "InputDiscarded" in it.message && "当前候选 RFCOMM 通道 7" in it.message }, diag2.toString())
    }

    @Test
    fun silentTimeoutReportsUnresponsiveOnlyAfterSocketConnectedAndRespectsShortWindow() {
        val unresponsive = ArrayList<Int>()
        val connected = ArrayList<Int>()
        val session = WirelessReceiverSession(
            WirelessSynthetic.config(), AccessUnitSink { }, FakeWirelessLayers(),
            onReconnectChannelConnected = { connected += it },
            onReconnectChannelUnresponsive = { unresponsive += it },
        )
        val startOut = session.startReconnect(WirelessSynthetic.PHONE_BLUETOOTH, "Phone", 1_000L)
        val c1 = startOut.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(6, c1.rfcommChannel)

        // 纯连接失败（socket 没连上）只换候选，不算「占端口假通道」，不上报。
        val afterC1Fail = session.onIoError(c1.id, "连接失败", 1_100L)
        val c2 = afterC1Fail.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(7, c2.rfcommChannel)
        assertTrue(unresponsive.isEmpty(), "没连上 socket 的通道不上报假通道")

        // 连上 socket 后 1.2 秒内没握手完成：1.19s 还不切，满 1.2s 切到通道 8 并上报通道 7。
        session.onConnected(c2.id, 1_200L)
        val early = session.onTick(1_200L + WirelessReceiverSession.RECONNECT_CHANNEL_HANDSHAKE_MILLIS - 1)
        assertTrue(early.none { it is WirelessAction.ConnectRfcomm }, "未满 1.2 秒不提前切")
        assertTrue(unresponsive.isEmpty())

        val switched = session.onTick(1_200L + WirelessReceiverSession.RECONNECT_CHANNEL_HANDSHAKE_MILLIS)
        assertEquals(8, switched.filterIsInstance<WirelessAction.ConnectRfcomm>().single().rfcommChannel)
        assertEquals(listOf(7), unresponsive)

        // 切到通道 8 后还没连上 socket 就超时：属于连接阶段超时，不重复也不误报假通道。
        session.onTick(10_000L)
        assertEquals(listOf(7), unresponsive)
    }

    @Test
    fun consecutivePreHandshakeDiscardsSwitchAndReportOnceButPostHandshakeNeverSwitches() {
        val unresponsive = ArrayList<Int>()
        val layers = FakeWirelessLayers()
        layers.bluetooth.onFeed = { text ->
            when (text) {
                "bad" -> listOf(BluetoothOutput.Note("InputDiscarded(合成错帧)"))
                "hs" -> listOf(BluetoothOutput.HandshakeCompleted(true))
                else -> emptyList()
            }
        }
        val session = WirelessReceiverSession(
            WirelessSynthetic.config(), AccessUnitSink { }, layers,
            onReconnectChannelUnresponsive = { unresponsive += it },
        )
        val c1 = session.startReconnect(WirelessSynthetic.PHONE_BLUETOOTH, "Phone", 1_000L)
            .filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        session.onConnected(c1.id, 1_010L)

        // 第 1 次错帧只记诊断不换候选；第 2 次连续错帧立即切下一候选并上报 6。
        val once = session.onData(c1.id, "bad".toByteArray(), 0, 3, 1_020L)
        assertTrue(once.none { it is WirelessAction.ConnectRfcomm }, "单次错帧不误切")
        val twice = session.onData(c1.id, "bad".toByteArray(), 0, 3, 1_030L)
        assertEquals(7, twice.filterIsInstance<WirelessAction.ConnectRfcomm>().single().rfcommChannel)
        assertEquals(listOf(6), unresponsive)

        // 连上候选 2 后正常握手完成：之后再来多少 InputDiscarded 都只记诊断，绝不切走。
        val c2 = twice.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        session.onConnected(c2.id, 1_040L)
        val hs = session.onData(c2.id, "hs".toByteArray(), 0, 2, 1_050L)
        assertTrue(hs.any { it is WirelessEvent.BluetoothHandshakeCompleted })
        repeat(4) {
            val after = session.onData(c2.id, "bad".toByteArray(), 0, 3, 1_060L + it)
            assertTrue(after.none { o -> o is WirelessAction.ConnectRfcomm }, "握手完成后绝不因 InputDiscarded 切通道")
        }
        assertFalse(session.isEnded)
        assertEquals(listOf(6), unresponsive)
    }

    @Test
    fun wifiStageForwardsPeerDisconnectAndMetadataChannelEvents() {
        val d = Driver()
        d.toWifiDmsdpControlReady()
        d.layers.wifi.dmsdp.onFeed = { channel, text ->
            if (channel == DmsdpChannel.CONTROL && text == "metaEvents") {
                listOf(
                    DmsdpEvent.MetadataPortAnnounced(42095),
                    DmsdpEvent.MetadataChannelState(true, 42095, "ok"),
                    DmsdpEvent.UnhandledDeviceData(1L, 518, """{"isUserDisconnect":0}""".bytes()),
                )
            } else {
                emptyList()
            }
        }
        val events = d.wifiData(SessionChannel.DMSDP_CONTROL, "metaEvents")
            .mapNotNull { (it as? WirelessOutput.Common)?.output as? SessionEvent }
        assertEquals(42095, events.filterIsInstance<SessionEvent.MetadataPortAnnounced>().single().port)
        assertTrue(events.filterIsInstance<SessionEvent.MetadataChannelState>().single().connected)
        assertEquals(false, events.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
    }
}
