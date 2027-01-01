package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 驱动真实 [ReceiverSession] 验证触摸通道路由：固定通道、DMSDP 回退、不回放 UIBC、断连清理。 */
class ReceiverSessionTouchTest {

    private inner class Harness {
        val layers = FakeLayers()
        val session = ReceiverSession(Synthetic.config(), AccessUnitSink { }, layers)
        var now = 1_000L
        private val listens = HashMap<SessionChannel, SessionAction.Listen>()
        private val connects = HashMap<SessionChannel, SessionAction.Connect>()
        private val ids = HashMap<Int, String>()

        init {
            layers.nearby.onFeed = { text ->
                when (text) {
                    "auth?" -> listOf(NearbyOutput.HandshakeCompleted(true), Synthetic.authRequest())
                    "dmsdp?" -> listOf(Synthetic.dmsdpRequest())
                    else -> emptyList()
                }
            }
        }

        private fun record(list: List<SessionOutput>): List<SessionOutput> {
            for (o in list) {
                when (o) {
                    is SessionAction.Listen -> {
                        listens[o.channel] = o
                        ids[o.id] = "${o.channel}.listener"
                        ids[o.acceptId] = o.channel.name
                    }
                    is SessionAction.Connect -> {
                        connects[o.channel] = o
                        ids[o.id] = o.channel.name
                    }
                    is SessionAction.OpenUdp -> ids[o.id] = o.channel.name
                    else -> Unit
                }
            }
            return list
        }

        private fun idOf(channel: SessionChannel) = listens[channel]?.acceptId ?: connects[channel]?.id ?: error("无通道 $channel")
        fun start() = record(session.start(now))
        fun listening(c: SessionChannel, port: Int) = record(session.onListening(listens.getValue(c).id, port, now))
        fun accepted(c: SessionChannel) = record(session.onAccepted(listens.getValue(c).acceptId, Synthetic.PHONE_IP, now))
        fun connected(c: SessionChannel) = record(session.onConnected(connects.getValue(c).id, now))
        fun data(c: SessionChannel, text: String) {
            val b = "xx$text".bytes()
            record(session.onData(idOf(c), b, 2, b.size - 2, now))
        }

        fun toPlaying() {
            start()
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
            accepted(SessionChannel.DMSDP_CONTROL)
            data(SessionChannel.DMSDP_CONTROL, "crypto")
            data(SessionChannel.DMSDP_CONTROL, "display")
            connected(SessionChannel.HISIGHT_CONTROL)
            data(SessionChannel.HISIGHT_CONTROL, "setup")
            connected(SessionChannel.VIDEO)
            connected(SessionChannel.REMOTE_CONTROL)
            data(SessionChannel.HISIGHT_CONTROL, "play-ok")
        }

        fun sendTouch(action: HiSightInput.Touch.Action, vararg ids: Int): List<SessionOutput> {
            val pts = ids.map { HiSightInput.Point(it, 100 + it * 10, 200 + it * 10) }
            return session.sendInput(HiSightInput.Touch(action, pts, 1280, 720))
        }
    }

    private fun ByteArray.parcelAction() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(20)

    @Test
    fun dmsdpGestureLocksChannelWhenEncryptionFlagDrops() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = true
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        val countAfterDown = d.layers.dmsdp.deviceDataSent.size
        assertTrue(countAfterDown >= 1)

        // 手势中途加密状态标识变化：仍按锁定的 DMSDP 通道走，不静默切到 UIBC。
        d.layers.dmsdp.isEncryptedFlag = false
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1)
        d.sendTouch(HiSightInput.Touch.Action.UP, 1)
        assertTrue(d.layers.dmsdp.deviceDataSent.size > countAfterDown, "MOVE 应继续发在 DMSDP 通道")
        assertTrue(d.layers.hisight.inputsSent.isEmpty(), "锁定 DMSDP 的手势不得混入 UIBC 事件")
    }

    @Test
    fun dmsdpDownFailureFallsBackToUibcWithCleanState() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = true
        d.layers.dmsdp.onSendDeviceData = { throw IllegalStateException("通道不可用") }

        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        assertEquals(1, d.layers.hisight.inputsSent.size)
        val first = d.layers.hisight.inputsSent.first() as HiSightInput.Touch
        assertEquals(HiSightInput.Touch.Action.DOWN, first.action)
        assertEquals(listOf(0), first.points.map { it.id })
        val dmsdpAttemptsAfterDown = d.layers.dmsdp.deviceDataSent.size

        // 回退后本组后续 MOVE/UP 全部留在 UIBC，不再尝试 DMSDP，也不重复发 DOWN。
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1)
        d.sendTouch(HiSightInput.Touch.Action.UP, 1)
        assertEquals(dmsdpAttemptsAfterDown, d.layers.dmsdp.deviceDataSent.size)
        assertEquals(listOf(HiSightInput.Touch.Action.DOWN, HiSightInput.Touch.Action.MOVE, HiSightInput.Touch.Action.UP),
            d.layers.hisight.inputsSent.map { (it as HiSightInput.Touch).action })
    }

    @Test
    fun dmsdpMidGestureFailureDoesNotReplayUibcAndNextGestureRecovers() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = true
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        assertTrue(d.layers.hisight.inputsSent.isEmpty())

        // 第 2 指按下/移动时 DMSDP 抛异常：不得把 MOVE 丢给从未收到 DOWN 的 UIBC，也不得抛异常给调用方。
        d.layers.dmsdp.onSendDeviceData = { throw IllegalStateException("mid broken") }
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1)
        d.sendTouch(HiSightInput.Touch.Action.UP, 1)
        assertTrue(d.layers.hisight.inputsSent.isEmpty(), "DMSDP 中途失败后不得向 UIBC 回放孤立 MOVE/UP")

        // 本组已彻底收尾：下一组手势在 DMSDP 不可用时干净走 UIBC DOWN。
        d.layers.dmsdp.isEncryptedFlag = false
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 5)
        val last = d.layers.hisight.inputsSent.last() as HiSightInput.Touch
        assertEquals(HiSightInput.Touch.Action.DOWN, last.action)
        assertEquals(listOf(5), last.points.map { it.id })
    }

    @Test
    fun sessionDisconnectTerminatesDmsdpTouchesAndStopsFurtherInput() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = true
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1)
        d.layers.dmsdp.deviceDataSent.clear()

        d.session.stop(d.now)
        assertTrue(d.layers.dmsdp.deviceDataSent.isNotEmpty(), "断连前应对 DMSDP 活动触点发出释放")
        assertEquals(MotionEventParcel.ACTION_UP, d.layers.dmsdp.deviceDataSent.last().parcelAction())
        val lastUpSize = ByteBuffer.wrap(d.layers.dmsdp.deviceDataSent.last()).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
        assertEquals(1, lastUpSize)

        val afterStop = d.session.sendInput(HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, listOf(HiSightInput.Point(0, 1, 2)), 100, 100))
        assertTrue(afterStop.isEmpty())
    }

    @Test
    fun uibcPathKeepsSnapshotSemanticsWhenDmsdpNotEncrypted() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = false
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1)
        d.sendTouch(HiSightInput.Touch.Action.UP, 1)

        assertTrue(d.layers.dmsdp.deviceDataSent.isEmpty())
        val touches = d.layers.hisight.inputsSent.map { it as HiSightInput.Touch }
        assertEquals(listOf(HiSightInput.Touch.Action.DOWN, HiSightInput.Touch.Action.MOVE, HiSightInput.Touch.Action.UP), touches.map { it.action })
        assertEquals(2, touches[1].points.size)
        assertEquals(1, touches[2].points.size, "UIBC 的 UP 按契约只带 1 个触点结束整组手势")
    }
}
