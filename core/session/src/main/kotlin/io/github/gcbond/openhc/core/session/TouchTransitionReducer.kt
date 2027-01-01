package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.HiSightInput

/**
 * 多指触摸快照 → 标准 Android MotionEvent 动作序列的纯状态机（无 I/O、不依赖 Android 类）。
 *
 * 输入是上一帧车机侧按下的触点列表 [previous] 与当前触摸快照 [touch]，输出有序 [Motion] 序列和下一帧状态
 * [Transition.nextPoints]。保证每个事件都从前一个事件的状态合法到达：
 * - `ACTION_UP` 只含 1 个触点；`ACTION_POINTER_UP` 的 actionIndex 指向被抬起的手指，且执行后该手指从状态移除；
 * - `ACTION_POINTER_DOWN` 的 actionIndex 指向新按下的手指，且该手指已包含在事件的触点列表里；
 * - 先补新增再补移除，保证同帧完全换指（旧全抬新全按）也不会在中间出现「POINTER_UP 后 0 个触点」的非法状态；
 * - 结构变化后补一次最终 `MOVE`，确保当前快照里所有剩余触点的坐标都已应用到手机。
 */
internal class TouchTransitionReducer {

    /** 一帧中的一个 MotionEvent：action 含 pointer index 高 8 位；points 是该事件携带的全部触点。 */
    class Motion(val action: Int, val points: List<HiSightInput.Point>) {
        val baseAction: Int get() = action and 0xFF
        val actionIndex: Int get() = (action ushr 8) and 0xFF

        override fun equals(other: Any?): Boolean =
            this === other || (other is Motion && action == other.action && points == other.points)

        // 显式实现 Int 哈希，避免 data class 生成 Android API 24 才有的 Integer.hashCode(int)。
        override fun hashCode(): Int = 31 * action + points.hashCode()

        override fun toString(): String = "Motion(action=$action, points=${points.size})"
    }

    data class Transition(val motions: List<Motion>, val nextPoints: List<HiSightInput.Point>)

    fun reduce(previous: List<HiSightInput.Point>, touch: HiSightInput.Touch): Transition {
        val prev = previous.distinctBy { it.id }
        val cur = touch.points.distinctBy { it.id }
        return when (touch.action) {
            HiSightInput.Touch.Action.DOWN -> down(prev, cur)
            HiSightInput.Touch.Action.MOVE -> move(prev, cur)
            HiSightInput.Touch.Action.UP -> up(prev)
        }
    }

    /** 会话断开等收尾时生成释放剩余触点的动作序列（不发多余 UP）。 */
    fun release(points: List<HiSightInput.Point>): List<Motion> {
        val working = points.distinctBy { it.id }.toMutableList()
        if (working.isEmpty()) return emptyList()
        return releaseFrom(working)
    }

    private fun down(prev: List<HiSightInput.Point>, cur: List<HiSightInput.Point>): Transition {
        val motions = ArrayList<Motion>()
        if (prev.isNotEmpty()) {
            // 调用方未按契约发 DOWN（前一组手势还按着）：先补抬起旧触点，再开始新按下，避免手机残留旧触点。
            motions += release(prev)
        }
        if (cur.isEmpty()) return Transition(motions, emptyList())
        val working = mutableListOf(cur.first())
        motions += Motion(MotionEventParcel.ACTION_DOWN, listOf(cur.first()))
        for (p in cur.drop(1)) {
            working += p
            motions += Motion(MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_DOWN, working.lastIndex), working.toList())
        }
        return Transition(motions, cur.toList())
    }

    private fun move(prev: List<HiSightInput.Point>, cur: List<HiSightInput.Point>): Transition {
        // 快照里一根手指都不剩：按整组手势收尾处理，不让触点卡在按下状态。
        if (cur.isEmpty()) return up(prev)
        // 车机侧没有按下的触点时收到 MOVE（例如上一帧被丢弃）：自愈为一次完整按下，手机端才不会拒收后续 UP。
        if (prev.isEmpty()) return down(emptyList(), cur)

        val prevIds = prev.mapTo(HashSet()) { it.id }
        val curIds = cur.mapTo(HashSet()) { it.id }
        val added = cur.filter { it.id !in prevIds }
        val removed = prev.filter { it.id !in curIds }

        if (added.isEmpty() && removed.isEmpty()) {
            return Transition(listOf(Motion(MotionEventParcel.ACTION_MOVE, cur.toList())), cur.toList())
        }

        // 用 prev 的顺序保持未变手指的位置稳定，同时刷新为当前坐标。
        val working = prev.map { old -> cur.firstOrNull { it.id == old.id } ?: old }.toMutableList()
        val motions = ArrayList<Motion>()
        for (p in added) {
            working += p
            motions += Motion(MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_DOWN, working.lastIndex), working.toList())
        }
        for (p in removed) {
            val idx = working.indexOfFirst { it.id == p.id }
            if (idx >= 0) {
                motions += Motion(MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_UP, idx), working.toList())
                working.removeAt(idx)
            }
        }
        // working 里剩余的就是 cur 的所有触点（id 相同），统一以 cur 的顺序和最新坐标补最终 MOVE。
        motions += Motion(MotionEventParcel.ACTION_MOVE, cur.toList())
        return Transition(motions, cur.toList())
    }

    private fun up(prev: List<HiSightInput.Point>): Transition = Transition(release(prev), emptyList())

    private fun releaseFrom(working: MutableList<HiSightInput.Point>): List<Motion> {
        val motions = ArrayList<Motion>()
        while (working.size > 1) {
            val idx = working.lastIndex
            motions += Motion(MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_UP, idx), working.toList())
            working.removeAt(idx)
        }
        motions += Motion(MotionEventParcel.ACTION_UP, listOf(working.first()))
        return motions
    }
}
