package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class MotionEventParcelTest {
    @Test
    fun encodesClassicParcelWithMillisecondTimestamps() {
        val touch = HiSightInput.Touch(
            HiSightInput.Touch.Action.DOWN,
            listOf(HiSightInput.Point(0, 120, 340)),
            1280,
            650,
        )
        val bytes = MotionEventParcel.encode(touch, downTimeMs = 12345L, eventTimeMs = 12350L)
        assertEquals(72 + 32, bytes.size)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, buf.int) // PARCEL_TOKEN_MOTION_EVENT
        assertEquals(1, buf.int) // pointerCount
        assertEquals(1, buf.int) // sampleCount
        assertEquals(1, buf.int) // deviceId
        assertEquals(0x1002, buf.int) // source touchscreen
        assertEquals(MotionEventParcel.ACTION_DOWN, buf.int)
        repeat(4) { assertEquals(0, buf.int) } // flags/edgeFlags/metaState/buttonState
        assertEquals(0f, buf.float)
        assertEquals(0f, buf.float)
        assertEquals(1f, buf.float)
        assertEquals(1f, buf.float)
        assertEquals(12345L, buf.long) // 毫秒 downTime
        assertEquals(0, buf.int) // pointer id
        assertEquals(1, buf.int) // toolType finger
        assertEquals(12350L, buf.long) // 毫秒 eventTime
        assertEquals(0xFL, buf.long)
        assertEquals(120f, buf.float)
        assertEquals(340f, buf.float)
        assertEquals(1f, buf.float)
        assertEquals(1f, buf.float)
    }

    @Test
    fun upUsesZeroPressure() {
        val touch = HiSightInput.Touch(
            HiSightInput.Touch.Action.UP,
            listOf(HiSightInput.Point(0, 5, 6)),
            1280,
            650,
        )
        val bytes = MotionEventParcel.encode(touch, 100L, 110L)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(56)
        buf.long
        buf.int
        buf.int
        buf.long
        buf.long
        assertEquals(5f, buf.float)
        assertEquals(6f, buf.float)
        assertEquals(0f, buf.float)
        assertEquals(0f, buf.float)
    }

    @Test
    fun pointerIndexGoesIntoHighBits() {
        assertEquals(0x105, MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_DOWN, 1))
        assertEquals(0x206, MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_UP, 2))
    }
}
