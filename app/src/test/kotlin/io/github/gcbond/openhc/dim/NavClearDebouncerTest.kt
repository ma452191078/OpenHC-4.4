package io.github.gcbond.openhc.dim

import io.github.gcbond.openhc.dim.NavClearDebouncer.Action
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NavClearDebouncerTest {

    @Test
    fun removeSchedulesClearWithoutClearingImmediately() {
        val debouncer = NavClearDebouncer()
        debouncer.onUpdate()

        val actions = debouncer.onRemove()
        assertEquals(listOf(Action.SCHEDULE_CLEAR), actions)
        assertTrue(debouncer.clearPending)
        assertTrue(debouncer.navigationActive, "去抖窗口内卡片应保持显示，不能先清")
    }

    @Test
    fun updateWithinWindowCancelsPendingClearAndLateCallbackDoesNothing() {
        val debouncer = NavClearDebouncer()
        debouncer.onUpdate()
        debouncer.onRemove()

        // 模拟 remove 后 300ms 内又收到有效 update。
        assertEquals(listOf(Action.CANCEL_CLEAR), debouncer.onUpdate())
        assertFalse(debouncer.clearPending)
        assertTrue(debouncer.navigationActive)

        // 即使被取消的旧 Handler 任务迟到触发，也不能再清卡。
        assertTrue(debouncer.onDelayedClear().isEmpty())
        assertTrue(debouncer.navigationActive)
    }

    @Test
    fun delayedTimeoutClearsExactlyOnce() {
        val debouncer = NavClearDebouncer()
        debouncer.onUpdate()
        debouncer.onRemove()

        assertEquals(listOf(Action.CLEAR_NOW), debouncer.onDelayedClear())
        assertFalse(debouncer.clearPending)
        assertFalse(debouncer.navigationActive)

        assertTrue(debouncer.onDelayedClear().isEmpty(), "第二次触发不能再清一次")
    }

    @Test
    fun repeatedRemoveDoesNotStackOrReschedule() {
        val debouncer = NavClearDebouncer()
        debouncer.onUpdate()
        assertEquals(listOf(Action.SCHEDULE_CLEAR), debouncer.onRemove())
        assertTrue(debouncer.onRemove().isEmpty(), "重复 remove 不应叠加任务")
        assertTrue(debouncer.clearPending)
        assertTrue(debouncer.navigationActive)

        // 清完之后再来 remove 也不需要再清。
        debouncer.onDelayedClear()
        assertTrue(debouncer.onRemove().isEmpty(), "无卡片时 remove 不应再发清卡")
    }

    @Test
    fun connectionEndedCancelsPendingAndClearsImmediately() {
        val debouncer = NavClearDebouncer()
        debouncer.onUpdate()
        debouncer.onRemove()

        assertEquals(listOf(Action.CANCEL_CLEAR, Action.CLEAR_NOW), debouncer.onConnectionEnded())
        assertFalse(debouncer.clearPending)
        assertFalse(debouncer.navigationActive)
        assertTrue(debouncer.onDelayedClear().isEmpty(), "旧连接遗留任务不能在下一连接清卡")
    }

    @Test
    fun idleTimeoutAndCapabilityAlsoResetPendingAndActiveState() {
        val idle = NavClearDebouncer()
        idle.onUpdate()
        idle.onRemove()
        assertEquals(listOf(Action.CANCEL_CLEAR, Action.CLEAR_NOW), idle.onIdleTimeout())
        assertFalse(idle.clearPending)
        assertFalse(idle.navigationActive)

        val cap = NavClearDebouncer()
        cap.onUpdate()
        cap.onRemove()
        assertEquals(listOf(Action.CANCEL_CLEAR, Action.CLEAR_NOW), cap.onCapability())

        // 没有挂起清卡但有卡片在显示：能力变化直接清卡。
        val capActive = NavClearDebouncer()
        capActive.onUpdate()
        assertEquals(listOf(Action.CLEAR_NOW), capActive.onCapability())
        // 本来就空闲：不产生多余清卡动作。
        assertTrue(capActive.onCapability().isEmpty())
    }

    @Test
    fun debounceDelayFallsInside300To500msSpec() {
        assertEquals(400L, NavClearDebouncer.DEBOUNCE_DELAY_MS)
    }
}
