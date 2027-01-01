package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.dmsdp.DmsdpAction
import io.github.gcbond.openhc.core.dmsdp.DmsdpChannel
import io.github.gcbond.openhc.core.dmsdp.DmsdpEvent
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 会话编排层：518 isUserDisconnect 解析与转发、元数据端口/通道状态事件与关闭清理（ISS-07 / ISS-08）。 */
class SessionMetadataAndMarkerIntegrationTest {

    private class Driver {
        val layers = FakeLayers()
        val session = ReceiverSession(Synthetic.config(), AccessUnitSink { }, layers)
        var now = 1_000L
        private val listens = HashMap<SessionChannel, SessionAction.Listen>()

        init {
            layers.nearby.onFeed = { text ->
                when (text) {
                    "auth?" -> listOf(NearbyOutput.HandshakeCompleted(true), Synthetic.authRequest())
                    "dmsdp?" -> listOf(Synthetic.dmsdpRequest())
                    else -> emptyList()
                }
            }
        }

        fun record(list: List<SessionOutput>): List<SessionOutput> {
            for (o in list) {
                if (o is SessionAction.Listen) listens[o.channel] = o
            }
            return list
        }

        fun listening(channel: SessionChannel, port: Int) = record(session.onListening(listens.getValue(channel).id, port, now))
        fun accepted(channel: SessionChannel, remote: String = Synthetic.PHONE_IP) =
            record(session.onAccepted(listens.getValue(channel).acceptId, remote, now))

        fun data(channel: SessionChannel, text: String): List<SessionOutput> {
            val bytes = "xx$text".bytes()
            return record(session.onData(listens.getValue(channel).acceptId, bytes, 2, bytes.size - 2, now))
        }

        fun toDeviceReady() {
            record(session.start(now))
            listening(SessionChannel.CONTROL, Synthetic.PORT)
            accepted(SessionChannel.CONTROL)
            data(SessionChannel.CONTROL, "auth?")
            listening(SessionChannel.AUTH, 40001)
            accepted(SessionChannel.AUTH)
            data(SessionChannel.AUTH, "hello")
            data(SessionChannel.AUTH, "done")
            data(SessionChannel.CONTROL, "dmsdp?")
            listening(SessionChannel.DMSDP_SESSION, 40002)
            accepted(SessionChannel.DMSDP_SESSION)
            data(SessionChannel.DMSDP_SESSION, "nego")
            listening(SessionChannel.DMSDP_CONTROL, 40003)
            accepted(SessionChannel.DMSDP_CONTROL, Synthetic.PHONE_IP)
            data(SessionChannel.DMSDP_CONTROL, "crypto")
        }
    }

    @Test
    fun parses518DisconnectFlagLenientlyWithoutThrowing() {
        assertEquals(false, parsePeerDisconnectFlag("""{"isUserDisconnect":0}""".bytes()))
        assertEquals(true, parsePeerDisconnectFlag("""{"isUserDisconnect":1}""".bytes()))
        assertEquals(false, parsePeerDisconnectFlag("""{"isUserDisconnect":"0"}""".bytes()))
        assertEquals(true, parsePeerDisconnectFlag("""{"isUserDisconnect":"1"}""".bytes()))
        assertEquals(true, parsePeerDisconnectFlag("""{"isUserDisconnect":1}""".toByteArray() + byteArrayOf(0, 0)))

        assertNull(parsePeerDisconnectFlag("{}".bytes()))
        assertNull(parsePeerDisconnectFlag("""{"isUserDisconnect":2}""".bytes()))
        assertNull(parsePeerDisconnectFlag("""{"isUserDisconnect":"x"}""".bytes()))
        assertNull(parsePeerDisconnectFlag("not-json".bytes()))
        assertNull(parsePeerDisconnectFlag("[]".bytes()))
        assertNull(parsePeerDisconnectFlag(ByteArray(0)))
    }

    @Test
    fun forwards518AsPeerDisconnectMarkerAndDiagnosticLog() {
        val d = Driver()
        d.toDeviceReady()
        d.layers.dmsdp.onFeed = { channel, text ->
            if (channel == DmsdpChannel.CONTROL && text.startsWith("518:")) {
                listOf(DmsdpEvent.UnhandledDeviceData(1L, 518, text.removePrefix("518:").bytes()))
            } else {
                emptyList()
            }
        }

        val zero = d.data(SessionChannel.DMSDP_CONTROL, "518:" + """{"isUserDisconnect":0}""")
        assertEquals(false, zero.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
        assertTrue(zero.filterIsInstance<SessionEvent.Diagnostic>().any { "手机发来断开原因标记 isUserDisconnect=0" in it.message })

        val one = d.data(SessionChannel.DMSDP_CONTROL, "518:" + """{"isUserDisconnect":1}""")
        assertEquals(true, one.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
        assertTrue(one.filterIsInstance<SessionEvent.Diagnostic>().any { "手机发来断开原因标记 isUserDisconnect=1" in it.message })

        val unknown = d.data(SessionChannel.DMSDP_CONTROL, "518:" + "{}")
        assertNull(unknown.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
        assertFalse(d.session.isEnded)
    }

    @Test
    fun metadataPortChannelEventsAndCloseCleanUpEndpointReference() {
        val d = Driver()
        d.toDeviceReady()
        d.layers.dmsdp.onFeed = { _, text ->
            when (text) {
                "announce" -> listOf(
                    DmsdpEvent.MetadataPortAnnounced(42095),
                    DmsdpAction.Connect(DmsdpChannel.METADATA, 42095),
                )
                "closeMeta" -> listOf(DmsdpAction.Close(DmsdpChannel.METADATA))
                "up" -> listOf(DmsdpEvent.MetadataChannelState(true, 42095, "ok"))
                "down" -> listOf(DmsdpEvent.MetadataChannelState(false, 42095, "bye"))
                else -> emptyList()
            }
        }

        val announced = d.data(SessionChannel.DMSDP_CONTROL, "announce")
        assertEquals(42095, announced.filterIsInstance<SessionEvent.MetadataPortAnnounced>().single().port)
        val connect1 = announced.filterIsInstance<SessionAction.Connect>().single { it.channel == SessionChannel.METADATA }
        assertEquals(Synthetic.PHONE_IP, connect1.host)
        assertEquals(42095, connect1.port)

        val up = d.data(SessionChannel.DMSDP_CONTROL, "up")
        assertTrue(up.filterIsInstance<SessionEvent.MetadataChannelState>().single().connected)

        val close1 = d.data(SessionChannel.DMSDP_CONTROL, "closeMeta")
        assertTrue(close1.any { it is SessionAction.Close && it.id == connect1.id })
        assertTrue(d.session.onClosed(connect1.id, d.now).isEmpty(), "已关闭端点的迟到 EOF 不再触发元数据层回调")

        val closeAgain = d.data(SessionChannel.DMSDP_CONTROL, "closeMeta")
        assertTrue(closeAgain.none { it is SessionAction.Close }, "metadataConn 已清空，重复 Close 不再发")

        val announced2 = d.data(SessionChannel.DMSDP_CONTROL, "announce")
        val connect2 = announced2.filterIsInstance<SessionAction.Connect>().single { it.channel == SessionChannel.METADATA }
        assertTrue(connect2.id != connect1.id)
        assertTrue(d.session.onConnected(connect2.id, d.now).none { it is SessionEvent.Ended })

        val stopped = d.record(d.session.stop(d.now))
        assertEquals(1, stopped.count { it is SessionAction.Close && it.id == connect2.id }, "finish 关闭元数据连接且不重复关闭")
        assertTrue(stopped.last() is SessionEvent.Ended)
        assertEquals(EndReason.LocalStop, (stopped.last() as SessionEvent.Ended).reason)
    }
}
