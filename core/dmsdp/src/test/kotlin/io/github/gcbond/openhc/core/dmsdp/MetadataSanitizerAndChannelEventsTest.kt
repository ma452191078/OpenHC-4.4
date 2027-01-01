package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 515/517 图片大数组剥离（ISS-12）与元数据端口/通道状态事件、关闭清理（ISS-08）。数据均为合成值。 */
class MetadataSanitizerAndChannelEventsTest {

    private fun digits(count: Int): String = (0 until count).joinToString(",") { ((it * 37) % 256).toString() }

    private fun mediaPayload(iconInner: String): ByteArray =
        """{"MediaData":{"Name":"如果这就是爱情","Artist":"张靓颖","AlbumName":"我相信","TotalTime":283,"ElapsedTime":27,"Status":2,"AppIcon":[$iconInner]}}"""
            .toByteArray(Charsets.UTF_8)

    private fun navPayload(imageInner: String): ByteArray =
        """{"type":"update","navData":{"NaviTurnMode":"03E7","RoadName":"进入无名道路","ToDistance":230,"NavTurnImage":[$imageInner]}}"""
            .toByteArray(Charsets.UTF_8)

    private fun assertAppIconStripped(json: String) {
        val root = JsonCodec.parseObject(json, "515")
        val media = assertIs<JsonObject>(root["MediaData"])
        assertEquals("如果这就是爱情", (media["Name"] as JsonPrimitive).content)
        assertEquals("张靓颖", (media["Artist"] as JsonPrimitive).content)
        assertEquals("我相信", (media["AlbumName"] as JsonPrimitive).content)
        assertEquals("283", (media["TotalTime"] as JsonPrimitive).content)
        assertEquals("27", (media["ElapsedTime"] as JsonPrimitive).content)
        assertEquals(0, assertIs<JsonArray>(media["AppIcon"]).size)
    }

    @Test
    fun stripsLargeAppIconAndNavTurnImageWithoutTouchingOtherFieldsOrInput() {
        val iconBytes = mediaPayload(digits(75_000))
        assertTrue(iconBytes.size > 250_000, "模拟抓包里的 313KB 级 515 首帧，实际 ${iconBytes.size}")
        val iconCopy = iconBytes.copyOf()
        val strippedIcon = MetadataJsonSanitizer.stripLargeImageArrays(iconBytes)
        assertNotSame(iconBytes, strippedIcon)
        assertContentEquals(iconCopy, iconBytes, "不修改入参数组")
        assertTrue(strippedIcon.size < 2_048, "剥离后应只剩几百字节，实际 ${strippedIcon.size}")
        assertAppIconStripped(String(strippedIcon, Charsets.UTF_8))

        val navBytes = navPayload(digits(12_000))
        val navCopy = navBytes.copyOf()
        val strippedNav = MetadataJsonSanitizer.stripLargeImageArrays(navBytes)
        assertContentEquals(navCopy, navBytes)
        assertTrue(strippedNav.size < 2_048)
        val navObj = JsonCodec.parseObject(String(strippedNav, Charsets.UTF_8), "517")["navData"] as JsonObject
        assertEquals("03E7", (navObj["NaviTurnMode"] as JsonPrimitive).content)
        assertEquals("进入无名道路", (navObj["RoadName"] as JsonPrimitive).content)
        assertEquals("230", (navObj["ToDistance"] as JsonPrimitive).content)
        assertEquals(0, assertIs<JsonArray>(navObj["NavTurnImage"]).size)
    }

    @Test
    fun ignoresKeysInsideStringsAndPreservesSmallArraysAndUnrelatedBytes() {
        val bigInner = digits(100) // 内部长度远超 64 字符
        val tricky = """{"Note":"前文 \"AppIcon\":[$bigInner] ] 后文","StrApp":"AppIcon","AppIcon":[$bigInner],"Arr":[1,2,3]}"""
        val stripped = MetadataJsonSanitizer.stripLargeImageArrays(tricky)
        val root = JsonCodec.parseObject(stripped, "转义用例")
        assertEquals("前文 \"AppIcon\":[$bigInner] ] 后文", (root["Note"] as JsonPrimitive).content, "字符串值里的同名字样不能动")
        assertEquals("AppIcon", (root["StrApp"] as JsonPrimitive).content)
        assertEquals(0, assertIs<JsonArray>(root["AppIcon"]).size)
        assertEquals(listOf("1", "2", "3"), assertIs<JsonArray>(root["Arr"]).map { (it as JsonPrimitive).content })

        // 小于阈值的小数组原样保留，ByteArray 原实例返回。
        val smallInner = (0 until 10).joinToString(",") { it.toString() }
        val small = """{"AppIcon":[$smallInner],"Name":"歌名"}"""
        assertSame(small, MetadataJsonSanitizer.stripLargeImageArrays(small))
        val smallBytes = small.toByteArray(Charsets.UTF_8)
        assertSame(smallBytes, MetadataJsonSanitizer.stripLargeImageArrays(smallBytes))

        // 不含关键字或非 JSON：原实例返回。
        val other = """{"Name":"纯文本","Icon":[]}${"x".repeat(200)}"""
        val otherBytes = other.toByteArray(Charsets.UTF_8)
        assertSame(otherBytes, MetadataJsonSanitizer.stripLargeImageArrays(otherBytes))
        val shortBytes = byteArrayOf(1, 2, 3)
        assertSame(shortBytes, MetadataJsonSanitizer.stripLargeImageArrays(shortBytes))
    }

    @Test
    fun arrayThresholdBoundaryAndTrailingNulPadding() {
        // 内部恰好 64 个字符 -> 剥离；63 个字符 -> 保留。
        val exact64 = "{\"AppIcon\":[${"1".repeat(64)}]}"
        val exact63 = "{\"AppIcon\":[${"1".repeat(63)}]}"
        val stripped64 = JsonCodec.parseObject(MetadataJsonSanitizer.stripLargeImageArrays(exact64), "64")
        assertEquals(0, assertIs<JsonArray>(stripped64["AppIcon"]).size)
        val kept63 = JsonCodec.parseObject(MetadataJsonSanitizer.stripLargeImageArrays(exact63), "63")
        val arr63 = assertIs<JsonArray>(kept63["AppIcon"])
        assertEquals(1, arr63.size)
        assertEquals("1".repeat(63), (arr63[0] as JsonPrimitive).content)

        val withNul = mediaPayload(digits(2_000)) + byteArrayOf(0, 0)
        val strippedNul = MetadataJsonSanitizer.stripLargeImageArrays(withNul)
        assertFalse(strippedNul.last() == 0.toByte(), "发生剥离后末尾 NUL 填充被去掉，得到干净 JSON")
        assertAppIconStripped(String(strippedNul, Charsets.UTF_8))
    }

    @Test
    fun controlChannelStrips515And517WhileKeepingAcksUnchanged() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val raw515 = mediaPayload(digits(2_000))
        assertTrue(raw515.size in 1_025..65_508)

        val out515 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 515, raw515), 100_000)
        val media = out515.filterIsInstance<DmsdpEvent.MediaMetadata>().single()
        assertTrue(media.data.size < 1_000, "事件里的正文已瘦身：${media.data.size} 字节")
        assertAppIconStripped(String(media.data, Charsets.UTF_8))
        val ack515 = out515.sends(DmsdpChannel.CONTROL).single()
        val ack515Text = String(phone.openControlFrame(ack515), Charsets.UTF_8)
        assertTrue("MediaDataResp" in ack515Text && "100000" in ack515Text, ack515Text)

        val raw517 = navPayload(digits(2_000))
        val out517 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 517, raw517), 100_010)
        val nav = out517.filterIsInstance<DmsdpEvent.NavigationMetadata>().single()
        assertTrue(nav.data.size < 1_000)
        val navObj = JsonCodec.parseObject(String(nav.data, Charsets.UTF_8), "517")["navData"] as JsonObject
        assertEquals(0, assertIs<JsonArray>(navObj["NavTurnImage"]).size)
        assertEquals("进入无名道路", (navObj["RoadName"] as JsonPrimitive).content)
        val ack517 = out517.sends(DmsdpChannel.CONTROL).single()
        val ack517Text = String(phone.openControlFrame(ack517), Charsets.UTF_8)
        assertTrue("NavigationDataResp" in ack517Text && "100000" in ack517Text, ack517Text)
    }

    @Test
    fun metadataSocketChannelAnnouncesStateStripsFramesAndCleansUpOnClose() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val rawPort = """{"cmdId":"5","port":42095}""".toByteArray()

        val announced = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, rawPort), 100_000)
        assertEquals(42095, announced.filterIsInstance<DmsdpEvent.MetadataPortAnnounced>().single().port)
        val connect = announced.filterIsInstance<DmsdpAction.Connect>().single()
        assertEquals(DmsdpChannel.METADATA, connect.channel)
        assertEquals(42095, connect.port)

        // 同一端口重复通告忽略。
        assertTrue(session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, rawPort), 100_005).isEmpty())

        val opened = session.onConnected(DmsdpChannel.METADATA, 100_010)
        val upState = opened.filterIsInstance<DmsdpEvent.MetadataChannelState>().single()
        assertTrue(upState.connected)
        assertEquals(42095, upState.port)

        val sender = MetadataSocketChannel(Synthetic.KEY)
        val bigMedia = mediaPayload(digits(75_000))
        val mOut = session.feed(DmsdpChannel.METADATA, sender.encode(515, bigMedia), 100_020)
        val mediaEvent = mOut.filterIsInstance<DmsdpEvent.MediaMetadata>().single()
        assertAppIconStripped(String(mediaEvent.data, Charsets.UTF_8))
        assertTrue(mediaEvent.data.size < 2_048)
        val mediaAckBytes = mOut.sends(DmsdpChannel.METADATA).single()
        val decodedMediaAck = MetadataSocketChannel(Synthetic.KEY).feed(mediaAckBytes, 0, mediaAckBytes.size).single()
        assertEquals(515, decodedMediaAck.type)
        assertTrue("MediaDataResp" in String(decodedMediaAck.body) && "100000" in String(decodedMediaAck.body))

        val nOut = session.feed(DmsdpChannel.METADATA, sender.encode(517, navPayload(digits(5_000))), 100_030)
        assertEquals(1, nOut.filterIsInstance<DmsdpEvent.NavigationMetadata>().size)
        val navAckBytes = nOut.sends(DmsdpChannel.METADATA).single()
        val decodedNavAck = MetadataSocketChannel(Synthetic.KEY).feed(navAckBytes, 0, navAckBytes.size).single()
        assertEquals(517, decodedNavAck.type)

        // 对端断开 -> 发出 disconnected 状态并安排 3 秒重试（重试不重复刷 MetadataPortAnnounced）。
        val closed = session.onClosed(DmsdpChannel.METADATA, 200_000)
        val downState = closed.filterIsInstance<DmsdpEvent.MetadataChannelState>().single()
        assertFalse(downState.connected)
        assertEquals(42095, downState.port)
        val retry = session.onTick(203_000).filterIsInstance<DmsdpAction.Connect>().single()
        assertEquals(42095, retry.port)

        // 重试连接失败后回到 IDLE 但仍记着端口：close() 也必须显式发出 Close(METADATA) 并清空端口，防止残留重试。
        session.onClosed(DmsdpChannel.METADATA, 204_000)
        val closeOut = session.close()
        assertTrue(closeOut.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.METADATA })
        assertTrue(session.onTick(300_000).isEmpty())
        assertTrue(session.close().isEmpty(), "重复 close 幂等")
    }

    @Test
    fun badMetadataFrameReportsChannelDownOnceWithoutDuplicateOnSocketClose() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, """{"cmdId":"5","port":42095}""".toByteArray()), 100_000)
        session.onConnected(DmsdpChannel.METADATA, 100_010)

        val bad = session.feed(DmsdpChannel.METADATA, byteArrayOf(0, 0, 0, 2, 0, 0, 0, 1, 0), 100_020)
        assertTrue(bad.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.METADATA })
        val down = bad.filterIsInstance<DmsdpEvent.MetadataChannelState>()
        assertEquals(1, down.size)
        assertFalse(down.single().connected)

        val closedLater = session.onClosed(DmsdpChannel.METADATA, 100_050)
        assertTrue(closedLater.filterIsInstance<DmsdpEvent.MetadataChannelState>().isEmpty(), "解析失败已报过一次断开，随后 socket 关闭不重复刷")
        assertTrue(session.isEncrypted, "元数据异常不影响 DMSDP 控制通道")
    }
}
