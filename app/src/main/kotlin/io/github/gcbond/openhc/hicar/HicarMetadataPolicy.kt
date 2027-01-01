package io.github.gcbond.openhc.hicar

/**
 * HiCar 元数据能力请求（dataType 514）的重试策略与报文构造：无线（WirelessController）与有线（ConnectionController）共用。
 *
 * 策略口径（纯函数，不持有状态）：
 * - 前三次在 0s / 2s / 5s 节奏发出；之后未拿到能力应答时每 15s 补查一次。
 * - 拿到能力应答（含 `NAVIGATION:false` 或 `NAVIGATION:true`）只代表「能力应答收到」，不代表元数据通道已通：
 *   若还没收到真实 515/517 数据（[metadataStreamAlive]），降为每 30s 低频补查而不是立刻停发（ISS-08 / ISS-11）。
 * - 只有收到真实 515/517 数据（metadataStreamAlive = true）才完全停止周期重查；总会话内最多 [MAX_ATTEMPTS] 次封顶。
 */
internal object HicarMetadataPolicy {
    const val TYPE_METADATA_ABILITY: Int = 514
    val MODULES: LongArray = longArrayOf(1L)
    const val MAX_ATTEMPTS: Int = 40

    /** 拿到能力应答但还没有 515/517 数据时的低频补查间隔（30s，有节制）。 */
    const val SLOW_RETRY_DELAY_MS: Long = 30_000L

    /** 就绪后 20 秒仍未收到 cmdId=5 端口通告则触发一次看门狗诊断与唤醒补发；补发本身限流，每窗口最多一轮。 */
    const val CMD5_WATCHDOG_MS: Long = 20_000L

    /** 元数据 TCP 已连上但 15 秒内一帧 515/517 都没收到时也触发看门狗补查。 */
    const val TCP_FRAME_WATCHDOG_MS: Long = 15_000L

    /** 两次 514 实际发送的最小间隔：避免看门狗补发与周期排程在 1 秒内叠着发。 */
    const val MIN_SEND_GAP_MS: Long = 1_500L

    private val NAV_CAPABILITY_REGEX = Regex("\"NAVIGATION\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE)

    fun delayMs(step: Int): Long = when (step) {
        0 -> 0L
        1 -> 2_000L
        2 -> 5_000L
        else -> 15_000L
    }

    fun shouldRequest(step: Int): Boolean = step < MAX_ATTEMPTS

    /**
     * 无线排程：发完第 [step] 次（0 起）后，下一次请求要间隔多久；返回 null 表示停止周期重试。
     * 0s 首发 -> 2s 后第 2 次 -> 再 3s（累计第 5 秒）第 3 次；之后按是否收到过能力应答走 15s / 30s 间隔。
     */
    fun nextDelayAfterStep(step: Int, capabilityReceived: Boolean, streamAlive: Boolean): Long? {
        if (streamAlive || step >= MAX_ATTEMPTS - 1) return null
        return when (step) {
            0 -> 2_000L
            1 -> 3_000L
            else -> if (capabilityReceived) SLOW_RETRY_DELAY_MS else delayMs(3)
        }
    }

    /**
     * 「cmdId=5 / 元数据 TCP / 首帧数据」就绪看门狗：返回需要唤醒补查的原因（null 表示健康或不到时候）。
     * 每 [CMD5_WATCHDOG_MS] 窗口最多触发一次，不并发猛发。
     */
    fun watchdogKickReason(
        nowMs: Long,
        readyAtMs: Long,
        portAnnouncedAtMs: Long?,
        tcpConnectedAtMs: Long?,
        lastFrameAtMs: Long?,
        streamAlive: Boolean,
        lastKickAtMs: Long?,
    ): String? {
        if (streamAlive || readyAtMs <= 0L) return null
        if (lastKickAtMs != null && nowMs - lastKickAtMs < CMD5_WATCHDOG_MS) return null
        if (tcpConnectedAtMs != null && tcpConnectedAtMs > 0L) {
            val frameBase = lastFrameAtMs ?: tcpConnectedAtMs
            if (frameBase < tcpConnectedAtMs || nowMs - frameBase >= TCP_FRAME_WATCHDOG_MS) {
                return "元数据 TCP 已连上 ${nowMs - tcpConnectedAtMs} 毫秒但近 ${TCP_FRAME_WATCHDOG_MS / 1000} 秒无 515/517 帧"
            }
            return null
        }
        if (portAnnouncedAtMs == null && nowMs - readyAtMs >= CMD5_WATCHDOG_MS) {
            return "DeviceSessionReady 后 ${nowMs - readyAtMs} 毫秒仍未收到 cmdId=5 元数据端口通告"
        }
        if (portAnnouncedAtMs != null && nowMs - portAnnouncedAtMs >= CMD5_WATCHDOG_MS) {
            return "收到元数据端口通告已 ${nowMs - portAnnouncedAtMs} 毫秒，但元数据 TCP 仍未连上"
        }
        return null
    }

    /** 从 514 能力应答 JSON 里解析 NAVIGATION 布尔值（解析失败返回 null），纯文本正则避免大对象/依赖。 */
    fun parseNavCapability(json: String): Boolean? {
        val m = NAV_CAPABILITY_REGEX.find(json) ?: return null
        return m.groupValues[1].equals("true", ignoreCase = true)
    }

    /** 514 请求正文：RequestCaller 为车型编号；isRequestAllAudio=true 请求播控中心全部音频元数据。 */
    fun requestPayload(modelId: String): ByteArray =
        """{"RequestAAData":7,"RequestCaller":"$modelId","isRequestAllAudio":true}""".toByteArray(Charsets.UTF_8)
}
