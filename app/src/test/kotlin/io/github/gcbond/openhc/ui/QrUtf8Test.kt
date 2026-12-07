package io.github.gcbond.openhc.ui

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 二维码必须显式使用 UTF-8，避免 ZXing 默认 ISO-8859-1 损坏中文车名。 */
class QrUtf8Test {

    @Test
    fun chineseVehicleNameSurvivesQrRoundTrip() {
        val content = "hicar://car/connect?devicename=我的比亚迪宋PLUS&mac=0A:1B:2C:3D:4E:5F&pin=123456"
        val matrix = assertNotNull(QrBitmap.encodeMatrix(content, 720))
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val source = RGBLuminanceSource(matrix.width, matrix.height, pixels)
        val decoded = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(source)),
            mapOf(DecodeHintType.CHARACTER_SET to "UTF-8"),
        )
        assertEquals(content, decoded.text)
    }
}
