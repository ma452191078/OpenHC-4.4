package io.github.gcbond.openhc.wireless

/**
 * 无线重连退避间隔与恢复重试前置条件的纯计算（不依赖 Android，JVM 可单测）。
 *
 * - 音频不通重连：5s → 15s → 40s → 80s 递增并封顶在 80s；第 5、6 次继续用 80s 档，超过 6 次仍不通则放弃自愈，
 *   不再反复打断画面（由 [audioDeadRetryDelayMs] 返回 null 表示放弃）。
 * - 已配对手机静默回连失败：从 4s 起步每次翻倍，封顶 60s。
 */
internal object WirelessRetryBackoff {
    val AUDIO_DEAD_DELAYS_MS = longArrayOf(5_000L, 15_000L, 40_000L, 80_000L)

    /** 音频死自愈最多重试次数（5/15/40/80/80/80 秒，合计约 5 分钟排程）。 */
    const val AUDIO_DEAD_MAX_RETRIES = 6

    const val SILENT_RETRY_MIN_MS = 4_000L
    const val SILENT_RETRY_MAX_MS = 60_000L

    /** 518 非用户断开（isUserDisconnect=0 或未给）触发的直接退避回连档位：5s → 15s → 40s → 80s。 */
    val PEER_DISCONNECT_DELAYS_MS = longArrayOf(5_000L, 15_000L, 40_000L, 80_000L)
    const val PEER_DISCONNECT_DIRECT_MAX_RETRIES = 4

    /**
     * 518 isUserDisconnect 字段是否意味着「手机端用户明确主动断开」：
     * 只有明确为 true（1）才不自动重连；false（0，非用户原因异常退出）与 null（未收到/解析失败）都允许自动回连。
     */
    fun peerTeardownSuppressesReconnect(userDisconnectFlag: Boolean?): Boolean = userDisconnectFlag == true

    /** 非用户断开后第 [streak] 次直接回连的等待毫秒（1 起计）；超过 [PEER_DISCONNECT_DIRECT_MAX_RETRIES] 返回 null 交回二维码/静默轮询兜底。 */
    fun peerDisconnectDelayMs(streak: Int): Long? {
        if (streak < 1 || streak > PEER_DISCONNECT_DIRECT_MAX_RETRIES) return null
        return PEER_DISCONNECT_DELAYS_MS[streak - 1]
    }

    /**
     * 音频死第 [streak] 次连续失败的等待毫秒（1 起计）；超过 [AUDIO_DEAD_MAX_RETRIES] 返回 null 表示放弃本轮自愈。
     */
    fun audioDeadRetryDelayMs(streak: Int): Long? {
        if (streak < 1 || streak > AUDIO_DEAD_MAX_RETRIES) return null
        val index = (streak - 1).coerceAtMost(AUDIO_DEAD_DELAYS_MS.lastIndex)
        return AUDIO_DEAD_DELAYS_MS[index]
    }

    /** 下一次静默回连的间隔：当前间隔翻倍，封顶 [SILENT_RETRY_MAX_MS]。 */
    /**
     * 自动回连失败后能否继续排静默退避重试（即使界面在前台显示二维码页也可以排，二维码与定时重试并存）。
     * 只在「用户没按停止、设置开着自动连接、有上次成功连接的手机、界面在前台、且不是未信任/无配对记录失败」时为 true。
     */
    fun canScheduleSilentRetry(
        userStopped: Boolean,
        autoEnabled: Boolean,
        lastPhone: String?,
        uiVisible: Boolean,
        notTrustedFailure: Boolean,
    ): Boolean =
        !userStopped &&
            autoEnabled &&
            !lastPhone.isNullOrBlank() &&
            uiVisible &&
            !notTrustedFailure

    /** 非 READY 的自持条件里，只有「手机/车机蓝牙临时关着」值得继续排退避重试（开了自动恢复）；用户停止/只用有线等永不再试。 */
    fun isTransientHoldRetryable(hold: AutoHold): Boolean = hold == AutoHold.BLUETOOTH_OFF

    fun nextSilentDelay(currentDelayMs: Long): Long = (currentDelayMs * 2).coerceAtMost(SILENT_RETRY_MAX_MS)

    /**
     * 排队中的恢复重试到点执行前的最终门禁：用户停止、切只用有线、有线正在投屏或已有新连接时都不得再执行。
     */
    fun canRunRecovery(
        attemptActive: Boolean,
        userStopped: Boolean,
        wiredOnly: Boolean,
        wiredActive: Boolean,
    ): Boolean = !attemptActive && !userStopped && !wiredOnly && !wiredActive
}
