package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/** 纯 Kotlin 的 RFCOMM socket 抽象：生产包装 [BluetoothSocket]，JVM 单测注入假的实现而不碰安卓蓝牙类。 */
internal interface ClientSocket : Closeable {
    fun connect()
    fun input(): InputStream
    fun output(): OutputStream
}

/** 建 RFCOMM socket 的工厂：按通道号直连，或按服务 UUID 走 SDP。 */
internal interface RfcommSocketFactory {
    fun createByChannel(channel: Int): ClientSocket

    /** 按服务 UUID 建 SDP socket；建失败可直接抛 IOException/SecurityException。 */
    fun createBySdp(uuid: UUID): ClientSocket
}

/**
 * 经典蓝牙 RFCOMM 客户端：主动连手机的 RFCOMM 服务（不加密、不要求认证），用于车机主动回连，和 [RfcommServer] 相对。
 *
 * 怎么连：[channel] 为 null 时按 [uuid] 查手机的 SDP 记录再连（查不到再按内部候选通道兜底）。
 * 不为 null 时先按这个通道号直连（手机在应答里给的认证子通道或车机选好的候选通道）。
 * [sdpFallback] 为 false 时不退回 SDP；控制服务（FE35）直连失败也一律不在内部退回 SDP 或自扫候选，
 * 避免候选轮换时内部 SDP/直连兜底与外层候选并发重叠（同一时刻只保留一路直连尝试）。
 *
 * 线程：[start] 之后一个线程「取设备 → 建 socket → connect → onConnected → 读」；写在另一个线程上排队。回调按
 * `onConnected` → `onData`… → `onClosed` / `onConnectionError` 的顺序发生；连不上是 `onConnectFailed`。
 * 本机关闭（[close] / [closeConnection]）立即关闭底层 socket（取消排写等待），正在阻塞的 connect/read 随之立刻失败退出；
 * 关闭之后不再回调，也不会再发起下一路连接。
 */
class RfcommClient private constructor(
    private val adapter: BluetoothAdapter?,
    private val remoteAddress: String,
    private val uuid: UUID,
    private val events: Events,
    private val threadName: String,
    private val channel: Int?,
    private val sdpFallback: Boolean,
    private val testSocketFactory: RfcommSocketFactory?,
) : RfcommEndpoint {

    constructor(
        adapter: BluetoothAdapter,
        remoteAddress: String,
        uuid: UUID,
        events: Events,
        threadName: String = "OpenHC-RfcommClient",
        channel: Int? = null,
        /** 直连失败是否允许退回 SDP；控制候选通道传 false，认证子通道保持默认 true。 */
        sdpFallback: Boolean = true,
    ) : this(adapter, remoteAddress, uuid, events, threadName, channel, sdpFallback, null)

    /** JVM 单测专用：注入纯 Kotlin 的假 socket 工厂，不访问 BluetoothAdapter/BluetoothDevice。 */
    internal constructor(
        remoteAddress: String,
        uuid: UUID,
        events: Events,
        socketFactory: RfcommSocketFactory,
        threadName: String = "OpenHC-RfcommClient",
        channel: Int? = null,
        sdpFallback: Boolean = true,
    ) : this(null, remoteAddress, uuid, events, threadName, channel, sdpFallback, socketFactory)

    /** 主动连接的事件，在连接线程上按顺序回调，回调里不要阻塞。 */
    interface Events {
        /** 连上了。 */
        fun onConnected()

        /** 没连上（地址不对、对端没在听、没权限、SDP 查不到服务等）。 */
        fun onConnectFailed(message: String)

        /** 收到的数据，新数组，归调用方。 */
        fun onData(data: ByteArray)

        /** 对端关闭了连接。 */
        fun onClosed()

        /** 连接上读写出错（不是本机关的）。 */
        fun onConnectionError(message: String)

        /** 只用于诊断的说明（走的是哪条路之类），可以直接写日志，不含设备地址。 */
        fun onNote(message: String) {}
    }

    private val lock = Any()
    private var started = false
    private var socket: ClientSocket? = null
    private var closed = false

    private val writes = LinkedBlockingQueue<Any>()

    @Volatile
    private var lastWriteAt = 0L

    /** 开始：取设备、连接。只能调一次。 */
    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
            if (closed) return
        }
        daemon(threadName) { run() }
    }

    /** 把 [bytes] 按顺序写到连接上；已关闭时丢掉，还没连上时排队等连上再写。 */
    override fun write(bytes: ByteArray) {
        if (isClosed()) return
        writes.add(bytes)
    }

    /** 客户端没有监听，什么都不做。 */
    override fun closeListener() = Unit

    /** 关连接：立即关闭底层 socket，不等排着的写。还没连上时也不再发起后续连接。 */
    override fun closeConnection() = close()

    fun close() {
        val client = synchronized(lock) {
            if (closed) return
            closed = true
            socket.also { socket = null }
        }
        writes.add(CLOSE)
        // 同步关掉底层 socket：让阻塞中的 connect/read 立刻返回，旧候选不会继续挂着收发数据。
        if (client != null) closeQuietly(client)
    }

    // 权限由调用方在开始前确认；没有时系统抛 SecurityException，按连接失败上报。
    @SuppressLint("MissingPermission")
    private fun run() {
        if (isClosed()) return
        val factory: RfcommSocketFactory = testSocketFactory ?: run {
            val adapter = checkNotNull(this.adapter)
            val device = try {
                adapter.getRemoteDevice(remoteAddress)
            } catch (e: IllegalArgumentException) {
                return failConnect("蓝牙地址不对：${describe(e)}")
            }
            try {
                adapter.cancelDiscovery()
            } catch (e: SecurityException) {
                // 安卓 12 起停扫描要扫描权限；没有就不停，只是连得慢些。
            }
            AndroidSocketFactory(device)
        }
        val client = connect(factory) ?: return failConnect(connectError ?: "连接失败")
        val keep = synchronized(lock) {
            !closed && socket === client
        }
        if (!keep) {
            closeQuietly(client)
            return
        }
        daemon("$threadName-write") { writeLoop(client) }
        if (isClosed()) {
            closeQuietly(client)
            return
        }
        events.onConnected()
        if (!isClosed()) readLoop(client)
    }

    /** 连接线程上记下最后一个失败原因（连接失败时上报给调用方）。 */
    private var connectError: String? = null

    /**
     * 取一条能用的连接（全程单线程顺序尝试，同一时刻最多一个在连/已连 socket）：
     * 1. 指定了通道号：按它直连；失败时仅在允许 [sdpFallback] 且不是控制 UUID（FE35）时退回 SDP；
     * 2. 没指定通道号：先按 [uuid] 查 SDP；
     * 3. 没指定通道号且 SDP 查不到时，按 [CANDIDATE_CHANNELS] 逐个直连兜底。
     */
    private fun connect(factory: RfcommSocketFactory): ClientSocket? {
        val byChannel = channel
        if (byChannel != null) {
            connectByChannel(factory, byChannel)?.let { return it }
            if (isClosed()) return null
            if (!sdpFallback || uuid == CONTROL_UUID) {
                note("按通道号 $byChannel 直连没成，本次不再退回 SDP 或自扫候选通道")
                return null
            }
            note("按通道号 $byChannel 直连没成，改按 SDP 查 $uuid")
        }
        if (isClosed()) return null
        connectBySdp(factory)?.let { return it }
        if (isClosed()) return null
        if (byChannel == null) {
            note("SDP 没查到手机的服务，改按候选通道号直连：${CANDIDATE_CHANNELS.joinToString()}")
            for (ch in CANDIDATE_CHANNELS) {
                if (isClosed()) return null
                sleepQuietly(CHANNEL_RETRY_GAP_MS)
                if (isClosed()) return null
                connectByChannel(factory, ch)?.let {
                    note("按通道号 $ch 直连成功")
                    return it
                }
                if (isClosed()) return null
            }
            note("候选通道号都不通")
        }
        return null
    }

    /** 把新 socket 放进 [lock] 保护的字段再 connect：close() 能立即关掉正在阻塞 connect 的这个 socket。 */
    private fun registerBeforeConnect(client: ClientSocket): Boolean = synchronized(lock) {
        if (closed) false else {
            socket = client
            true
        }
    }

    private fun clearSocket(client: ClientSocket) {
        synchronized(lock) {
            if (socket === client) socket = null
        }
    }

    /** 按 SDP 查 [uuid] 的通道号再连；失败返回 null（原因记进 [connectError]）。 */
    private fun connectBySdp(factory: RfcommSocketFactory): ClientSocket? {
        if (isClosed()) return null
        val client = try {
            factory.createBySdp(uuid)
        } catch (e: IOException) {
            if (isClosed()) return null
            connectError = "建 socket 失败：${describe(e)}"
            note(connectError!!)
            return null
        } catch (e: SecurityException) {
            if (isClosed()) return null
            connectError = "没有蓝牙权限（安卓 12 起要「附近的设备」权限）：${describe(e)}"
            note(connectError!!)
            return null
        } catch (e: RuntimeException) {
            if (isClosed()) return null
            connectError = "建 socket 失败：${describe(e)}"
            note(connectError!!)
            return null
        }
        if (!registerBeforeConnect(client)) {
            closeQuietly(client)
            return null
        }
        return try {
            client.connect()
            if (isClosed() || synchronized(lock) { socket !== client }) {
                clearSocket(client)
                closeQuietly(client)
                return null
            }
            note("按 SDP 连上（$uuid）")
            client
        } catch (e: IOException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "连接失败（SDP）：${describe(e)}"
            note(connectError!!)
            null
        } catch (e: SecurityException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "没有蓝牙权限：${describe(e)}"
            note(connectError!!)
            null
        } catch (e: RuntimeException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "连接失败（SDP）：${describe(e)}"
            note(connectError!!)
            null
        }
    }

    /** 按通道号直连；拿不到系统隐藏接口、连不上或被关闭都返回 null。 */
    private fun connectByChannel(factory: RfcommSocketFactory, ch: Int): ClientSocket? {
        if (isClosed()) return null
        val client = try {
            factory.createByChannel(ch)
        } catch (e: SecurityException) {
            if (isClosed()) return null
            connectError = "按通道号 $ch 直连被系统拦了：${describe(e)}"
            note(connectError!!)
            return null
        } catch (e: Exception) {
            if (isClosed()) return null
            // 不用 ReflectiveOperationException（安卓 4.4 起才有），4.3 上捕获它会类找不到。
            connectError = "按通道号 $ch 直连的系统接口用不了或建 socket 失败（${describe(e)}）"
            note(connectError!!)
            return null
        }
        if (!registerBeforeConnect(client)) {
            closeQuietly(client)
            return null
        }
        return try {
            client.connect()
            if (isClosed() || synchronized(lock) { socket !== client }) {
                clearSocket(client)
                closeQuietly(client)
                return null
            }
            client
        } catch (e: IOException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "连接失败（通道号 $ch）：${describe(e)}"
            note(connectError!!)
            null
        } catch (e: SecurityException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "按通道号 $ch 连接被系统拦了：${describe(e)}"
            note(connectError!!)
            null
        } catch (e: RuntimeException) {
            clearSocket(client)
            closeQuietly(client)
            if (isClosed()) return null
            connectError = "连接失败（通道号 $ch）：${describe(e)}"
            note(connectError!!)
            null
        }
    }

    private fun readLoop(client: ClientSocket) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            val input = client.input()
            while (!isClosed()) {
                val n = input.read(buffer)
                if (isClosed()) return
                if (n < 0) {
                    events.onClosed()
                    return
                }
                if (n > 0) events.onData(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            if (isClosed()) return
            if (e.message?.contains(PEER_CLOSED_TEXT) == true) events.onClosed() else events.onConnectionError("读失败：${describe(e)}")
        } catch (e: RuntimeException) {
            if (isClosed()) return
            events.onConnectionError("读失败：${describe(e)}")
        }
    }

    private fun writeLoop(client: ClientSocket) {
        try {
            val output = client.output()
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                if (isClosed()) break
                output.write(item as ByteArray)
                output.flush()
                lastWriteAt = System.nanoTime() / 1_000_000L
            }
            if (!isClosed()) {
                val sinceWrite = System.nanoTime() / 1_000_000L - lastWriteAt
                if (lastWriteAt != 0L && sinceWrite < LINGER_MS) sleepQuietly(LINGER_MS - sinceWrite)
            }
        } catch (e: IOException) {
            if (!isClosed()) events.onConnectionError("写失败：${describe(e)}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            if (!isClosed()) events.onConnectionError("写失败：${describe(e)}")
        }
        closeQuietly(client)
    }

    private fun failConnect(message: String) {
        if (!isClosed()) events.onConnectFailed(message)
    }

    private fun note(message: String) {
        if (!isClosed()) events.onNote(message)
    }

    private fun isClosed() = synchronized(lock) { closed }

    /** 生产环境包装安卓 [BluetoothSocket] 的工厂；反射只在真正调用时执行。 */
    private class AndroidSocketFactory(private val device: BluetoothDevice) : RfcommSocketFactory {
        override fun createByChannel(channel: Int): ClientSocket {
            val method = BluetoothDevice::class.java.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            val socket = method.invoke(device, channel) as BluetoothSocket
            return AndroidClientSocket(socket)
        }

        override fun createBySdp(uuid: UUID): ClientSocket {
            @SuppressLint("MissingPermission")
            val socket = device.createInsecureRfcommSocketToServiceRecord(uuid)
            return AndroidClientSocket(socket)
        }
    }

    private class AndroidClientSocket(private val socket: BluetoothSocket) : ClientSocket {
        override fun connect() = socket.connect()
        override fun input(): InputStream = socket.inputStream
        override fun output(): OutputStream = socket.outputStream
        override fun close() = socket.close()
    }

    private companion object {
        val CLOSE = Any()
        const val LINGER_MS = 200L
        const val READ_BUFFER_BYTES = 4096
        const val PEER_CLOSED_TEXT = "read return: -1"

        /** 蓝牙控制服务 UUID（FE35）：直连失败禁止在客户端内部退回 SDP。 */
        val CONTROL_UUID: UUID = UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB")

        /**
         * SDP 查不到手机端 HiCar 服务时按这些通道号直连兜底（仅 [channel] 为 null 的普通 SDP 连接使用；
         * 主动回连候选轮换由上层显式指定通道并传 sdpFallback=false，不走这里）。
         */
        val CANDIDATE_CHANNELS = intArrayOf(7, 8, 6, 9)

        /** 两个候选通道号之间稍等一下，别把蓝牙栈排满。 */
        const val CHANNEL_RETRY_GAP_MS = 150L

        fun daemon(name: String, body: () -> Unit) {
            val t = Thread(body, name)
            t.isDaemon = true
            t.start()
        }

        fun sleepQuietly(millis: Long) {
            try {
                Thread.sleep(millis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun closeQuietly(closeable: Closeable) {
            try {
                closeable.close()
            } catch (e: IOException) {
                // 关闭时的错误没有意义。
            } catch (e: RuntimeException) {
                // 假的 socket 或系统蓝牙栈关闭时抛运行时异常也不影响关闭流程。
            }
        }

        fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")
    }
}
