package io.github.gcbond.openhc.core.session

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 验证有线音频软恢复用的静默断链不触发会话协议收尾（不发 RTSP TEARDOWN），普通 close 仍按协议收尾。 */
class SocketRunnerAbandonTest {

    private class CountingSession : SessionLogic {
        val stopCalled = AtomicBoolean(false)
        override val nextTickAtMillis: Long? = null
        override val isEnded: Boolean get() = false
        override fun start(nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onListening(id: Int, port: Int, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onConnected(id: Int, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onClosed(id: Int, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onIoError(id: Int, message: String, nowMillis: Long) = emptyList<SessionOutput>()
        override fun onTick(nowMillis: Long) = emptyList<SessionOutput>()
        override fun stop(nowMillis: Long): List<SessionOutput> {
            stopCalled.set(true)
            return listOf(SessionEvent.Ended(EndReason.LocalStop))
        }
    }

    @Test
    fun abandonAndCloseSkipsSessionStopAndTerminatesPromptly() {
        val session = CountingSession()
        val runner = SocketRunner(session, {}, SocketRunner.Options(threadName = "abandon-skip-stop"))
        runner.start()

        runner.abandonAndClose()

        assertTrue(runner.isTerminated, "静默断链后协议线程必须已退出")
        assertFalse(session.stopCalled.get(), "静默断链绝不能调用 session.stop（避免发出 RTSP TEARDOWN 让手机退出 USB 网卡态）")
    }

    @Test
    fun normalCloseStillRunsSessionStop() {
        val session = CountingSession()
        val runner = SocketRunner(session, {}, SocketRunner.Options(threadName = "abandon-normal-close"))
        runner.start()

        runner.close()

        assertTrue(runner.isTerminated)
        assertTrue(session.stopCalled.get(), "普通 close 仍须调用 session.stop 让会话正常收尾")
    }
}
