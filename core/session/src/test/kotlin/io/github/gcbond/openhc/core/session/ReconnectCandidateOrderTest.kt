package io.github.gcbond.openhc.core.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReconnectCandidateOrderTest {
    @Test
    fun defaultCandidatesPutSixFirstThenSeven() {
        assertContentEquals(
            intArrayOf(6, 7, 8, 9, 10, 11, 12, 5, 13, 14),
            WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS,
        )
    }

    @Test
    fun preferredChannelMovesFirstAndKeepsOthersRelativeOrder() {
        val order = WirelessReceiverSession.reconnectCandidateOrder(7).toList()
        assertEquals(7, order.first())
        assertEquals(listOf(6, 8), order.subList(1, 3), "其余通道保持默认顺序整体后移")
        assertEquals(10, order.size, "不丢也不重复候选通道")
        assertEquals(10, order.toSet().size)
        // 首选本来就是默认第一通道 6 时，结果与默认一致。
        assertEquals(WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS.toList(), WirelessReceiverSession.reconnectCandidateOrder(6).toList())
    }

    @Test
    fun nullOrUnknownPreferredReturnsDefaultCopy() {
        val base = WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS.toList()
        assertEquals(base, WirelessReceiverSession.reconnectCandidateOrder(null).toList())
        assertEquals(base, WirelessReceiverSession.reconnectCandidateOrder(99).toList())
        assertTrue(WirelessReceiverSession.reconnectCandidateOrder(null) !== WirelessReceiverSession.RECONNECT_CANDIDATE_CHANNELS)
    }

    @Test
    fun badChannelsSinkToTailWithoutBeingDropped() {
        val order = WirelessReceiverSession.reconnectCandidateOrder(null, setOf(7, 8)).toList()
        assertEquals(listOf(6, 9, 10, 11, 12, 5, 13, 14, 7, 8), order)

        val withPreferred = WirelessReceiverSession.reconnectCandidateOrder(6, setOf(6, 7)).toList()
        // 首选恰好也在坏名单里：以坏名单为准沉底，不误放第一白等。
        assertEquals(listOf(8, 9, 10, 11, 12, 5, 13, 14, 6, 7), withPreferred)
        assertEquals(10, order.size)
        assertEquals(10, order.toSet().size)
    }
}
