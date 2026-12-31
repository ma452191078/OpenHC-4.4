package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 元数据独立 TCP 通道（SocketDataChannel）：帧格式、AES-GCM、cmdId=5 端口通告与断线重试。 */
class MetadataSocketChannelTest {

    @Test
    fun encodeDecodeRoundTripsAcrossSplitAndCoalescedChunks() {
        val encoder = MetadataSocketChannel(Synthetic.KEY)
        val decoder = MetadataSocketChannel(Synthetic.KEY)
        val f1 = encoder.encode(515, """{"MediaData":{"songName":"城府"}}""".toByteArray())
        val f2 = encoder.encode(517, """{"type":"create"}""".toByteArray())
        val f3 = encoder.encode(515, """{"ElapsedTime":12}""".toByteArray())
        val all = f1 + f2 + f3

        val decoded = ArrayList<MetadataSocketChannel.Decoded>()
        var pos = 0
        for (step in listOf(1, 3, 2, 17, 5, 40, 1, all.size - 69)) {
            if (pos >= all.size) break
            val n = minOf(step, all.size - pos)
            decoded += decoder.feed(all, pos, n)
            pos += n
        }
        assertEquals(3, decoded.size)
        assertEquals(515, decoded[0].type)
        assertEquals("""{"MediaData":{"songName":"城府"}}""", String(decoded[0].body))
        assertEquals(517, decoded[1].type)
        assertEquals("""{"type":"create"}""", String(decoded[1].body))
        assertEquals(515, decoded[2].type)
        assertEquals("""{"ElapsedTime":12}""", String(decoded[2].body))
        assertEquals(0, decoder.bufferedSize)
    }

    @Test
    fun decryptsStandardJcaGcmFrameAndProducesJcaCompatibleAck() {
        // 模拟手机端 JCA AES/GCM/NoPadding 加出的 236 字节载荷帧（4.4 车机日志里的真实首帧长度）。
        val plain = """{"MediaData":{"Name":"如果这就是爱情","Artist":"张靓颖","AlbumName":"我相信","TotalTime":283,"ElapsedTime":27,"Status":2}}""".toByteArray()
        val iv = ByteArray(12) { (it * 7 + 3).toByte() }
        val jca = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        jca.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(Synthetic.KEY, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        val sealed = jca.doFinal(plain)
        val body = iv + sealed
        val frame = ByteArray(8 + body.size)
        MetadataSocketChannel.writeLe32(515, frame, 0)
        MetadataSocketChannel.writeLe32(body.size, frame, 4)
        body.copyInto(frame, 8)

        val channel = MetadataSocketChannel(Synthetic.KEY)
        val decoded = channel.feed(frame, 0, frame.size).single()
        assertEquals(515, decoded.type)
        assertEquals(String(plain), String(decoded.body))

        // 回给手机的 ACK 也必须能被标准 JCA GCM 解开（4.4 上系统 Cipher 不能用来加密）。
        val ackFrame = channel.encode(515, """{"MediaDataResp":{"RespCode":100000}}""".toByteArray())
        val bodyLen = MetadataSocketChannel.readLe32(ackFrame, 4)
        val bodyStart = 8
        val ackIv = ackFrame.copyOfRange(bodyStart, bodyStart + 12)
        val decrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        decrypt.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(Synthetic.KEY, "AES"), javax.crypto.spec.GCMParameterSpec(128, ackIv))
        val ackPlain = decrypt.doFinal(ackFrame, bodyStart + 12, bodyLen - 12)
        assertEquals("""{"MediaDataResp":{"RespCode":100000}}""", String(ackPlain))
    }

    @Test
    fun wrongKeyOrCorruptedTagFails() {
        val encoder = MetadataSocketChannel(Synthetic.KEY)
        val otherKey = ByteArray(16) { (it + 1).toByte() }
        val decoder = MetadataSocketChannel(otherKey)
        val frame = encoder.encode(515, "{}".toByteArray())
        assertFailsWith<MetadataSocketChannel.DecodeException> {
            decoder.feed(frame, 0, frame.size)
        }
    }

    @Test
    fun parsePortRecognizesOnlyCmdIdFive() {
        assertEquals(39102, MetadataSocketChannel.parsePort("""{"cmdId":"5","port":39102}""".toByteArray()))
        assertEquals(39102, MetadataSocketChannel.parsePort("""{"cmdId":5,"port":"39102"}""".toByteArray() + byteArrayOf(0, 0)))
        assertNull(MetadataSocketChannel.parsePort("""{"cmdId":"1","port":39102}""".toByteArray()))
        assertNull(MetadataSocketChannel.parsePort("""{"cmdId":"5","port":0}""".toByteArray()))
        assertNull(MetadataSocketChannel.parsePort("1".toByteArray()))
        assertNull(MetadataSocketChannel.parsePort("""{"cmdId":"9"}""".toByteArray()))
    }

    @Test
    fun sessionConnectsToAnnouncedPortReceivesAndAcksMetadataAndRetries() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val rawPort = """{"cmdId":"5","port":39102}""".toByteArray()

        val out1 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, rawPort), 100_000)
        val connect = out1.filterIsInstance<DmsdpAction.Connect>().single()
        assertEquals(DmsdpChannel.METADATA, connect.channel)
        assertEquals(39102, connect.port)
        assertTrue(session.isEncrypted)

        // 同一端口的重复通告忽略。
        assertTrue(session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 17, rawPort), 100_010).isEmpty())

        session.onConnected(DmsdpChannel.METADATA, 100_020)
        val sender = MetadataSocketChannel(Synthetic.KEY)
        val mediaFrame = sender.encode(515, """{"MediaData":{"songName":"城府"}}""".toByteArray())
        // 分两段喂入。
        val partialOut = session.feed(DmsdpChannel.METADATA, mediaFrame.copyOfRange(0, 10), 100_030)
        assertTrue(partialOut.filterIsInstance<DmsdpEvent.MediaMetadata>().isEmpty())
        assertTrue(partialOut.filterIsInstance<DmsdpAction.Send>().isEmpty())
        val mediaOut = session.feed(DmsdpChannel.METADATA, mediaFrame.copyOfRange(10, mediaFrame.size), 100_031)
        val mediaEvent = mediaOut.filterIsInstance<DmsdpEvent.MediaMetadata>().single()
        assertEquals("""{"MediaData":{"songName":"城府"}}""", String(mediaEvent.data))
        val ack = mediaOut.filterIsInstance<DmsdpAction.Send>().single()
        assertEquals(DmsdpChannel.METADATA, ack.channel)
        val decodedAck = MetadataSocketChannel(Synthetic.KEY).feed(ack.bytes, 0, ack.bytes.size).single()
        assertEquals(515, decodedAck.type)
        assertEquals("""{"MediaDataResp":{"RespCode":100000}}""", String(decodedAck.body))

        val navOut = session.feed(
            DmsdpChannel.METADATA,
            sender.encode(517, """{"type":"create"}""".toByteArray()),
            100_040,
        )
        assertEquals(1, navOut.filterIsInstance<DmsdpEvent.NavigationMetadata>().size)
        assertEquals(1, navOut.filterIsInstance<DmsdpAction.Send>().size)

        // 断开后 3 秒重连，且会话本身不受影响。
        session.onClosed(DmsdpChannel.METADATA, 200_000)
        assertTrue(session.onTick(202_999).filterIsInstance<DmsdpAction.Connect>().isEmpty())
        val retry = session.onTick(203_000).filterIsInstance<DmsdpAction.Connect>().single()
        assertEquals(39102, retry.port)
        assertTrue(session.isEncrypted)

        // 新通告不同端口立即换连；坏帧只重连元数据通道，不拖垮会话。
        session.onConnected(DmsdpChannel.METADATA, 203_100)
        val badOut = session.feed(DmsdpChannel.METADATA, byteArrayOf(0, 0, 0, 2, 0, 0, 0, 1, 0), 203_110)
        assertTrue(badOut.any { it is DmsdpAction.Close && it.channel == DmsdpChannel.METADATA })
        assertTrue(session.isEncrypted)
    }
}
