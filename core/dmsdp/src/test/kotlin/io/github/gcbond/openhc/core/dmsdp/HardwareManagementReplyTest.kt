package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardwareManagementReplyTest {
    @Test
    fun outcomeEqualityAndHashContract() {
        // 与原 data class 一致：Pair 中的 ByteArray 按引用比较，保持相同契约不做语义漂移。
        val pair = "1" to byteArrayOf(1, 2)
        val a = HardwareManagementReply.Outcome(pair, true)
        val b = HardwareManagementReply.Outcome(pair, true)
        val otherFlag = HardwareManagementReply.Outcome(pair, false)
        val empty = HardwareManagementReply.Outcome(null, false)

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a.hashCode(), (31 * pair.hashCode()) + 1231)
        assertEquals(empty, HardwareManagementReply.Outcome(null, false))
        assertEquals(empty.hashCode(), HardwareManagementReply.Outcome(null, false).hashCode())
        assertNotEquals(a, otherFlag)
        assertNotEquals(HardwareManagementReply.Outcome(null, true), empty)
    }

    @Test
    fun featureAndNetworkQueriesReplyOncePerSession() {
        val reply = HardwareManagementReply("192.168.1.10", "192.168.1.11", "0004051B")

        val feature = reply.handle(byteArrayOf(0x31))
        assertTrue(feature.recognized)
        val featureBody = String(assertNotNull(feature.reply).second, Charsets.UTF_8)
        assertEquals("1", feature.reply!!.first)
        assertTrue(featureBody.contains("\"cmdId\":\"1\""), featureBody)
        assertEquals(HardwareManagementReply.Outcome(null, true), reply.handle(byteArrayOf(0x31)))

        val network = reply.handle("""{"cmdId":"2","version":"2.0"}""".toByteArray(Charsets.UTF_8))
        assertTrue(network.recognized)
        val netBody = String(assertNotNull(network.reply).second, Charsets.UTF_8)
        assertEquals("2", network.reply!!.first)
        assertTrue(netBody.contains("192.168.1.10") && netBody.contains("192.168.1.11"), netBody)
        assertEquals(HardwareManagementReply.Outcome(null, true), reply.handle("""{"cmdId":"2"}""".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun unknownOrMalformedCommandsAreUnrecognized() {
        val reply = HardwareManagementReply("10.0.0.2", "10.0.0.1", "model")

        val unknown = reply.handle("""{"cmdId":"3"}""".toByteArray(Charsets.UTF_8))
        assertFalse(unknown.recognized)
        assertNull(unknown.reply)

        val singleByte = reply.handle(byteArrayOf(0x39))
        assertFalse(singleByte.recognized)
        assertNull(singleByte.reply)

        val empty = reply.handle(byteArrayOf(0))
        assertFalse(empty.recognized)
        assertNull(empty.reply)
    }
}
