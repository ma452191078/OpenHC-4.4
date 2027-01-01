package io.github.gcbond.openhc.platform.bluetooth

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** RFCOMM 客户端候选直连、即时关闭和 SDP 兜底隔离的单测：全部用纯 Kotlin 假 socket，不实例化安卓蓝牙类。 */
class RfcommClientTest {

    private val controlUuid = UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB")
    private val authUuid = UUID.fromString("0000FE36-0000-1000-8000-00805F9B34FB")

    /** 假的底层 socket：connect 行为可定制；输入流在 close 前一直阻塞，close 后立即抛 IOException 唤醒读线程。 */
    private class FakeSocket(
        private val connectBody: FakeSocket.() -> Unit,
    ) : ClientSocket {
        @Volatile
        var closed = false

        val closeCalls = AtomicInteger(0)
        val writtenBytes = AtomicInteger(0)
        val closeLatch = CountDownLatch(1)
        val connectEntered = CountDownLatch(1)
        private val buffer = ByteArrayOutputStream()

        override fun connect() {
            connectEntered.countDown()
            connectBody()
        }

        override fun input(): InputStream = object : InputStream() {
            override fun read(): Int = throw IOException("不支持单字节读")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (!closed) Thread.sleep(10)
                throw IOException("合成：本机关闭 socket")
            }
        }

        override fun output(): OutputStream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("合成：写已关闭的 socket")
                synchronized(buffer) { buffer.write(b, off, len) }
                writtenBytes.addAndGet(len)
            }
        }

        override fun close() {
            closed = true
            closeCalls.incrementAndGet()
            closeLatch.countDown()
        }
    }

    private class FakeFactory(
        private val channelSocket: (Int) -> FakeSocket,
        private val sdpSocket: () -> FakeSocket = { FakeSocket { throw IOException("合成：SDP 不通") } },
    ) : RfcommSocketFactory {
        val attempts = Collections.synchronizedList(ArrayList<String>())
        val sockets = Collections.synchronizedList(ArrayList<FakeSocket>())

        override fun createByChannel(channel: Int): ClientSocket {
            attempts += "ch:$channel"
            return channelSocket(channel).also { sockets += it }
        }

        override fun createBySdp(uuid: UUID): ClientSocket {
            attempts += "sdp:$uuid"
            return sdpSocket().also { sockets += it }
        }
    }

    private class RecordingEvents : RfcommClient.Events {
        val connected = CountDownLatch(1)
        val connectFailed = CountDownLatch(1)
        val callbacks = Collections.synchronizedList(ArrayList<String>())

        override fun onConnected() {
            callbacks += "connected"
            connected.countDown()
        }

        override fun onConnectFailed(message: String) {
            callbacks += "connectFailed:$message"
            connectFailed.countDown()
        }

        override fun onData(data: ByteArray) {
            callbacks += "data:${data.size}"
        }

        override fun onClosed() {
            callbacks += "closed"
        }

        override fun onConnectionError(message: String) {
            callbacks += "connectionError:$message"
        }
    }

    @Test
    fun closeDuringBlockingConnectClosesSocketImmediatelyAndCancelsAllFurtherAttempts() {
        val blockingSocket = FakeSocket {
            closeLatch.await(5, TimeUnit.SECONDS)
            throw IOException("合成：connect 被本机关闭打断")
        }
        val factory = FakeFactory(channelSocket = { blockingSocket })
        val events = RecordingEvents()
        val client = RfcommClient(
            remoteAddress = "02:66:77:88:99:AA",
            uuid = controlUuid,
            events = events,
            socketFactory = factory,
            threadName = "test-rfcomm-block-connect",
            channel = 7,
            sdpFallback = true,
        )
        client.start()
        assertTrue(blockingSocket.connectEntered.await(3, TimeUnit.SECONDS), "连接线程已进入 connect")

        val startNs = System.nanoTime()
        client.close()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(closeMs < 800, "close 必须同步立即关 socket，实际耗时 ${closeMs}ms")
        assertTrue(blockingSocket.closed, "close 返回时底层 socket 已经关掉")

        // 给连接线程足够时间从 connect 失败返回，确认既不回调失败/成功，也不发起 SDP 或自扫候选。
        Thread.sleep(250)
        assertEquals(listOf("ch:7"), factory.attempts.toList())
        assertTrue(events.callbacks.isEmpty(), "本机关闭后不应有任何回调：${events.callbacks}")
        assertEquals(1L, events.connectFailed.count)
        assertEquals(1L, events.connected.count)
    }

    @Test
    fun closeAfterWritesSkipsFlushAndLingerDelayAndEmitsNoCloseCallbacks() {
        val socket = FakeSocket { }
        val factory = FakeFactory(channelSocket = { socket })
        val events = RecordingEvents()
        val client = RfcommClient(
            remoteAddress = "02:66:77:88:99:AA",
            uuid = authUuid,
            events = events,
            socketFactory = factory,
            threadName = "test-rfcomm-close-after-write",
            channel = 8,
        )
        client.start()
        assertTrue(events.connected.await(3, TimeUnit.SECONDS))
        client.write(byteArrayOf(1, 2, 3, 4, 5))
        val deadline = System.currentTimeMillis() + 2_000
        while (socket.writtenBytes.get() < 5 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(5, socket.writtenBytes.get())

        val startNs = System.nanoTime()
        client.close()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(closeMs < 800, "不能等旧的 1.5 秒刷写和 linger，实际 ${closeMs}ms")
        assertTrue(socket.closed)

        Thread.sleep(300)
        assertEquals(listOf("connected"), events.callbacks.toList(), "本机关闭不能报 onClosed/onConnectionError")
    }

    @Test
    fun controlUuidDirectFailureNeverFallsBackToSdpEvenWhenSdpFallbackIsTrue() {
        val factory = FakeFactory(
            channelSocket = {
                FakeSocket { throw IOException("合成：通道直连 read failed") }
            },
        )
        val events = RecordingEvents()
        val client = RfcommClient(
            remoteAddress = "02:66:77:88:99:AA",
            uuid = controlUuid,
            events = events,
            socketFactory = factory,
            threadName = "test-rfcomm-control-no-sdp",
            channel = 7,
            sdpFallback = true,
        )
        try {
            client.start()
            assertTrue(events.connectFailed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("ch:7"), factory.attempts.toList(), "FE35 直连失败既不 SDP 也不扫候选")
            assertTrue(factory.sockets.all { it.closed })
        } finally {
            client.close()
        }
    }

    @Test
    fun nonControlDirectChannelRespectsExplicitSdpFallbackFlag() {
        // sdpFallback=false：非控制 UUID 也只试直连一次。
        val noFallbackFactory = FakeFactory(channelSocket = { FakeSocket { throw IOException("直连失败") } })
        val noFallbackEvents = RecordingEvents()
        val noFallbackClient = RfcommClient(
            remoteAddress = "02:66:77:88:99:AA",
            uuid = authUuid,
            events = noFallbackEvents,
            socketFactory = noFallbackFactory,
            threadName = "test-rfcomm-no-fallback",
            channel = 8,
            sdpFallback = false,
        )
        try {
            noFallbackClient.start()
            assertTrue(noFallbackEvents.connectFailed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("ch:8"), noFallbackFactory.attempts.toList())
        } finally {
            noFallbackClient.close()
        }

        // 默认 sdpFallback=true 的认证子通道：直连失败仍退回 SDP 并连上。
        val fallbackFactory = FakeFactory(
            channelSocket = { FakeSocket { throw IOException("直连失败") } },
            sdpSocket = { FakeSocket { } },
        )
        val fallbackEvents = RecordingEvents()
        val fallbackClient = RfcommClient(
            remoteAddress = "02:66:77:88:99:AA",
            uuid = authUuid,
            events = fallbackEvents,
            socketFactory = fallbackFactory,
            threadName = "test-rfcomm-auth-fallback",
            channel = 8,
        )
        try {
            fallbackClient.start()
            assertTrue(fallbackEvents.connected.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("ch:8", "sdp:$authUuid"), fallbackFactory.attempts.toList())
            assertEquals(1L, fallbackEvents.connectFailed.count)
        } finally {
            fallbackClient.close()
        }
    }
}
