package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** ISS-12 图片大数组剥离与 ISS-08 元数据通道端口/状态事件、彻底关闭的单测。 */
class MetadataSanitizerAndChannelStateTest {

    private fun ints(n: Int): String = (0 until n).joinToString(",", "[", "]") { ((it * 7) % 251).toString() }

    @Test
    fun stripsHugeAppIconAndNavTurnImageWhileKeepingAllOtherFields() {
        val icon = ints(120_000)
        val turn = ints(4_000)
        val mediaJson = """
            {"MediaData":{"Name":"如果这就是爱情","Artist":"张靓颖","AlbumName":"我相信","AppIcon":$icon,"TotalTime":283,"Status":2},"ElapsedTime":27}
        """.trimIndent()
        val navJson = """
            {"type":"create","navData":{"RoadName":"科技二路","NaviTurnMode":"03E7","ToDistance":"230","NavTurnImage":$turn,"Title":"含 ] 和 \" 引号与 [ 括号"}}
        """.trimIndent()

        assertTrue(mediaJson.toByteArray().size > 300_000, "合成 515 样本要超过 300KB")
        val strippedMedia = MetadataJsonSanitizer.stripLargeImageArrays(mediaJson)
        assertTrue(strippedMedia.length < 1_000, "剥离后只剩文字字段：${strippedMedia.length}")
        val mediaObj = JsonCodec.parseObject(strippedMedia, "515").getValue("MediaData").jsonObject
        assertEquals("如果这就是爱情", mediaObj.getValue("Name").jsonPrimitive.content)
        assertEquals("张靓颖", mediaObj.getValue("Artist").jsonPrimitive.content)
        assertEquals("283", mediaObj.getValue("TotalTime").jsonPrimitive.content)
        assertEquals("2", mediaObj.getValue("Status").jsonPrimitive.content)
        assertEquals(0, (mediaObj.getValue("AppIcon") as JsonArray).size)
        assertEquals("27", JsonCodec.parseObject(strippedMedia, "515").getValue("ElapsedTime").jsonPrimitive.content)

        val strippedNav = MetadataJsonSanitizer.stripLargeImageArrays(navJson)
        val navObj = JsonCodec.parseObject(strippedNav, "517")
        assertEquals("create", navObj.getValue("type").jsonPrimitive.content)
        val dataObj = navObj.getValue("navData").jsonObject
        assertEquals("科技二路", dataObj.getValue("RoadName").jsonPrimitive.content)
        assertEquals("03E7", dataObj.getValue("NaviTurnMode").jsonPrimitive.content)
        assertEquals("230", dataObj.getValue("ToDistance").jsonPrimitive.content)
        assertEquals("含 ] 和 \" 引号与 [ 括号", dataObj.getValue("Title").jsonPrimitive.content)
        assertEquals(0, (dataObj.getValue("NavTurnImage") as JsonArray).size)
    }

    @Test
    fun smallArraysStringsAndMalformedBracketsAreLeftUntouchedWithSameReference() {
        val small = """{"AppIcon":[1,2,3],"NavTurnImage":[10,11],"Name":"歌"}"""
        assertSame(small, MetadataJsonSanitizer.stripLargeImageArrays(small))

        // 字符串里出现的转义键名与括号不应被当成真字段。
        val bigInsideString = """{"desc":"\"AppIcon\":[${"1,".repeat(200)}1]","Name":"ok"}"""
        assertSame(bigInsideString, MetadataJsonSanitizer.stripLargeImageArrays(bigInsideString))

        // 值不是数组、缺冒号、未闭合括号：原引用返回，不抛异常。
        val notArray = """{"AppIcon":"$bigInsideString","x":1}"""
        assertSame(notArray, MetadataJsonSanitizer.stripLargeImageArrays(notArray))
        val noColon = """{"AppIcon" ${ints(5_000)}}"""
        assertSame(noColon, MetadataJsonSanitizer.stripLargeImageArrays(noColon))
        val unclosed = """{"AppIcon":[${"1,".repeat(200)}1"""
        assertSame(unclosed, MetadataJsonSanitizer.stripLargeImageArrays(unclosed))

        // 数组里嵌套数组与字符串内的 ] 不会提前结束大数组。
        val nested = """{"AppIcon":[[1,2,3],"含 ] 的字符串 ${"x".repeat(200)}"],"keep":true}"""
        assertEquals("""{"AppIcon":[],"keep":true}""", MetadataJsonSanitizer.stripLargeImageArrays(nested))

        // 同名字段第一次是小数组（保留），第二次是大数组（剥离），后面的字段不丢。
        val two = """{"AppIcon":[1,2],"a":1,"AppIcon":${ints(1_000)},"z":9}"""
        assertEquals("""{"AppIcon":[1,2],"a":1,"AppIcon":[],"z":9}""", MetadataJsonSanitizer.stripLargeImageArrays(two))
    }

    @Test
    fun allFour515And517ExitsStripLargeArraysButAckUnchanged() {
        val (session, _) = encryptedSession()
        val phone = Phone()

        // 基线：小帧的 ACK 原样长这样（校验大帧的 ACK 解出来与之完全一致）。
        val smallMediaAckOut = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, """{"ElapsedTime":1}""".toByteArray()), 100_000)
        val smallMediaAckPlain = String(phone.openControlFrame(smallMediaAckOut.sends(DmsdpChannel.CONTROL).single()))
        assertTrue("MediaDataResp" in smallMediaAckPlain && "100000" in smallMediaAckPlain)

        // 控制通道单条记录有 2 字节长度上限（约 64KB，重组分片由上游完成）：这里用 30KB+ 的大 AppIcon 验证剥离路径。
        val controlMediaRaw = """{"MediaData":{"Name":"歌名A","Artist":"歌手B","AppIcon":${ints(12_000)}}}"""
        assertTrue(controlMediaRaw.toByteArray().size in 1_025..DeviceRecords.MAX_SEND_DATA)
        val mOut = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, controlMediaRaw.toByteArray()), 100_010)
        val mEvent = mOut.filterIsInstance<DmsdpEvent.MediaMetadata>().single()
        assertTrue(mEvent.data.size < 2_000)
        assertEquals("歌名A", JsonCodec.parseObject(String(mEvent.data), "m").getValue("MediaData").jsonObject.getValue("Name").jsonPrimitive.content)
        val mAcks = mOut.sends(DmsdpChannel.CONTROL)
        assertEquals(1, mAcks.size)
        assertEquals(smallMediaAckPlain, String(phone.openControlFrame(mAcks.single())))

        val navRaw = """{"type":"update","navData":{"RoadName":"高新路","NavTurnImage":${ints(4_000)}}}"""
        assertTrue(navRaw.toByteArray().size in 1_025..DeviceRecords.MAX_SEND_DATA)
        val nOut = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 517, navRaw.toByteArray()), 100_020)
        val nEvent = nOut.filterIsInstance<DmsdpEvent.NavigationMetadata>().single()
        assertTrue(nEvent.data.size < 2_000)
        assertEquals("高新路", JsonCodec.parseObject(String(nEvent.data), "n").getValue("navData").jsonObject.getValue("RoadName").jsonPrimitive.content)
        assertTrue(String(phone.openControlFrame(nOut.sends(DmsdpChannel.CONTROL).single())).contains("NavigationDataResp"))

        // 超过 1KB 但没有目标图片字段的正文：原字节不动。
        val filler = "a".repeat(2_000)
        val plainBig = """{"MediaData":{"Name":"$filler"}}"""
        val plainOut = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, plainBig.toByteArray()), 100_030)
        assertContentEquals(plainBig.toByteArray(), plainOut.filterIsInstance<DmsdpEvent.MediaMetadata>().single().data)

        // 独立元数据 TCP 通道上的 515 / 517 两个出口同样剥离，ACK 解密后与原确认一致。
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, """{"cmdId":"5","port":39102}""".toByteArray()), 100_040)
        session.onConnected(DmsdpChannel.METADATA, 100_050)
        val sender = MetadataSocketChannel(Synthetic.KEY)
        // 独立 TCP 帧长度是 4 字节，直接喂 300KB+ 的原始大帧（复刻真机 313KB AppIcon 首帧）。
        val mediaRaw = """{"MediaData":{"Name":"歌名A","Artist":"歌手B","AppIcon":${ints(100_000)}}}"""
        assertTrue(mediaRaw.toByteArray().size > 300_000)
        val tcpM = session.feed(DmsdpChannel.METADATA, sender.encode(515, mediaRaw.toByteArray()), 100_060)
        assertTrue(tcpM.filterIsInstance<DmsdpEvent.MediaMetadata>().single().data.size < 2_000)
        val tcpMAckBytes = tcpM.sends(DmsdpChannel.METADATA).single()
        val tcpMAck = MetadataSocketChannel(Synthetic.KEY).feed(tcpMAckBytes, 0, tcpMAckBytes.size).single()
        assertEquals(515, tcpMAck.type)
        assertEquals("""{"MediaDataResp":{"RespCode":100000}}""", String(tcpMAck.body))

        val tcpN = session.feed(DmsdpChannel.METADATA, sender.encode(517, navRaw.toByteArray()), 100_070)
        assertTrue(tcpN.filterIsInstance<DmsdpEvent.NavigationMetadata>().single().data.size < 2_000)
        val tcpNAckBytes = tcpN.sends(DmsdpChannel.METADATA).single()
        val tcpNAck = MetadataSocketChannel(Synthetic.KEY).feed(tcpNAckBytes, 0, tcpNAckBytes.size).single()
        assertEquals(517, tcpNAck.type)
        assertEquals("""{"NavigationDataResp":{"RespCode":100000}}""", String(tcpNAck.body))

        // 小 515 正文（含小 AppIcon）原样保留字节。
        val smallRaw = """{"MediaData":{"AppIcon":[1,2,3],"Name":"短"}}"""
        val smallOut = session.feed(DmsdpChannel.METADATA, sender.encode(515, smallRaw.toByteArray()), 100_080)
        assertContentEquals(smallRaw.toByteArray(), smallOut.filterIsInstance<DmsdpEvent.MediaMetadata>().single().data)
    }

    @Test
    fun metadataPortAndStateEventsAreEmittedWithoutRetrySpamAndCloseIsIdempotent() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val rawPort = """{"cmdId":"5","port":39102}""".toByteArray()

        val announced = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, rawPort), 100_000)
        assertEquals(39102, announced.filterIsInstance<DmsdpEvent.MetadataPortAnnounced>().single().port)
        assertEquals(1, announced.filterIsInstance<DmsdpAction.Connect>().size)

        // CONNECTING 期间关会话：也必须发 Close(METADATA)，不能只认 OPEN。
        val closingWhileConnecting = session.close()
        assertTrue(closingWhileConnecting.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.METADATA })
        assertTrue(session.close().isEmpty(), "close 幂等")

        // 重新建一个会话验证 OPEN / 断开重试 / 重试期 close 清端口。
        val (s2, _) = encryptedSession()
        val phone2 = Phone()
        val out1 = s2.feed(DmsdpChannel.CONTROL, phone2.encryptedRecord(1, 17, rawPort), 200_000)
        assertEquals(1, out1.filterIsInstance<DmsdpEvent.MetadataPortAnnounced>().size)
        // 同端口重复通告直接忽略，不重复发端口事件。
        assertTrue(s2.feed(DmsdpChannel.CONTROL, phone2.encryptedRecord(1, 17, rawPort), 200_001).isEmpty())

        val connectedOut = s2.onConnected(DmsdpChannel.METADATA, 200_010)
        val up = connectedOut.filterIsInstance<DmsdpEvent.MetadataChannelState>().single()
        assertTrue(up.connected)
        assertEquals(39102, up.port)
        assertTrue(up.detail.isNotBlank())

        val closedOut = s2.onClosed(DmsdpChannel.METADATA, 200_100)
        val down = closedOut.filterIsInstance<DmsdpEvent.MetadataChannelState>().single()
        assertEquals(false, down.connected)
        assertEquals(39102, down.port)
        // 已经回到 IDLE 后再收到重复关闭回调：不重复刷状态事件。
        assertTrue(s2.onClosed(DmsdpChannel.METADATA, 200_101).filterIsInstance<DmsdpEvent.MetadataChannelState>().isEmpty())

        // 3 秒后重试连旧端口，但不重复上报 MetadataPortAnnounced（端口通告时刻不被重试刷新）。
        val retryOut = s2.onTick(203_100)
        assertTrue(retryOut.any { it is DmsdpAction.Connect && it.channel == DmsdpChannel.METADATA && it.port == 39102 })
        assertTrue(retryOut.none { it is DmsdpEvent.MetadataPortAnnounced })

        // CONNECTING（重试中）关会话：清端口并发 Close，之后 tick 不再重连。
        val closeOut = s2.close()
        assertTrue(closeOut.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.METADATA })
        assertTrue(s2.onTick(210_000).isEmpty())
    }
}
