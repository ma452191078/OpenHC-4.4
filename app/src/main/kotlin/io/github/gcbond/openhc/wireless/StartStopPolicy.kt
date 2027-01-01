package io.github.gcbond.openhc.wireless

/**
 * 无线「开始 / 停止」最小间隔与重复请求合并规则（纯 JVM，便于单测）。
 *
 * 防两类循环（ISS-05）：
 * 1. 刚建起来处于扫码等待、手机蓝牙都没连上，就被用户在 3 秒内停掉：收尾后不立刻自动重建蓝牙监听，停在空闲页等冷却；
 * 2. 界面按钮/回调在 3 秒内重复触发手动开始：合并忽略，不反复拆建 RFCOMM 监听。
 */
internal object StartStopPolicy {
    const val MIN_MANUAL_RESTART_MS = 3_000L

    /** 用户点停止收尾完后，是否立刻自动 begin(MANUAL) 重建二维码等待监听。 */
    fun shouldRebuildQrAfterUserStop(
        nowMs: Long,
        stoppedSessionStartedAtMs: Long,
        stoppedSessionHadProgress: Boolean,
    ): Boolean {
        if (stoppedSessionStartedAtMs <= 0L) return true
        val aliveMs = nowMs - stoppedSessionStartedAtMs
        return stoppedSessionHadProgress || aliveMs >= MIN_MANUAL_RESTART_MS
    }

    /** 手动 start 重复合并：距上一次手动开始请求不足 3 秒时忽略重复请求。 */
    fun isDuplicateManualStart(nowMs: Long, lastManualStartRequestedAtMs: Long): Boolean =
        lastManualStartRequestedAtMs > 0L && nowMs - lastManualStartRequestedAtMs < MIN_MANUAL_RESTART_MS
}
