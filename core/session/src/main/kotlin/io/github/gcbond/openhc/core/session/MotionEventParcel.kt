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
 * 而跨车机平台的 HiCar 输入解析认的是老式布局（token、触点数量、采样数、设备/来源/动作/修饰位、
 * 偏移与精度、毫秒 downTime、各触点 id+toolType、单帧 eventTime 与各触点 X/Y/pressure/size）。
 * 时间戳必须是毫秒（与 `SystemClock.uptimeMillis()` 同量级），传纳秒会被手机当成非法时间直接丢弃。
 */
internal object MotionEventParcel {
    const val MODULE_HICAR = 1L
    const val TYPE_MOTION_EVENT = 4

    private const val PARCEL_TOKEN_MOTION_EVENT = 1
    private const val DEVICE_ID = 1
    private const val SOURCE_TOUCHSCREEN = 0x1002
    private const val TOOL_TYPE_FINGER = 1

    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MOVE = 2
    const val ACTION_POINTER_DOWN = 5
    const val ACTION_POINTER_UP = 6

    /** PointerCoords 的位图按轴号置位：AXIS_X=0、AXIS_Y=1、AXIS_PRESSURE=2、AXIS_SIZE=3。 */
    private const val COORD_AXES_BITS = 0xFL

    /** 10 个 int32 + 4 个 float + 2 个 int64 = 72，外加每触点 8 + 24 字节。 */
    private fun byteCount(pointerCount: Int) = 72 + 32 * pointerCount

    /** [action] 默认取 [HiSightInput.Touch.action] 对应的 DOWN/UP/MOVE；多指抬落由调用方传带索引的 action。 */
    fun encode(
        touch: HiSightInput.Touch,
        downTimeMs: Long,
        eventTimeMs: Long,
        action: Int = when (touch.action) {
            HiSightInput.Touch.Action.DOWN -> ACTION_DOWN
            HiSightInput.Touch.Action.UP -> ACTION_UP
            HiSightInput.Touch.Action.MOVE -> ACTION_MOVE
        },
        points: List<HiSightInput.Point> = touch.points,
    ): ByteArray {
        require(points.isNotEmpty()) { "触摸至少要有一个触点" }
        val pointerCount = points.size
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
        buf.putLong(downTimeMs)
        for (p in points) {
            buf.putInt(p.id)
            buf.putInt(TOOL_TYPE_FINGER)
        }
        buf.putLong(eventTimeMs)
        // 只有本次被抬起的那一个触点（actionIndex 处）pressure/size 归零；其余手指仍在按着，pressure 保持 1。
        val baseAction = action and 0xFF
        val actionIndex = (action ushr 8) and 0xFF
        for ((i, p) in points.withIndex()) {
            val up = baseAction == ACTION_UP || (baseAction == ACTION_POINTER_UP && i == actionIndex)
            buf.putLong(COORD_AXES_BITS)
            buf.putFloat(p.x.toFloat())
            buf.putFloat(p.y.toFloat())
            buf.putFloat(if (up) 0f else 1f)
            buf.putFloat(if (up) 0f else 1f)
        }
        check(buf.remaining() == 0) { "MotionEvent Parcel 长度写偏了" }
        return buf.array()
    }

    /** 多指动作的 action 值：基础动作 + 触点索引 << 8。 */
    fun withPointerIndex(baseAction: Int, index: Int) = baseAction or (index shl 8)
}
