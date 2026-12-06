package io.github.gcbond.openhc.ui

import kotlin.math.min

/**
 * 首页二维码尺寸，单位 dp。
 *
 * 连接码不再单独展示（PIN 已包含在二维码内容中），二维码可以使用全部可用空间；
 * 宽、高和 [MAX_QR] 三者取最小，保证完整显示且不把底部提示挤出面板。
 */
internal object QrPinLayout {
    // 车机屏幕大、人离屏幕远，二维码上限上调，充分利用原来连接码占用的空间。
    const val MAX_QR = 440f

    /** 二维码上下各留的空。 */
    const val QR_MARGIN = 6f

    /** 计算二维码边长；高度不受限时传 [Float.POSITIVE_INFINITY]。 */
    fun plan(width: Float, height: Float): Float {
        val w = width.coerceAtLeast(0f)
        val h = height.coerceAtLeast(0f)
        return min(MAX_QR, min(w, h - QR_MARGIN * 2)).coerceAtLeast(1f)
    }
}
