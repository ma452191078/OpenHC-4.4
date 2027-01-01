package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.wireless.WirelessBitratePolicy.Action
import kotlin.test.Test
import kotlin.test.assertEquals

class WirelessBitratePolicyTest {
    @Test
    fun ladderIsFiveToFourFiveToThreeToTwoMbps() {
        assertEquals(listOf(5_000_000, 4_500_000, 3_000_000, 2_000_000), WirelessBitratePolicy.STEPS.toList())
    }

    @Test
    fun videoStallDropsImmediatelyEvenBelowBurstThreshold() {
        val r = WirelessBitratePolicy.evaluate(currentStep = 0, projected = true, videoStallRestart = true, stallBursts = 1, goodStreakBefore = 1)
        assertEquals(1, r.step)
        assertEquals(Action.DOWN_STALL, r.action)
        assertEquals(1, r.goodStreak, "断流降档分支保持原有 goodStreak 不变")

        val bottom = WirelessBitratePolicy.evaluate(3, true, true, 20, 0)
        assertEquals(3, bottom.step)
        assertEquals(Action.ALREADY_MIN, bottom.action)
    }

    @Test
    fun fifteenStallsDropOneTierAndFourteenDoNot() {
        val drop = WirelessBitratePolicy.evaluate(1, true, false, 15, 0)
        assertEquals(2, drop.step)
        assertEquals(Action.DOWN_BURST, drop.action)

        val stay = WirelessBitratePolicy.evaluate(1, true, false, 14, 1)
        assertEquals(1, stay.step)
        assertEquals(0, stay.goodStreak, "少量短暂停打断连续好局累计")
    }

    @Test
    fun twoConsecutiveCleanSessionsRaiseOneTier() {
        val first = WirelessBitratePolicy.evaluate(2, true, false, 0, 0)
        assertEquals(2, first.step)
        assertEquals(1, first.goodStreak)

        val second = WirelessBitratePolicy.evaluate(2, true, false, 0, first.goodStreak)
        assertEquals(1, second.step)
        assertEquals(0, second.goodStreak)
        assertEquals(Action.UP_GOOD, second.action)

        val top = WirelessBitratePolicy.evaluate(0, true, false, 0, 1)
        assertEquals(0, top.step, "最高档不能再升")
    }

    @Test
    fun unprojectedSessionLeavesStepAndStreakUntouched() {
        val r = WirelessBitratePolicy.evaluate(2, projected = false, videoStallRestart = false, stallBursts = 0, goodStreakBefore = 1)
        assertEquals(WirelessBitratePolicy.Evaluation(2, 1, Action.NONE), r)
    }
}
