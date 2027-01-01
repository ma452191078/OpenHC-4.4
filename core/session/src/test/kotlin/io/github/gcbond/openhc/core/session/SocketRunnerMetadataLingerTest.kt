package io.github.gcbond.openhc.core.session

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 验证元数据 TCP 连接关闭时带 SO_LINGER(1,0) 立即 RST（避免手机侧残留旧句柄），普通连接仍为正常 FIN。 */
class SocketRunnerMetadataLingerTest {

    private class CloseOnConnectSession(
        private val channel: SessionChannel,
        private val serverPort: Int,
    ) : SessionLogic {
        private val ended = AtomicBoolean(false)
        override val nextTickAtMillis: Long? = null
        override val isEnded: Boolean get() = ended.get()

        override fun start(nowMillis: Long): List<SessionOutput> =
            listOf(SessionAction.Connect(1, channel, "127.0.0.1", serverPort))

        override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> =
            if (id == 1) listOf(SessionAction.Close(1)) else emptyList()

        override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()

        override fun stop(nowMillis: Long): List<SessionOutput> {
            ended.set(true)
            return listOf(SessionEvent.Ended(EndReason.LocalStop))
        }
    }

    private fun firstByteSeenByServer(channel: SessionChannel): Any? {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        server.soTimeout = 5_000
        val runner = SocketRunner(CloseOnConnectSession(channel, server.localPort), {}, SocketRunner.Options(threadName = "meta-linger-${channel.name}"))
        var accepted: java.net.Socket? = null
        try {
            runner.start()
            val socket = server.accept()
            accepted = socket
            socket.soTimeout = 5_000
            return try {
                socket.getInputStream().read()
            } catch (e: Throwable) {
                e
            }
        } finally {
            runner.close()
            assertTrue(runner.isTerminated, "执行器线程应正常退出")
            try {
                accepted?.close()
            } catch (_: Exception) {
            }
            server.close()
        }
    }

    @Test
    fun metadataCloseSendsRstImmediatelyInsteadOfFin() {
        val observed = firstByteSeenByServer(SessionChannel.METADATA)
        assertIs<SocketException>(observed, "SO_LINGER(1,0) 关闭应让对端读到 RST（SocketException），实际：$observed")
    }

    @Test
    fun nonMetadataCloseStillClosesCleanly() {
        val observed = firstByteSeenByServer(SessionChannel.CONTROL)
        assertEquals(-1, observed, "普通控制通道按正常 FIN 关闭读到 EOF，实际：$observed")
    }
}
