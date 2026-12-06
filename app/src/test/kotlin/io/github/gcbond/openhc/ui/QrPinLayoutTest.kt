package io.github.gcbond.openhc.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 首页二维码尺寸：始终取宽、高中的较小值，不出现负数或无限尺寸。 */
class QrPinLayoutTest {

    @Test
    fun wideCardUsesAvailableHeight() {
        // 横屏车机两栏的左卡片（约 686dp × 386dp），扣除上下留白后二维码可达 374dp。
        assertEquals(374f, QrPinLayout.plan(width = 686f, height = 386f))
    }

    @Test
    fun shortCardUsesAllHeightWithoutReservingPinSpace() {
        assertEquals(108f, QrPinLayout.plan(width = 600f, height = 120f))
    }

    @Test
    fun narrowCardLimitsQrToWidth() {
        assertEquals(200f, QrPinLayout.plan(width = 200f, height = 600f))
    }

    @Test
    fun unboundedHeightUsesWidthAndCap() {
        assertEquals(QrPinLayout.MAX_QR, QrPinLayout.plan(width = 1000f, height = Float.POSITIVE_INFINITY))
    }

    @Test
    fun degenerateSpaceNeverGoesNegative() {
        for ((w, h) in listOf(0f to 0f, -5f to 10f, 10f to -5f, 1f to 1f)) {
            val qr = QrPinLayout.plan(w, h)
            assertTrue(qr >= 1f && qr.isFinite(), "$w x $h -> $qr")
        }
    }
}
