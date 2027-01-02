package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.auth.HiCarAuthAction
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.nearby.NearbySession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 扫码配对阶段软重置回二维码监听的单测（Issue #5 第 1、2 项建议）：
 * - NotTrusted、认证完成前手机关闭控制通道、认证完成前控制通道读写异常 → 重开控制监听回 PairingReady；
 * - 主动回连、认证已成功、非 NotTrusted 失败保持原结束行为；
 * - 60 秒滑动窗口最多软重置 6 次，超限回退 finish，窗口过期后恢复允许。
 */
class WirelessSoftResetTest {

    private class Driver {
        val layers = FakeWirelessLayers()
        val config = WirelessSynthetic.config()
        val session = WirelessReceiverSession(config, AccessUnitSink { }, layers)
        var now = 1_000L

        /** 每个蓝牙通道当前最新的 ListenRfcomm（软重置会替换它）。 */
        val rfcomm = HashMap<WirelessChannel, WirelessAction.ListenRfcomm>()
        val rfcommConnects = HashMap<WirelessChannel, WirelessAction.ConnectRfcomm>()
        val networkStarts = ArrayList<WirelessAction.StartWifiNetwork>()
        val outputs = ArrayList<WirelessOutput>()

        fun record(list: List<WirelessOutput>): List<WirelessOutput> {
            for (o in list) {
                outputs += o
                when (o) {
                    is WirelessAction.ListenRfcomm -> rfcomm[o.channel] = o
                    is WirelessAction.ConnectRfcomm -> rfcommConnects[o.channel] = o
                    is WirelessAction.StartWifiNetwork -> networkStarts += o
                    else -> Unit
                }
            }
            return list
        }

        fun start() = record(session.start(now))

        fun startReconnect() = record(session.startReconnect(WirelessSynthetic.PHONE_BLUETOOTH, "Phone", now))

        fun listening(channel: WirelessChannel = WirelessChannel.BLUETOOTH_CONTROL, port: Int = 0) =
            record(session.onListening(rfcomm.getValue(channel).id, port, now))

        fun accepted(channel: WirelessChannel) =
            record(session.onAccepted(rfcomm.getValue(channel).acceptId, WirelessSynthetic.PHONE_BLUETOOTH, now))

        fun connected(channel: WirelessChannel) = record(session.onConnected(rfcommConnects.getValue(channel).id, now))

        fun btData(channel: WirelessChannel, text: String): List<WirelessOutput> {
            val bytes = text.bytes()
            return record(session.onData(rfcomm.getValue(channel).acceptId, bytes, 0, bytes.size, now))
        }

        fun reconnectData(channel: WirelessChannel, text: String): List<WirelessOutput> {
            val bytes = text.bytes()
            return record(session.onData(rfcommConnects.getValue(channel).id, bytes, 0, bytes.size, now))
        }

        fun controlClosed() = record(session.onClosed(rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL).acceptId, now))

        fun controlError() = record(session.onIoError(rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL).acceptId, "测试连接异常", now))

        fun failAuth(failure: AuthFailure = AuthFailure.NotTrusted, id: Int = rfcomm.getValue(WirelessChannel.BLUETOOTH_AUTH).acceptId) =
            feedFail(id, failure)

        fun feedFail(id: Int, failure: AuthFailure): List<WirelessOutput> {
            val bytes = "fail".bytes()
            val oldFeed = layers.auth.onFeed
            layers.auth.onFeed = { text -> if (text == "fail") listOf(HiCarAuthAction.Failed(failure)) else oldFeed(text) }
            try {
                return record(session.onData(id, bytes, 0, bytes.size, now))
            } finally {
                layers.auth.onFeed = oldFeed
            }
        }

        fun toAuthChannelOpen() {
            start()
            listening()
            accepted(WirelessChannel.BLUETOOTH_CONTROL)
            btData(WirelessChannel.BLUETOOTH_CONTROL, "hello")
            listening(WirelessChannel.BLUETOOTH_AUTH, 5)
        }

        fun toAuthConnected() {
            toAuthChannelOpen()
            accepted(WirelessChannel.BLUETOOTH_AUTH)
        }

        fun toAuthenticated() {
            toAuthConnected()
            btData(WirelessChannel.BLUETOOTH_AUTH, "hello")
            btData(WirelessChannel.BLUETOOTH_AUTH, "done")
        }

        fun lastControlListen() = rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL)
        fun hasEndedEvent() = outputs.any { it is WirelessEvent.Ended }
    }

    @Test
    fun notTrustedAutoReconnectSoftResetsBackToQrListening() {
        val d = Driver()
        d.start()
        d.listening()
        val firstListen = d.lastControlListen()
        val firstListenerId = firstListen.id
        val firstAcceptId = firstListen.acceptId

        d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        // 手机走免密回连：开认证子通道并连上后发 NotTrusted。
        d.btData(WirelessChannel.BLUETOOTH_CONTROL, "hello")
        d.listening(WirelessChannel.BLUETOOTH_AUTH, 5)
        d.accepted(WirelessChannel.BLUETOOTH_AUTH)
        val batch = d.failAuth(AuthFailure.NotTrusted)

        assertFalse(d.session.isEnded, "NotTrusted 不应结束扫码会话")
        assertFalse(batch.any { it is WirelessEvent.Ended })
        assertTrue(d.networkStarts.isEmpty(), "未认证成功不应开热点")

        // 所有关闭动作排在新的 ListenRfcomm 之前（平台串行执行保证旧 socket 先关）。
        val lastCloseIndex = batch.indexOfLast { it is WirelessAction.RfcommClose }
        val newListenIndex = batch.indexOfLast { it is WirelessAction.ListenRfcomm }
        assertTrue(lastCloseIndex in 0 until newListenIndex, "RfcommClose 必须全部排在 ListenRfcomm 之前")
        val newListen = batch[newListenIndex] as WirelessAction.ListenRfcomm
        assertEquals(WirelessChannel.BLUETOOTH_CONTROL, newListen.channel)
        assertEquals(NearbySession.BLUETOOTH_SERVICE_UUID, newListen.uuid)
        assertFalse(newListen.needChannelNumber)
        assertNotEquals(firstListenerId, newListen.id)
        assertNotEquals(firstAcceptId, newListen.acceptId)

        // 旧监听/旧连接的迟到回调一律被忽略。
        assertTrue(d.session.onListening(firstListenerId, 0, d.now).isEmpty())
        assertTrue(d.session.onClosed(firstAcceptId, d.now).isEmpty())
        assertTrue(d.session.onIoError(firstAcceptId, "旧 socket 迟到错误", d.now).isEmpty())
        assertFalse(d.session.isEnded)

        // 新监听开好：重设配对窗口并重发同一个 PIN 的二维码。
        d.now += 500
        d.listening(WirelessChannel.BLUETOOTH_CONTROL)
        val ready = d.outputs.filterIsInstance<WirelessEvent.PairingReady>().last()
        assertEquals(WirelessSynthetic.PIN, ready.pinCode)
        assertEquals(d.config.qrCode(WirelessSynthetic.PIN), ready.qrCode)
        assertEquals(d.now + d.config.timeouts.pairingReadyMillis, d.session.nextTickAtMillis, "软重置后配对窗口重新计时")

        // 软重置后手机重新扫码连接：仍能走完整 PIN 认证并打开热点。
        d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        d.btData(WirelessChannel.BLUETOOTH_CONTROL, "hello")
        d.listening(WirelessChannel.BLUETOOTH_AUTH, 7)
        d.accepted(WirelessChannel.BLUETOOTH_AUTH)
        val authOut = d.btData(WirelessChannel.BLUETOOTH_AUTH, "done")
        assertTrue(authOut.filterIsInstance<WirelessOutput.Common>().any { it.output is SessionEvent.Authenticated })
        assertEquals(1, d.networkStarts.size, "软重置后再次认证成功正常开热点")
        assertFalse(d.session.isEnded)
    }

    @Test
    fun controlClosedByPhoneBeforeAuthSoftResetsBackToQrListening() {
        // 场景 A：控制通道连上后未开始认证，手机短暂关掉 fe35。
        val a = Driver()
        a.start()
        a.listening()
        val oldListen = a.lastControlListen()
        a.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        a.controlClosed()

        assertFalse(a.session.isEnded)
        assertFalse(a.hasEndedEvent())
        assertTrue(a.networkStarts.isEmpty())
        val closes = a.outputs.filterIsInstance<WirelessAction.RfcommClose>()
        assertTrue(closes.any { it.id == oldListen.acceptId } && closes.any { it.id == oldListen.id })
        val newListen = a.outputs.filterIsInstance<WirelessAction.ListenRfcomm>().last()
        assertTrue(a.outputs.indexOf(newListen) > a.outputs.indexOfLast { it is WirelessAction.RfcommClose })

        // 旧端点迟到数据与重复关闭全部忽略。
        assertTrue(a.session.onData(oldListen.acceptId, byteArrayOf(1, 2, 3), 0, 3, a.now).isEmpty())
        a.listening()
        assertEquals(WirelessSynthetic.PIN, a.outputs.filterIsInstance<WirelessEvent.PairingReady>().last().pinCode)
        a.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        assertFalse(a.session.isEnded)

        // 场景 B：已开认证子通道监听但手机还没连上认证通道就关掉控制通道（连接确认页切换时实测常见）。
        val b = Driver()
        b.toAuthChannelOpen()
        val ctrlOld = b.rfcomm.getValue(WirelessChannel.BLUETOOTH_CONTROL)
        val authOld = b.rfcomm.getValue(WirelessChannel.BLUETOOTH_AUTH)
        b.controlClosed()
        assertFalse(b.session.isEnded)
        assertFalse(b.hasEndedEvent())
        assertTrue(b.outputs.filterIsInstance<WirelessAction.RfcommClose>().map { it.id }.containsAll(listOf(ctrlOld.id, ctrlOld.acceptId, authOld.id, authOld.acceptId)))
        // 旧认证监听迟到的 onListening 不再触发发通道号等副作用。
        assertTrue(b.session.onListening(authOld.id, 9, b.now).isEmpty())
        b.listening()
        assertEquals(WirelessSynthetic.PIN, b.outputs.filterIsInstance<WirelessEvent.PairingReady>().last().pinCode)
    }

    @Test
    fun controlIoErrorBeforeAuthSoftResetsBackToQrListening() {
        val d = Driver()
        d.start()
        d.listening()
        d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        d.controlError()

        assertFalse(d.session.isEnded)
        assertFalse(d.hasEndedEvent())
        assertTrue(d.networkStarts.isEmpty())
        assertNotEquals(0, d.lastControlListen().id)
        d.listening()
        assertTrue(d.outputs.filterIsInstance<WirelessEvent.PairingReady>().isNotEmpty())
        d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        d.btData(WirelessChannel.BLUETOOTH_CONTROL, "hello")
        assertFalse(d.session.isEnded)
    }

    @Test
    fun protectedStatesKeepOriginalFinishBehavior() {
        // 非 NotTrusted 的认证失败仍直接结束。
        val authFailed = Driver()
        authFailed.toAuthConnected()
        authFailed.failAuth(AuthFailure.ConnectionClosed(false))
        assertTrue(authFailed.session.isEnded)
        assertIs<WirelessEndReason.AuthFailed>(assertIs<WirelessEvent.Ended>(authFailed.outputs.last()).reason)

        // 车机主动回连遇到 NotTrusted 不软重置（无二维码可退），按原逻辑结束。
        val reconnect = Driver()
        reconnect.startReconnect()
        reconnect.connected(WirelessChannel.BLUETOOTH_CONTROL)
        reconnect.reconnectData(WirelessChannel.BLUETOOTH_CONTROL, "hs")
        reconnect.reconnectData(WirelessChannel.BLUETOOTH_CONTROL, "cmd4-ok")
        reconnect.connected(WirelessChannel.BLUETOOTH_AUTH)
        val reconnectOut = reconnect.failAuth(AuthFailure.NotTrusted, id = reconnect.rfcommConnects.getValue(WirelessChannel.BLUETOOTH_AUTH).id)
        assertTrue(reconnect.session.isEnded)
        assertTrue(reconnectOut.any { it is WirelessEvent.Ended })
        assertTrue(reconnect.outputs.filterIsInstance<WirelessAction.ListenRfcomm>().isEmpty())

        // 主动回连控制连接未认证前关闭仍结束，不走软重置。
        val reconnectClosed = Driver()
        reconnectClosed.startReconnect()
        reconnectClosed.connected(WirelessChannel.BLUETOOTH_CONTROL)
        reconnectClosed.reconnectData(WirelessChannel.BLUETOOTH_CONTROL, "hs")
        reconnectClosed.record(reconnectClosed.session.onClosed(reconnectClosed.rfcommConnects.getValue(WirelessChannel.BLUETOOTH_CONTROL).id, reconnectClosed.now))
        assertTrue(reconnectClosed.session.isEnded)
        assertTrue(reconnectClosed.outputs.filterIsInstance<WirelessAction.ListenRfcomm>().isEmpty())

        // 认证成功后开热点前控制通道 IO 异常仍结束。
        val afterAuth = Driver()
        afterAuth.toAuthenticated()
        afterAuth.controlError()
        assertTrue(afterAuth.session.isEnded)
        assertTrue(afterAuth.hasEndedEvent())
    }

    @Test
    fun softResetIsRateLimitedWithinWindowAndWindowExpiryAllowsAgain() {
        val d = Driver()
        d.start()
        d.listening()

        // 窗口内前 6 次软重置全部允许，会话不结束、每次都发新监听。
        repeat(WirelessReceiverSession.SOFT_RESET_MAX_PER_WINDOW) { index ->
            val beforeListenId = d.lastControlListen().id
            d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
            d.controlClosed()
            assertFalse(d.session.isEnded, "第 ${index + 1} 次软重置不应结束")
            assertNotEquals(beforeListenId, d.lastControlListen().id)
            d.listening()
        }

        // 第 7 次发生在同一窗口内：回退 finish 结束会话并给出原失败原因，不再重开监听。
        val listenCountBeforeOverflow = d.outputs.count { it is WirelessAction.ListenRfcomm }
        d.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        d.controlClosed()
        assertTrue(d.session.isEnded)
        assertTrue(d.hasEndedEvent())
        assertEquals(listenCountBeforeOverflow, d.outputs.count { it is WirelessAction.ListenRfcomm }, "限频回退时不应再开新监听")
        val reason = assertIs<WirelessEndReason.Failed>(d.outputs.filterIsInstance<WirelessEvent.Ended>().last().reason)
        assertEquals("WiFi 数据通道接上之前手机关闭了蓝牙控制通道", reason.detail)

        // 另一个会话中把时间推进到窗口之外：旧记录过期，软重置恢复可用。
        val fresh = Driver()
        fresh.start()
        fresh.listening()
        repeat(WirelessReceiverSession.SOFT_RESET_MAX_PER_WINDOW) {
            fresh.accepted(WirelessChannel.BLUETOOTH_CONTROL)
            fresh.controlClosed()
            fresh.listening()
        }
        fresh.now += WirelessReceiverSession.SOFT_RESET_WINDOW_MILLIS + 1_000L
        val idBefore = fresh.lastControlListen().id
        fresh.accepted(WirelessChannel.BLUETOOTH_CONTROL)
        fresh.controlClosed()
        assertFalse(fresh.session.isEnded, "窗口过期后软重置计数应清零")
        assertNotEquals(idBefore, fresh.lastControlListen().id)
    }
}
