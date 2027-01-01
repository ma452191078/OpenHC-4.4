package io.github.gcbond.openhc.connection

/**
 * 有线在发 carInfo 之前失败时的有界自动重试策略（纯逻辑，JVM 可单测）。
 *
 * 背景：发过 carInfo 的连接结束后手机已切到 USB 网卡态，必须走 ReplugGate 等物理拔插 5 秒；
 * 而未发 carInfo 就失败的场景（NCM 接口被别的车机应用短暂抢走、USB 枚举慢超时、授权页被 ROM 顶掉）
 * 不需要物理拔插，可以原地退避重试。为避免权限被拒等确定性错误反复弹窗骚扰，最多重试 [MAX_RETRIES] 次。
 */
internal object WiredPreCarRetryPolicy {
    val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)
    val MAX_RETRIES: Int get() = RETRY_DELAYS_MS.size

    /** [retriesDone] 是本次建链意图下已经做过的退避重试次数（从 0 开始），返回下一次延时；超过上限返回 null。 */
    fun nextDelayMsOrNull(retriesDone: Int): Long? =
        if (retriesDone in 0 until RETRY_DELAYS_MS.size) RETRY_DELAYS_MS[retriesDone] else null

    /** 只有「链路确实未发 carInfo + 非用户/主动断开 + 调用方仍想要连接 + 用户没在插着线时按过停止」才允许排重试。 */
    fun shouldSchedule(
        replugRequired: Boolean,
        causeIsUserStop: Boolean,
        authNotTrusted: Boolean,
        connectionWanted: Boolean,
        stoppedWhilePlugged: Boolean,
        retriesDone: Int,
    ): Boolean =
        !replugRequired &&
            !causeIsUserStop &&
            !authNotTrusted &&
            connectionWanted &&
            !stoppedWhilePlugged &&
            nextDelayMsOrNull(retriesDone) != null
}
