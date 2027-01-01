package io.github.gcbond.openhc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalHotspotStateRulesTest {
    @Test
    fun aospAndLegacyOemStateNumbersAreClassifiedCorrectly() {
        // 标准 AOSP 编号 10~14 与部分老 ROM 编号 1~4 两套并存。
        assertTrue(LocalHotspotRules.isApEnabledState(13))
        assertTrue(LocalHotspotRules.isApEnabledState(3))
        assertFalse(LocalHotspotRules.isApEnabledState(14))

        assertTrue(LocalHotspotRules.isApTransitionState(12))
        assertTrue(LocalHotspotRules.isApTransitionState(2))

        // 14 是明确失败（非过渡态），4.4 热点失败后停在 14 不能误判「正在开」而复用。
        assertTrue(LocalHotspotRules.isApFailedState(14))
        assertTrue(LocalHotspotRules.isApFailedState(4))
        assertFalse(LocalHotspotRules.isApTransitionState(14))

        assertTrue(LocalHotspotRules.isApDisabledState(11))
        assertTrue(LocalHotspotRules.isApDisabledState(1))
        assertTrue(LocalHotspotRules.isApDisabledState(10))
        assertFalse(LocalHotspotRules.isApDisabledState(null))
        assertNull(null as Int?)
    }

    @Test
    fun unquotedStripsOnlyPairedOuterQuotes() {
        assertEquals("openhc", LocalHotspotRules.unquoted("\"openhc\""))
        assertEquals("openhc", LocalHotspotRules.unquoted("openhc"))
        assertEquals("", LocalHotspotRules.unquoted("\"\""))
        assertEquals("\"", LocalHotspotRules.unquoted("\""))
        assertNull(LocalHotspotRules.unquoted(null))
    }
}
