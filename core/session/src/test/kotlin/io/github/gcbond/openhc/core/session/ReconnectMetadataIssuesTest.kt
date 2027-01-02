package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.dmsdp.DmsdpAction
import io.github.gcbond.openhc.core.dmsdp.DmsdpChannel
import io.github.gcbond.openhc.core.dmsdp.DmsdpEvent
import io.github.gcbond.openhc.core.dmsdp.DmsdpOutput
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.nearby.NearbySession
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ISS-10 候选串行隔离与 ISS-07 / ISS-08 核心会话层单测（518 标记、元数据事件映射与清理、SocketRunner 关闭）。
 * 全部使用合成地址与假层，不访问真实手机。
 */
class ReconnectMetadataIssuesTest {

    // ---------------- ISS-07：518 isUserDisconnect 解析与事件 ----------------

    @Test
    fun parsePeerDisconnectFlagHandlesNumbersStringsMissingAndMalformed() {
        assertEquals(false, parsePeerDisconnectFlag("""{"isUserDisconnect":0}""".toByteArray()))
        assertEquals(true, parsePeerDisconnectFlag("""{"isUserDisconnect":1}""".toByteArray()))
        assertEquals(true, parsePeerDisconnectFlag("""{"isUserDisconnect":"1"}""".toByteArray()))
        assertEquals(false, parsePeerDisconnectFlag("{\"isUserDisconnect\":0}\u0000\u0000".toByteArray()))
        assertNull(parsePeerDisconnectFlag("""{"isUserDisconnect":2}""".toByteArray()))
        assertNull(parsePeerDisconnectFlag("""{"isUserDisconnect":true}""".toByteArray()))
        assertNull(parsePeerDisconnectFlag("""{}""".toByteArray()))
        assertNull(parsePeerDisconnectFlag("""[0]""".toByteArray()))
        assertNull(parsePeerDisconnectFlag("不是 JSON".toByteArray()))
        assertNull(parsePeerDisconnectFlag(ByteArray(0)))
    }

    /** 有线编排器的轻量驱动：只记监听/连接 id 并把 TCP 事件喂回会话。 */
    private class WiredHarness {
        val layers = FakeLayers()
        val session = ReceiverSession(Synthetic.config(), AccessUnitSink { }, layers)
        val listens = HashMap<SessionChannel, SessionAction.Listen>()
        val connects = HashMap<SessionChannel, SessionAction.Connect>()
        var now = 10_000L

        fun apply(list: List<SessionOutput>): List<SessionOutput> {
            for (o in list) {
                when (o) {
                    is SessionAction.Listen -> listens[o.channel] = o
                    is SessionAction.Connect -> connects[o.channel] = o
                    else -> Unit
                }
            }
            return list
        }

        fun listening(ch: SessionChannel, port: Int) = apply(session.onListening(listens.getValue(ch).id, port, now))
        fun accepted(ch: SessionChannel) = apply(session.onAccepted(listens.getValue(ch).acceptId, Synthetic.PHONE_IP, now))
        fun connected(ch: SessionChannel) = apply(session.onConnected(connects.getValue(ch).id, now))
        fun data(ch: SessionChannel, text: String): List<SessionOutput> {
            val id = listens[ch]?.acceptId ?: connects.getValue(ch).id
            val bytes = text.toByteArray(Charsets.UTF_8)
            return apply(session.onData(id, bytes, 0, bytes.size, now))
        }

        fun toDeviceReady() {
            apply(session.start(now))
            listening(SessionChannel.CONTROL, Synthetic.PORT)
            accepted(SessionChannel.CONTROL)
            layers.nearby.onFeed = { text ->
                when (text) {
                    "auth?" -> listOf(NearbyOutput.HandshakeCompleted(true), Synthetic.authRequest())
                    "dmsdp?" -> listOf(Synthetic.dmsdpRequest())
                    else -> emptyList()
                }
            }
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
        }
    }

    private fun controlFeed(h: WiredHarness, tag: String) {
        h.data(SessionChannel.DMSDP_CONTROL, tag)
    }

    @Test
    fun receiverSessionEmitsPeerDisconnectMarkerAndMetadataEventsWithoutDuplicate518Diag() {
        val h = WiredHarness()
        h.toDeviceReady()
        h.layers.dmsdp.onFeed = { _, text ->
            when (text) {
                "m0" -> listOf(DmsdpEvent.UnhandledDeviceData(1, 518, """{"isUserDisconnect":0}""".toByteArray()))
                "m1" -> listOf(DmsdpEvent.UnhandledDeviceData(1, 518, """{"isUserDisconnect":1}""".toByteArray()))
                "mbad" -> listOf(DmsdpEvent.UnhandledDeviceData(1, 518, "bad".toByteArray()))
                "other" -> listOf(DmsdpEvent.UnhandledDeviceData(1, 546, "{}".toByteArray()))
                "meta" -> listOf(
                    DmsdpEvent.MetadataPortAnnounced(39102),
                    DmsdpEvent.MetadataChannelState(true, 39102, "合成元数据已连上"),
                    DmsdpEvent.MetadataChannelState(false, 39102, "合成元数据已断开"),
                )
                else -> emptyList()
            }
        }

        for ((tag, expected, text) in listOf(
            Triple("m0", false as Boolean?, "0"),
            Triple("m1", true as Boolean?, "1"),
            Triple("mbad", null as Boolean?, "null"),
        )) {
            val out = h.data(SessionChannel.DMSDP_CONTROL, tag)
            assertEquals(expected, out.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
            val diags = out.filterIsInstance<SessionEvent.Diagnostic>().map { it.message }
            assertTrue(diags.any { "手机发来断开原因标记 isUserDisconnect=$text" in it }, "缺标记诊断：$diags")
            assertFalse(diags.any { "UnhandledDeviceData" in it }, "518 不应再重复打一条泛型 UnhandledDeviceData 诊断：$diags")
        }

        val other = h.data(SessionChannel.DMSDP_CONTROL, "other")
        assertTrue(other.filterIsInstance<SessionEvent.PeerDisconnectMarker>().isEmpty())
        assertTrue(other.filterIsInstance<SessionEvent.Diagnostic>().any { "UnhandledDeviceData" in it.message })

        val metaOut = h.data(SessionChannel.DMSDP_CONTROL, "meta")
        assertEquals(39102, metaOut.filterIsInstance<SessionEvent.MetadataPortAnnounced>().single().port)
        val states = metaOut.filterIsInstance<SessionEvent.MetadataChannelState>()
        assertEquals(listOf(true, false), states.map { it.connected })
        assertEquals("合成元数据已连上", states[0].detail)
    }

    @Test
    fun metadataTcpClosedByDmsdpActionOrFinishExactlyOnceEvenWhenStillConnecting() {
        // 场景 1：DmsdpAction.Close(METADATA) 关闭后清引用，stop 不再重复关同一个 id。
        val h1 = WiredHarness()
        h1.toDeviceReady()
        h1.layers.dmsdp.onFeed = { _, text ->
            when (text) {
                "openMeta" -> listOf(DmsdpAction.Connect(DmsdpChannel.METADATA, 39102))
                "closeMeta" -> listOf(DmsdpAction.Close(DmsdpChannel.METADATA))
                else -> emptyList()
            }
        }
        controlFeed(h1, "openMeta")
        val metaId1 = h1.connects.getValue(SessionChannel.METADATA).id
        val closeOut = h1.data(SessionChannel.DMSDP_CONTROL, "closeMeta")
        assertEquals(listOf(metaId1), closeOut.filterIsInstance<SessionAction.Close>().map { it.id })
        val stopOut1 = h1.apply(h1.session.stop(h1.now))
        assertFalse(stopOut1.filterIsInstance<SessionAction.Close>().any { it.id == metaId1 }, "已关闭元数据不能重复 Close")
        assertIs<SessionEvent.Ended>(stopOut1.last())

        // 场景 2：元数据连接还在 OPENING（TCP 还没连上）时 stop：d.close() 返回空也要无条件关掉它。
        val h2 = WiredHarness()
        h2.toDeviceReady()
        h2.layers.dmsdp.onFeed = { _, _ -> listOf(DmsdpAction.Connect(DmsdpChannel.METADATA, 39102)) }
        controlFeed(h2, "x")
        val metaId2 = h2.connects.getValue(SessionChannel.METADATA).id
        val stopOut2 = h2.apply(h2.session.stop(h2.now))
        assertEquals(1, stopOut2.filterIsInstance<SessionAction.Close>().count { it.id == metaId2 })
        assertTrue("dmsdp.close" in h2.layers.calls)
        assertIs<SessionEvent.Ended>(stopOut2.last())

        // 场景 3：元数据已连上（OPEN）时 stop 同样只关一次。
        val h3 = WiredHarness()
        h3.toDeviceReady()
        h3.layers.dmsdp.onFeed = { _, _ -> listOf(DmsdpAction.Connect(DmsdpChannel.METADATA, 39102)) }
        controlFeed(h3, "x")
        h3.connected(SessionChannel.METADATA)
        val metaId3 = h3.connects.getValue(SessionChannel.METADATA).id
        val stopOut3 = h3.apply(h3.session.stop(h3.now))
        assertEquals(1, stopOut3.filterIsInstance<SessionAction.Close>().count { it.id == metaId3 })
    }

    @Test
    fun wirelessSessionRoutesMetadataAndDisconnectEventsThroughCommonAndBridge() {
        // 把无线会话开到 WiFi 阶段（内嵌 ReceiverSession 已存在），验证 routeWired → WirelessOutput.Common → WirelessRunnerBridge 全链路放行。
        val layers = FakeWirelessLayers()
        val platformOutputs = ArrayList<WirelessOutput>()
        val session = WirelessReceiverSession(WirelessSynthetic.config(), AccessUnitSink { }, layers)
        val tcpListens = HashMap<SessionChannel, SessionAction.Listen>()
        val pendingTasks = ArrayDeque<(Long) -> List<SessionOutput>>()

        val bridge = WirelessRunnerBridge(session, begin = { now -> session.start(now) }, platform = { platformOutputs += it })
        bridge.attach { task -> pendingTasks.addLast(task) }

        fun pump(list: List<SessionOutput>) {
            for (o in list) if (o is SessionAction.Listen) tcpListens[o.channel] = o
        }

        // 按协议线程队列顺序执行桥接返回与排队任务，避免同步重入 drain。
        fun runStep(block: () -> List<SessionOutput>) {
            pump(block())
            while (pendingTasks.isNotEmpty()) pump(pendingTasks.removeFirst().invoke(2_000L))
        }

        runStep { bridge.start(1_000L) }
        val ctrlListen = platformOutputs.filterIsInstance<WirelessAction.ListenRfcomm>().first { it.channel == WirelessChannel.BLUETOOTH_CONTROL }
        runStep { bridge.onListening(ctrlListen.id, 0, 1_010L) }
        runStep { bridge.onAccepted(ctrlListen.acceptId, WirelessSynthetic.PHONE_BLUETOOTH, 1_020L) }
        runStep { bridge.onData(ctrlListen.acceptId, "hello".toByteArray(), 0, 5, 1_030L) }
        val authListen = platformOutputs.filterIsInstance<WirelessAction.ListenRfcomm>().single { it.channel == WirelessChannel.BLUETOOTH_AUTH }
        runStep { bridge.onListening(authListen.id, 5, 1_040L) }
        runStep { bridge.onAccepted(authListen.acceptId, WirelessSynthetic.PHONE_BLUETOOTH, 1_050L) }
        runStep { bridge.onData(authListen.acceptId, "hello".toByteArray(), 0, 5, 1_060L) }
        platformOutputs.clear()
        runStep { bridge.onData(authListen.acceptId, "done".toByteArray(), 0, 4, 1_070L) }

        // 热点、协商、WiFi 控制监听连上（与 FakeWirelessLayers 的默认命令配合）。
        val net = platformOutputs.filterIsInstance<WirelessAction.StartWifiNetwork>().last()
        runStep { bridge.onWifiNetworkReady(net.id, WirelessSynthetic.hotspot(), 1_080L) }
        runStep { bridge.onData(ctrlListen.acceptId, "nego".toByteArray(), 0, 4, 1_090L) }
        runStep { bridge.onData(ctrlListen.acceptId, "confirm".toByteArray(), 0, 7, 1_100L) }
        runStep { bridge.onListening(tcpListens.getValue(SessionChannel.CONTROL).id, 40100, 1_110L) }
        runStep { bridge.onData(ctrlListen.acceptId, "mac".toByteArray(), 0, 3, 1_120L) }
        runStep { bridge.onAccepted(tcpListens.getValue(SessionChannel.CONTROL).acceptId, WirelessSynthetic.PHONE_WIFI_IP, 1_130L) }

        // 内嵌有线会话：WiFi 阶段业务 19 认证已在蓝牙做过，直接发业务 20 请求（通道 3）开出 DMSDP 连接即建好 dmsdp 层。
        val wifiControlId = tcpListens.getValue(SessionChannel.CONTROL).acceptId
        runStep { bridge.onData(wifiControlId, "dmsdp?".toByteArray(), 0, 6, 1_190L) }
        val dmsdpListen = tcpListens.getValue(SessionChannel.DMSDP_SESSION)
        runStep { bridge.onListening(dmsdpListen.id, 40002, 1_200L) }
        runStep { bridge.onAccepted(dmsdpListen.acceptId, WirelessSynthetic.PHONE_WIFI_IP, 1_210L) }

        // 内嵌 dmsdp 的 sendDeviceData 直接产出 DmsdpEvent，经 handleDmsdp → routeWired → Common → bridge 原样交出。
        layers.wifi.dmsdp.onSendDeviceData = {
            listOf(
                DmsdpEvent.UnhandledDeviceData(1, 518, """{"isUserDisconnect":0}""".toByteArray()),
                DmsdpEvent.MetadataPortAnnounced(39102),
                DmsdpEvent.MetadataChannelState(true, 39102, "内嵌连上"),
            )
        }
        val events = bridge.sendDeviceData(1, 514, byteArrayOf(1))
        assertEquals(false, events.filterIsInstance<SessionEvent.PeerDisconnectMarker>().single().isUserDisconnect)
        assertEquals(39102, events.filterIsInstance<SessionEvent.MetadataPortAnnounced>().single().port)
        assertEquals("内嵌连上", events.filterIsInstance<SessionEvent.MetadataChannelState>().single().detail)
    }

    // ---------------- ISS-10：候选顺序、串行切换与旧回调隔离 ----------------

    private class RecordingBtNearby : BluetoothNearbyLayer {
        val calls = ArrayList<String>()
        var onFeedHandler: (String) -> List<BluetoothOutput> = { emptyList() }
        override var nextTickAtMillis: Long? = null
        override fun start(nowMillis: Long): List<BluetoothOutput> {
            calls += "start"
            return listOf(BluetoothOutput.Send(byteArrayOf(0x7F)))
        }

        override fun feed(data: ByteArray, offset: Int, length: Int): List<BluetoothOutput> {
            val text = String(data, offset, length, Charsets.UTF_8)
            calls += "feed:$text"
            return onFeedHandler(text)
        }

        override fun onTick(nowMillis: Long): List<BluetoothOutput> = emptyList()
        override fun requestAuthChannel(tag: ByteArray): List<BluetoothOutput> = emptyList()
        override fun rfcommUuid(request: BluetoothOutput.SocketRequest) = NearbySession.BLUETOOTH_SERVICE_UUID
        override fun acceptRfcomm(request: BluetoothOutput.SocketRequest, rfcommChannel: Int): List<BluetoothOutput> = emptyList()
        override fun reject(request: BluetoothOutput.SocketRequest): List<BluetoothOutput> = emptyList()
        override fun acceptDataChannel(request: BluetoothOutput.DataChannelRequest, frequencyMhz: Int): List<BluetoothOutput> = emptyList()
        override fun rejectDataChannel(request: BluetoothOutput.DataChannelRequest, refusal: io.github.gcbond.openhc.core.nearby.DataChannelRefusal): List<BluetoothOutput> = emptyList()
        override fun requestPeerMac(): List<BluetoothOutput> = emptyList()
        override fun sendConnectionInfo(info: io.github.gcbond.openhc.core.nearby.WifiConnectionInfo): List<BluetoothOutput> = emptyList()
    }

    @Test
    fun candidateOrderSerialSwitchingAndStaleSocketCallbacksAreIsolated() {
        assertEquals(listOf(6, 7, 8, 9, 10, 11, 12, 5, 13, 14), WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS.toList())

        val nearbyInstances = ArrayList<RecordingBtNearby>()
        val customLayers = object : WirelessLayers {
            override fun bluetoothNearby(initiator: Boolean): BluetoothNearbyLayer {
                assertTrue(initiator, "主动回连必须是发起方")
                return RecordingBtNearby().also {
                    it.onFeedHandler = { text ->
                        when (text) {
                            "bad" -> listOf(BluetoothOutput.Note("InputDiscarded(合成 EA 错帧，丢弃 3 字节)"))
                            "hs" -> listOf(BluetoothOutput.HandshakeCompleted(true))
                            "cmd4" -> listOf(BluetoothOutput.AuthChannelReady(11, null))
                            else -> listOf(BluetoothOutput.Note("正常帧说明"))
                        }
                    }
                    nearbyInstances += it
                }
            }

            override fun auth(pinCode: String): AuthLayer = FakeAuth(ArrayList())
            override fun wifiPhase(config: ReceiverConfig): Layers = FakeLayers()
        }
        val session = WirelessReceiverSession(WirelessSynthetic.config(), AccessUnitSink { }, customLayers)

        val activeControl = LinkedHashSet<Int>()
        var maxActiveControl = 0
        fun track(out: List<WirelessOutput>): List<WirelessOutput> {
            for (o in out) {
                when (o) {
                    is WirelessAction.RfcommClose -> activeControl.remove(o.id)
                    is WirelessAction.ConnectRfcomm -> if (o.channel == WirelessChannel.BLUETOOTH_CONTROL) activeControl.add(o.id)
                    else -> Unit
                }
            }
            maxActiveControl = maxOf(maxActiveControl, activeControl.size)
            return out
        }

        val startOut = track(session.startReconnect(WirelessSynthetic.PHONE_BLUETOOTH, "Phone", 1_000L))
        val c1 = startOut.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(6, c1.rfcommChannel)
        assertFalse(c1.sdpFallback, "控制候选禁止内部 SDP 兜底")

        // 候选 1 连上：新建独立 nearby 实例 1。
        track(session.onConnected(c1.id, 1_010L))
        assertEquals(1, nearbyInstances.size)
        val layer1 = nearbyInstances[0]
        val layer1CallsBefore = layer1.calls.toList()

        // 候选 1 握手超时（1.2 秒窗口） -> 先 RfcommClose(c1) 再 ConnectRfcomm(c2, ch=7)。
        val switchOut = track(session.onTick(1_010L + WirelessReceiverSession.RECONNECT_CHANNEL_HANDSHAKE_MILLIS))
        val closeIdx = switchOut.indexOfFirst { it is WirelessAction.RfcommClose && it.id == c1.id }
        val connectC2Idx = switchOut.indexOfFirst { it is WirelessAction.ConnectRfcomm }
        assertTrue(closeIdx in 0 until connectC2Idx, "必须先关旧候选再发新候选连接：$switchOut")
        val c2 = switchOut.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(7, c2.rfcommChannel)
        assertFalse(c2.sdpFallback)
        assertTrue(c2.id != c1.id, "每个候选分配独立连接 id")
        assertEquals(1, maxActiveControl, "任意时刻最多一个活跃主动控制 socket")
        assertEquals(setOf(c2.id), activeControl)

        // 旧候选迟到的全部回调一律忽略：不碰旧 layer、不碰新 layer、不切候选 3、无 InputDiscarded。
        val c2Id = c2.id
        assertTrue(session.onData(c1.id, byteArrayOf(1, 2, 3), 0, 3, 4_020L).isEmpty())
        assertTrue(session.onConnected(c1.id, 4_030L).isEmpty())
        assertTrue(session.onClosed(c1.id, 4_040L).isEmpty())
        assertTrue(session.onIoError(c1.id, "旧 socket read failed", 4_050L).isEmpty())
        assertEquals(layer1CallsBefore, layer1.calls, "旧回调不应再进入旧解析层")
        assertEquals(1, nearbyInstances.size, "旧回调不能误触发新建控制 nearby 层")

        // 新候选正常进入新 nearby 实例 2。
        val c2ConnectOut = track(session.onConnected(c2Id, 4_060L))
        assertEquals(2, nearbyInstances.size)
        assertTrue(c2ConnectOut.isNotEmpty())
        val layer2 = nearbyInstances[1]

        // InputDiscarded 诊断带当前候选通道号 8（经 Common 输出）。
        val badOut = track(session.onData(c2Id, "bad".toByteArray(), 0, 3, 4_070L))
        val badDiag = badOut.map { (it as WirelessOutput.Common).output }.filterIsInstance<SessionEvent.Diagnostic>()
            .first { "InputDiscarded" in it.message }
        assertTrue("通道 7" in badDiag.message, "InputDiscarded 诊断要带当前候选通道号：${badDiag.message}")

        // 候选 2 数据正常进入 layer2，不进入 layer1。
        track(session.onData(c2Id, "good".toByteArray(), 0, 4, 4_080L))
        assertTrue("feed:good" in layer2.calls)
        assertEquals(layer1CallsBefore, layer1.calls)

        // 候选 2 握手完成、手机给认证子通道 11：认证 ConnectRfcomm 的 sdpFallback 保持默认 true。
        track(session.onData(c2Id, "hs".toByteArray(), 0, 2, 4_090L))
        val authOut = track(session.onData(c2Id, "cmd4".toByteArray(), 0, 4, 4_100L))
        val authConnect = authOut.filterIsInstance<WirelessAction.ConnectRfcomm>().single()
        assertEquals(WirelessChannel.BLUETOOTH_AUTH, authConnect.channel)
        assertEquals(11, authConnect.rfcommChannel)
        assertTrue(authConnect.sdpFallback, "认证子通道保留直连失败退回 SDP")
        assertEquals(1, maxActiveControl, "认证子通道开关不影响控制通道并发约束")
    }

    // ---------------- ISS-08：SocketRunner 元数据 socket 立即关闭 ----------------

    @Test
    fun socketRunnerMetadataCloseUnblocksPeerImmediatelyAndTerminatesCleanly() {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverClosed = CountDownLatch(1)
        val serverAccepted = CountDownLatch(1)
        val acceptThread = Thread({
            try {
                val peer: Socket = server.accept()
                serverAccepted.countDown()
                try {
                    // 阻塞读：客户端 SO_LINGER(1,0) close 会发 RST，这里要么读到 EOF(-1) 要么抛 SocketException，都应立刻解除阻塞。
                    peer.getInputStream().read(ByteArray(64))
                } catch (e: IOException) {
                    // RST 在服务端表现为 Connection reset，属预期。
                } finally {
                    peer.close()
                }
            } catch (e: IOException) {
                // 测试收尾关闭 server。
            } finally {
                serverClosed.countDown()
            }
        }, "metadata-socket-server-test").apply {
            isDaemon = true
            start()
        }

        val endedLatch = CountDownLatch(1)
        val logic = object : SessionLogic {
            @Volatile
            private var ended = false
            override val nextTickAtMillis: Long? get() = null
            override val isEnded: Boolean get() = ended
            override fun start(nowMillis: Long): List<SessionOutput> =
                listOf(SessionAction.Connect(1, SessionChannel.METADATA, "127.0.0.1", server.localPort))

            override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> {
                ended = true
                return listOf(SessionAction.Close(1), SessionEvent.Ended(EndReason.LocalStop))
            }

            override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> {
                if (ended) return emptyList()
                ended = true
                return listOf(SessionEvent.Ended(EndReason.NetworkError(SessionChannel.METADATA, message)))
            }

            override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
            override fun stop(nowMillis: Long): List<SessionOutput> {
                if (ended) return emptyList()
                ended = true
                return listOf(SessionEvent.Ended(EndReason.LocalStop))
            }
        }
        val runner = SocketRunner(logic, { e -> if (e is SessionEvent.Ended) endedLatch.countDown() }, SocketRunner.Options(threadName = "meta-linger-test"))
        try {
            runner.start()
            assertTrue(endedLatch.await(5, TimeUnit.SECONDS), "元数据 socket 应在连上后立即关闭并结束会话")
            assertTrue(serverAccepted.await(2, TimeUnit.SECONDS))
            assertTrue(serverClosed.await(3, TimeUnit.SECONDS), "对端应在毫秒级被解除阻塞（RST 立即断开）")
            runner.close()
            assertTrue(runner.isTerminated)
            acceptThread.join(2_000)
        } finally {
            runner.close()
            runCatching { server.close() }
        }
    }
}
