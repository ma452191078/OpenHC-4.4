package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把触摸编码成官方车机 HiCar SDK `DMSDPAdapter.sendHiSightMotionEvent` 发给手机的字节：
 * 通过 `sendData(module = 1, device = null, type = 4, bytes)` 走 DMSDP 加密控制通道的 `$` 设备记录。
 *
 * 负载是经典 `MotionEvent` Parcel（纯小端、手工拼，不调用车机 4.4 的 `writeToParcel`）：
 * 安卓 10 起系统原生 Parcel 中间插入了 `displayId/actionButton/classification` 字段，
 * 而跨车机平台的 HiCar 输入解析认的是老式布局（token、数量、设备/来源/动作/修饰位、偏移与精度、
 * 纳秒 downTime、各触点 id+toolType、单帧 eventTime 与各触点 X/Y/pressure/size）。
 */
internal object MotionEventParcel {
    const val MODULE_HICAR = 1L
    const val TYPE_MOTION_EVENT = 4

    private const val PARCEL_TOKEN_MOTION_EVENT = 1
    private const val DEVICE_ID = 1
    private const val SOURCE_TOUCHSCREEN = 0x1002
    private const val TOOL_TYPE_FINGER = 1

    /** PointerCoords 的位图按轴号置位：AXIS_X=0、AXIS_Y=1、AXIS_PRESSURE=2、AXIS_SIZE=3。 */
    private const val COORD_AXES_BITS = 0xFL

    /** 1 字节数 + 10 个 int32 + 4 个 float + 2 个 int64 = 72，外加每触点 8 + 24 字节。 */
    private fun byteCount(pointerCount: Int) = 72 + 32 * pointerCount

    fun encode(touch: HiSightInput.Touch, downTimeNs: Long, eventTimeNs: Long): ByteArray {
        require(touch.points.isNotEmpty()) { "触摸至少要有一个触点" }
        val action = when (touch.action) {
            HiSightInput.Touch.Action.DOWN -> 0
            HiSightInput.Touch.Action.UP -> 1
            HiSightInput.Touch.Action.MOVE -> 2
        }
        val pointerCount = touch.points.size
        val buf = ByteBuffer.allocate(byteCount(pointerCount)).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(PARCEL_TOKEN_MOTION_EVENT)
        buf.putInt(pointerCount)
        buf.putInt(1)
        buf.putInt(DEVICE_ID)
        buf.putInt(SOURCE_TOUCHSCREEN)
        buf.putInt(action)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0)
        buf.putFloat(0f)
        buf.putFloat(0f)
        buf.putFloat(1f)
        buf.putFloat(1f)
        buf.putLong(downTimeNs)
        for (p in touch.points) {
            buf.putInt(p.id)
            buf.putInt(TOOL_TYPE_FINGER)
        }
        buf.putLong(eventTimeNs)
        for (p in touch.points) {
            buf.putLong(COORD_AXES_BITS)
            buf.putFloat(p.x.toFloat())
            buf.putFloat(p.y.toFloat())
            buf.putFloat(1f)
            buf.putFloat(1f)
        }
        check(buf.remaining() == 0) { "MotionEvent Parcel 长度写偏了" }
        return buf.array()
    }
}
