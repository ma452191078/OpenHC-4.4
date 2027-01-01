package io.github.gcbond.openhc.connection

/**
 * 有线音频通道死亡（投屏画面还在、音频数据会话连续 SETUP 无应答）的免拔线软恢复纯策略。
 *
 * 与无线侧的区别：有线发过 carInfo 后物理拔插要过 ReplugGate（拔离满 5 秒），不能在没拔线时卡「请拔线重插」。
 * 本策略在确认满足软恢复前提时：静默断开协议 socket（不发会话 TEARDOWN，让手机保持在 USB 网卡态）→ 停旧链路 →
 * 按 16s / 30s / 60s 延时复用原控制端口（resumePort / resumeOnNcm）原地重接，最多 3 次。
 * 延时起点 16s 大于旧 WiredSession 的 15s 停链超时兜底，确保旧链路释放 USB 后才发起新一轮重接。
 */
internal object WiredAudioRecoveryPolicy {
    const val AUDIO_DEAD_THRESHOLD = 3
    val SOFT_RETRY_DELAYS_MS = longArrayOf(16_000L, 30_000L, 60_000L)

    fun nextDelayMsOrNull(retriesDone: Int): Long? =
        if (retriesDone in 0 until SOFT_RETRY_DELAYS_MS.size) SOFT_RETRY_DELAYS_MS[retriesDone] else null

    /** 音频无应答达阈值且当前连接仍健康保留时才发起软恢复（车机已在投屏、用户没停止、也没被切到只用线等待）。 */
    fun shouldStartSoftRecovery(
        consecutiveSuspect: Int,
        alreadyTearingDown: Boolean,
        finished: Boolean,
        connectionWanted: Boolean,
        stoppedWhilePlugged: Boolean,
    ): Boolean =
        consecutiveSuspect >= AUDIO_DEAD_THRESHOLD &&
            !alreadyTearingDown &&
            !finished &&
            connectionWanted &&
            !stoppedWhilePlugged

    /** 收尾完成时判定本次是否走「免拔线软重试」；返回 false 则退回常规物理拔插 ReplugGate 流程。 */
    fun shouldScheduleSoftRetry(
        softRecovering: Boolean,
        causeIsUserStop: Boolean,
        authNotTrusted: Boolean,
        connectionWanted: Boolean,
        stoppedWhilePlugged: Boolean,
        retriesDone: Int,
    ): Boolean =
        softRecovering &&
            !causeIsUserStop &&
            !authNotTrusted &&
            connectionWanted &&
            !stoppedWhilePlugged &&
            nextDelayMsOrNull(retriesDone) != null
}
