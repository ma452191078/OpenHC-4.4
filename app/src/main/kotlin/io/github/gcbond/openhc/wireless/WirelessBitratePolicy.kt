package io.github.gcbond.openhc.wireless

/**
 * 无线视频码率自适应的纯策略（从 WirelessController 抽出，不读写 SharedPreferences、不打日志、不依赖 Android）。
 *
 * 规则口径（与实测档位约束保持一致）：
 * - 档位阶梯固定为 5M / 4.5M / 3M / 2M（bit/s），初始最高档 5M（2.4GHz 热点满 6M 容易间歇断流）。
 * - 本次连接收尾时评估：真断流重连（画面停 10 秒）立即降一档；短暂停累计满 15 次也降一档。
 * - 只有「全程 0 次短暂停」才累计连续好局数，连续满 2 次才升一档；中间出现少量短暂停（1～14 次）会把连续好局清零。
 * - 真断流和频繁短暂停导致的降档不清零也不递增 goodStreak（保持与原先控制器分支完全一致）。
 */
internal object WirelessBitratePolicy {
    val STEPS = intArrayOf(5_000_000, 4_500_000, 3_000_000, 2_000_000)
    const val STALL_DOWN_THRESHOLD = 15
    const val GOOD_STREAK_UP = 2

    enum class Action { NONE, DOWN_STALL, DOWN_BURST, UP_GOOD, ALREADY_MIN }

    /** [step] 为评估后的档位下标，[goodStreak] 为更新后的连续无卡顿时长计数，[action] 供控制器写日志用。 */
    data class Evaluation(val step: Int, val goodStreak: Int, val action: Action) {
        // Int 显式哈希，兼容 Android 4.3（API 18）避免 Integer.hashCode(int)。
        override fun equals(other: Any?): Boolean =
            this === other || (other is Evaluation && step == other.step && goodStreak == other.goodStreak && action == other.action)
        override fun hashCode(): Int = (31 * step + goodStreak) * 31 + action.hashCode()
    }

    fun evaluate(
        currentStep: Int,
        projected: Boolean,
        videoStallRestart: Boolean,
        stallBursts: Int,
        goodStreakBefore: Int,
    ): Evaluation {
        if (!projected) return Evaluation(currentStep, goodStreakBefore, Action.NONE)
        val maxStep = STEPS.lastIndex

        return when {
            videoStallRestart -> {
                if (currentStep < maxStep) Evaluation(currentStep + 1, goodStreakBefore, Action.DOWN_STALL)
                else Evaluation(currentStep, goodStreakBefore, Action.ALREADY_MIN)
            }
            stallBursts >= STALL_DOWN_THRESHOLD -> {
                if (currentStep < maxStep) Evaluation(currentStep + 1, goodStreakBefore, Action.DOWN_BURST)
                else Evaluation(currentStep, goodStreakBefore, Action.ALREADY_MIN)
            }
            stallBursts == 0 -> {
                val streak = goodStreakBefore + 1
                if (streak >= GOOD_STREAK_UP && currentStep > 0) Evaluation(currentStep - 1, 0, Action.UP_GOOD)
                else Evaluation(currentStep, streak, Action.NONE)
            }
            else -> Evaluation(currentStep, 0, Action.NONE)
        }
    }
}
