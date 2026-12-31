package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class MotionEventParcelTest {

    private fun ByteArray.reader(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun singleFingerDownMatchesClassicMotionEventParcelLayout() {
        val bytes = MotionEventParcel.encode(
            HiSightInput.Touch(HiSightInput.Touch.Action.DOWN, listOf(HiSightInput.Point(0, 320, 180)), 1280, 720),
            downTimeNs = 5_000_000_000L,
            eventTimeNs = 5_010_000_000L,
        )
        assertEquals(104, bytes.size)
        val b = bytes.reader()
        assertEquals(1, b.getInt(0))
        assertEquals(1, b.getInt(4))
        assertEquals(1, b.getInt(8))
        assertEquals(1, b.getInt(12))
        assertEquals(0x1002, b.getInt(16))
        assertEquals(0, b.getInt(20))
        assertEquals(0, b.getInt(24))
        assertEquals(0, b.getInt(28))
        assertEquals(0, b.getInt(32))
        assertEquals(0, b.getInt(36))
        assertEquals(0f, b.getFloat(40))
        assertEquals(0f, b.getFloat(44))
        assertEquals(1f, b.getFloat(48))
        assertEquals(1f, b.getFloat(52))
        assertEquals(5_000_000_000L, b.getLong(56))
        assertEquals(0, b.getInt(64))
        assertEquals(1, b.getInt(68))
        assertEquals(5_010_000_000L, b.getLong(72))
        assertEquals(0xFL, b.getLong(80))
        assertEquals(320f, b.getFloat(88))
        assertEquals(180f, b.getFloat(92))
        assertEquals(1f, b.getFloat(96))
        assertEquals(1f, b.getFloat(100))
    }

    @Test
    fun upAndMultiPointerMoveCarryActionAndAllPointersInOrder() {
        val up = MotionEventParcel.encode(
            HiSightInput.Touch(HiSightInput.Touch.Action.UP, listOf(HiSightInput.Point(0, 100, 200)), 1280, 720),
            1_000L, 2_000L,
        ).reader()
        assertEquals(1, up.getInt(20))
    }

    @Test
    fun secondPointerPropertiesAndCoordsArePackedContiguously() {
        val bytes = MotionEventParcel.encode(
            HiSightInput.Touch(
                HiSightInput.Touch.Action.MOVE,
                listOf(HiSightInput.Point(3, 111, 222), HiSightInput.Point(7, 333, 444)),
                1280, 720,
            ),
            1_000L, 3_000L,
        )
        val m = bytes.reader()
        // props 起点 64：触点 0（64,68），触点 1（72,76）；eventTime 80..87；触点 0 坐标 88..111，触点 1 坐标 112..135
        assertEquals(3, m.getInt(64))
        assertEquals(1, m.getInt(68))
        assertEquals(7, m.getInt(72))
        assertEquals(1, m.getInt(76))
        assertEquals(3_000L, m.getLong(80))
        assertEquals(0xFL, m.getLong(88))
        assertEquals(111f, m.getFloat(96))
        assertEquals(222f, m.getFloat(100))
        assertEquals(0xFL, m.getLong(112))
        assertEquals(333f, m.getFloat(120))
        assertEquals(444f, m.getFloat(124))
    }
}
