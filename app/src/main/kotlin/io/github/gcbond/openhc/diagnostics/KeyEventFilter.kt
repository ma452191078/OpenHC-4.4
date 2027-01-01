package io.github.gcbond.openhc.diagnostics

/**
 * 从 logcat 行里挑出低频、关键的会话生命周期事件，单独写进「关键事件轨迹」文件。
 * 纯 JVM 无 Android 依赖，便于单测；时间戳由调用方传入。
 *
 * 目的：logcat 环形缓冲和运行日志文件常被音频/视频周期统计、导航每秒更新刷满，独立文件只记关键节点
 * （状态迁移、蓝牙连接、认证、热点开关、514 收发、cmdId=5 端口、元数据通道连断与首帧、518/PEER_TEARDOWN、Dim 异常），
 * 保证长时间投屏后导出仍能看到会话前几分钟的故事线。
 */
internal class KeyEventFilter {
    private var lastNavKeptAtMs = Long.MIN_VALUE / 2

    fun accept(line: String, nowMs: Long): Boolean {
        if (line.isBlank()) return false
        // 高频噪音与固定周期内容一律不进关键轨迹。
        for (skip in ALWAYS_SKIP) {
            if (line.contains(skip)) return false
        }
        if (line.contains("ElapsedTime")) return false
        if (line.contains("HardwareManagementReplied") && !line.contains("cmdId=5")) return false
        if (line.contains("OpenHC-Audio") || line.contains("OpenHC-AudioPlayer")) return false
        if (line.contains("OpenHC-Video") && !containsAny(line, IMPORTANT_VIDEO_WORDS)) return false

        val isNavUpdate = line.contains("仪表盘导航") || line.contains("HiCar 导航投放仪表") || line.contains("NavigationMetadata")
        if (isNavUpdate) {
            // 导航更新可达每秒一条，限流为 3 秒最多留一条，既保留轨迹趋势又不刷屏。
            if (nowMs - lastNavKeptAtMs < NAV_KEEP_INTERVAL_MS) return false
            lastNavKeptAtMs = nowMs
            return true
        }

        if (containsAny(line, KEY_TAGS)) return true
        return containsAny(line, KEY_WORDS)
    }

    companion object {
        const val MAX_KEPT_LINE_CHARS = 320
        private const val NAV_KEEP_INTERVAL_MS = 3_000L

        private val ALWAYS_SKIP = listOf(
            "元数据 socket 读到",
            "解析本次",
            "帧，剩余缓存",
            "画布区域",
            "MotionEvent",
            "触摸事件",
            "Grow heap",
            "WAIT_FOR_CONCURRENT_GC",
            "Skipped ",
            "type=544",
        )

        private val KEY_TAGS = listOf(
            "OpenHC-Wireless",
            "OpenHC-Boot",
            "OpenHC-Update",
            "OpenHC-Dim",
            "DiServer",
            "OpenHC-HiCarMedia",
        )

        private val KEY_WORDS = listOf(
            "isUserDisconnect",
            "PEER_TEARDOWN",
            "cmdId=5",
            "元数据端口",
            "元数据服务端口",
            "MetadataPortAnnounced",
            "MetadataChannelState",
            "MetadataCapability",
            "MediaMetadata",
            "WirelessEvent.",
            "PairingReady",
            "WirelessEndReason",
        )

        private val IMPORTANT_VIDEO_WORDS = listOf("错误", "失败", "异常", "协商", "首帧", "VideoNegotiated", "DecoderProblem")
    }

    private fun containsAny(text: String, words: List<String>): Boolean = words.any { text.contains(it) }

    fun formatForStore(line: String): String =
        if (line.length <= MAX_KEPT_LINE_CHARS) line else line.take(MAX_KEPT_LINE_CHARS) + "…"
}
