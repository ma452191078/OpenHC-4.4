package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TouchTransitionReducerTest {
    private val reducer = TouchTransitionReducer()

    private fun pts(vararg ids: Int) = ids.map { HiSightInput.Point(it, 100 + it * 10, 200 + it * 10) }
    private fun touch(action: HiSightInput.Touch.Action, vararg ids: Int) = HiSightInput.Touch(action, pts(*ids), 1280, 720)

    /** 逐条回放动作序列，断言每一步都是合法的 MotionEvent 状态迁移，返回结束时手机侧按下的触点 id。 */
    private fun replay(previousIds: List<Int>, motions: List<TouchTransitionReducer.Motion>): List<Int> {
        val sim = previousIds.toMutableList()
        for (m in motions) {
            assertTrue(m.points.isNotEmpty(), "事件触点列表不能为空")
            assertEquals(m.points.map { it.id }.toSet().size, m.points.size, "触点 id 不得重复")
            assertEquals(72 + 32 * m.points.size, MotionEventParcel.encode(
                HiSightInput.Touch(HiSightInput.Touch.Action.MOVE, m.points, 1280, 720),
                1000L, 1010L, m.action, m.points,
            ).size)
            when (m.baseAction) {
                MotionEventParcel.ACTION_DOWN -> {
                    assertTrue(sim.isEmpty(), "DOWN 前必须无按下的触点")
                    assertEquals(0, m.actionIndex)
                    assertEquals(1, m.points.size)
                    sim.add(m.points[0].id)
                }
                MotionEventParcel.ACTION_POINTER_DOWN -> {
                    assertTrue(m.actionIndex in m.points.indices, "POINTER_DOWN index 越界")
                    val addedId = m.points[m.actionIndex].id
                    assertTrue(addedId !in sim, "POINTER_DOWN 的 id 不能已在按下集合里")
                    sim.add(m.actionIndex, addedId)
                    assertEquals(sim, m.points.map { it.id }, "POINTER_DOWN 事件列表应与按下后状态一致")
                }
                MotionEventParcel.ACTION_POINTER_UP -> {
                    assertTrue(sim.size >= 2, "POINTER_UP 不能用于最后一个触点")
                    assertTrue(m.actionIndex in m.points.indices, "POINTER_UP index 越界")
                    assertEquals(sim, m.points.map { it.id }, "POINTER_UP 抬起前事件列表应与当前状态一致")
                    sim.removeAt(m.actionIndex)
                }
                MotionEventParcel.ACTION_MOVE -> {
                    assertEquals(sim.toSet(), m.points.map { it.id }.toSet(), "MOVE 前后触点集合必须一致")
                    sim.clear()
                    sim.addAll(m.points.map { it.id })
                }
                MotionEventParcel.ACTION_UP -> {
                    assertEquals(0, m.actionIndex)
                    assertEquals(1, m.points.size)
                    assertEquals(listOf(m.points[0].id), sim, "ACTION_UP 应在只剩最后 1 指时发出")
                    sim.clear()
                }
                else -> throw AssertionError("未知 action ${m.baseAction}")
            }
        }
        return sim
    }

    private fun runSequence(frames: List<HiSightInput.Touch>): Pair<List<Int>, List<Int>> {
        var ids = emptyList<Int>()
        val actions = mutableListOf<Int>()
        for (t in frames) {
            val prev = ids.map { id -> HiSightInput.Point(id, 100 + id * 10, 200 + id * 10) }
            val tr = reducer.reduce(prev, t)
            ids = replay(ids, tr.motions)
            assertEquals(tr.nextPoints.map { it.id }, ids, "nextPoints 必须等于回放后状态")
            actions += tr.motions.map { it.baseAction }
        }
        return ids to actions
    }

    @Test
    fun zeroToOneToTwoToThreeEachHasLegalDown() {
        val (ids, actions) = runSequence(listOf(
            touch(HiSightInput.Touch.Action.DOWN, 0),
            touch(HiSightInput.Touch.Action.MOVE, 0, 1),
            touch(HiSightInput.Touch.Action.MOVE, 0, 1, 2),
        ))
        assertEquals(listOf(0, 1, 2), ids)
        assertEquals(
            listOf(
                MotionEventParcel.ACTION_DOWN,
                MotionEventParcel.ACTION_POINTER_DOWN, MotionEventParcel.ACTION_MOVE,
                MotionEventParcel.ACTION_POINTER_DOWN, MotionEventParcel.ACTION_MOVE,
            ),
            actions,
        )
    }

    @Test
    fun threeToTwoToOneToZeroUsesPointerUpAndLastUp() {
        val (endIds, seqActions) = runSequence(listOf(
            touch(HiSightInput.Touch.Action.DOWN, 0),
            touch(HiSightInput.Touch.Action.MOVE, 0, 1, 2),
            touch(HiSightInput.Touch.Action.MOVE, 0, 1),
            touch(HiSightInput.Touch.Action.MOVE, 1),
            touch(HiSightInput.Touch.Action.UP, 1),
        ))
        assertTrue(endIds.isEmpty())
        assertEquals(MotionEventParcel.ACTION_UP, seqActions.last())
        assertTrue(seqActions.subList(0, seqActions.size - 1).none { it == MotionEventParcel.ACTION_UP }, "非最后手指抬起不得用 ACTION_UP")
    }

    @Test
    fun simultaneousAddAndRemoveFinalStateMatchesSnapshot() {
        val prev = pts(0, 2, 4)
        val tr = reducer.reduce(prev, touch(HiSightInput.Touch.Action.MOVE, 1, 4, 5))
        assertEquals(listOf(1, 4, 5), replay(prev.map { it.id }, tr.motions))
        assertTrue(tr.motions.none { it.baseAction == MotionEventParcel.ACTION_POINTER_UP && it.points[it.actionIndex].id == 4 })

        val disjoint = reducer.reduce(pts(0, 2), touch(HiSightInput.Touch.Action.MOVE, 1, 5))
        assertEquals(listOf(1, 5), replay(listOf(0, 2), disjoint.motions))
    }

    @Test
    fun multipleAddedAndRemovedInOneFrameNoLossNoResidual() {
        val addedTr = reducer.reduce(pts(0), touch(HiSightInput.Touch.Action.MOVE, 0, 1, 2, 3))
        assertEquals(listOf(0, 1, 2, 3), replay(listOf(0), addedTr.motions))
        assertEquals(3, addedTr.motions.count { it.baseAction == MotionEventParcel.ACTION_POINTER_DOWN })

        val removedTr = reducer.reduce(pts(0, 1, 2, 3), touch(HiSightInput.Touch.Action.MOVE, 1))
        assertEquals(listOf(1), replay(listOf(0, 1, 2, 3), removedTr.motions))
        assertEquals(3, removedTr.motions.count { it.baseAction == MotionEventParcel.ACTION_POINTER_UP })
    }

    @Test
    fun nonFirstPointerMoveKeepsIdsAndCoordinates() {
        val prev = pts(0, 5)
        val cur = HiSightInput.Touch(HiSightInput.Touch.Action.MOVE, listOf(HiSightInput.Point(0, 100, 200), HiSightInput.Point(5, 333, 444)), 1280, 720)
        val tr = reducer.reduce(prev, cur)
        assertEquals(listOf(0, 5), replay(listOf(0, 5), tr.motions))
        assertEquals(1, tr.motions.size)
        assertEquals(5, tr.motions.first().points[1].id)
        assertEquals(333, tr.motions.first().points[1].x)
    }

    @Test
    fun upReleasesRemainingAndDuplicateUpIsIgnored() {
        val prev = pts(0, 1, 2)
        val tr = reducer.reduce(prev, touch(HiSightInput.Touch.Action.UP, 2))
        assertTrue(replay(listOf(0, 1, 2), tr.motions).isEmpty())
        assertEquals(2, tr.motions.count { it.baseAction == MotionEventParcel.ACTION_POINTER_UP })

        val dup = reducer.reduce(tr.nextPoints, touch(HiSightInput.Touch.Action.UP, 2))
        assertTrue(dup.motions.isEmpty())
    }

    @Test
    fun disjointTouchPointsPointerUpPressureOnlyZeroesLiftedFinger() {
        val points = listOf(HiSightInput.Point(0, 10, 20), HiSightInput.Point(7, 30, 40))
        val action = MotionEventParcel.withPointerIndex(MotionEventParcel.ACTION_POINTER_UP, 1)
        val bytes = MotionEventParcel.encode(HiSightInput.Touch(HiSightInput.Touch.Action.MOVE, points, 100, 100), 100L, 110L, action, points)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(action, buf.getInt(20))
        assertEquals(2, buf.getInt(4))
        val coordsStart = 72 + 8 * points.size
        buf.position(coordsStart)
        buf.long; assertEquals(10f, buf.float); assertEquals(20f, buf.float)
        assertEquals(1f, buf.float); assertEquals(1f, buf.float)
        buf.long; assertEquals(30f, buf.float); assertEquals(40f, buf.float)
        assertEquals(0f, buf.float); assertEquals(0f, buf.float)
    }

}
