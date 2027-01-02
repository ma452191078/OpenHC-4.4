package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WirelessPreferencesRfcommBadChannelsTest {

    @Test
    fun parseFiltersIllegalEntriesAndIgnoresGarbage() {
        val parsed = WirelessPreferences.parseRfcommBadChannels(setOf("7", "6", "0", "31", "-1", "abc", " 8 "))
        assertEquals(setOf(6, 7), parsed)
        assertTrue(WirelessPreferences.parseRfcommBadChannels(null).isEmpty())
        assertTrue(WirelessPreferences.parseRfcommBadChannels(emptySet()).isEmpty())
    }

    @Test
    fun encodeProducesSortedStableStringsWithinRange() {
        assertEquals(listOf("6", "7", "8"), WirelessPreferences.encodeRfcommBadChannels(setOf(8, 6, 7, 0, 99)).toList())
        assertEquals(setOf(6, 7), WirelessPreferences.parseRfcommBadChannels(
            WirelessPreferences.encodeRfcommBadChannels(setOf(7, 6)),
        ))
    }

    @Test
    fun successRemovesOnlyThatChannelFromBadSet() {
        assertEquals(setOf(8), WirelessPreferences.badChannelsAfterSuccess(setOf(7, 8), 7))
        assertTrue(WirelessPreferences.badChannelsAfterSuccess(emptySet(), 6).isEmpty())
        // 另一个坏通道 8 不会因为通道 7 成功就被误清。
        assertEquals(setOf(7, 8), WirelessPreferences.badChannelsAfterSuccess(setOf(7, 8), 6))
    }

    @Test
    fun unresponsiveAddsChannelAndKeepsOthers() {
        assertEquals(setOf(7), WirelessPreferences.badChannelsAfterUnresponsive(emptySet(), 7))
        assertEquals(setOf(6, 7), WirelessPreferences.badChannelsAfterUnresponsive(setOf(7), 6))
        assertEquals(setOf(7), WirelessPreferences.badChannelsAfterUnresponsive(setOf(7), 99))
    }
}
