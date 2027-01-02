package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 防回归保护（0.1.5 事故）：即便 DMSDP 加密已就绪，触摸也必须走 UIBC（[io.github.gcbond.openhc.core.hisight.HiSightInput.Touch]
 * 原样交给 hisight 层），绝不往 DMSDP type=4 发 MotionEvent Parcel——手机端会静默丢弃导致全屏触摸失效且本地不报错。
 */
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

    @Test
    fun touchAlwaysUsesUibcEvenWhenDmsdpEncryptedAndDeviceDataThrows() {
        val d = Harness().apply { toPlaying() }
        // 最坏情况：DMSDP 显示已加密且可用，同时只要碰到 sendDeviceData 就炸——触摸也不许去碰它。
        d.layers.dmsdp.isEncryptedFlag = true
        d.layers.dmsdp.onSendDeviceData = { error("触摸严禁走 DMSDP type=4 注入") }

        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0)
        d.sendTouch(HiSightInput.Touch.Action.UP, 0)

        assertTrue(d.layers.dmsdp.deviceDataSent.isEmpty(), "任何触摸都不允许产生 DMSDP type=4 设备数据报文")
        assertEquals(
            listOf(HiSightInput.Touch.Action.DOWN, HiSightInput.Touch.Action.MOVE, HiSightInput.Touch.Action.UP),
            d.layers.hisight.inputsSent.map { (it as HiSightInput.Touch).action },
        )
    }

    @Test
    fun multiTouchSnapshotsAreDeliveredToUibcUnchanged() {
        val d = Harness().apply { toPlaying() }
        d.layers.dmsdp.isEncryptedFlag = true

        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        d.sendTouch(HiSightInput.Touch.Action.MOVE, 0, 1, 2)
        d.sendTouch(HiSightInput.Touch.Action.UP, 2)

        val touches = d.layers.hisight.inputsSent.map { it as HiSightInput.Touch }
        assertEquals(3, touches.size)
        assertEquals(listOf(0), touches[0].points.map { it.id })
        assertEquals(listOf(0, 1, 2), touches[1].points.map { it.id })
        assertEquals(listOf(2), touches[2].points.map { it.id })
        assertTrue(d.layers.dmsdp.deviceDataSent.isEmpty())
    }

    @Test
    fun touchIsIgnoredAfterSessionEndsWhileKeysRemainClean() {
        val d = Harness().apply { toPlaying() }
        d.sendTouch(HiSightInput.Touch.Action.DOWN, 0)
        val beforeStop = d.layers.hisight.inputsSent.size

        d.session.stop(d.now)

        val out = d.sendTouch(HiSightInput.Touch.Action.MOVE, 0)
        assertTrue(out.isEmpty())
        assertEquals(beforeStop, d.layers.hisight.inputsSent.size, "会话结束后不得再向手机发触摸")
    }

}
