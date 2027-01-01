package io.github.gcbond.openhc.ui

/** ISS-14 纯文案匹配判定（不依赖 Android，便于 JVM 单测）：识别配对超时与手机加入 WiFi 超时，给出对应引导。 */
internal object UiGuidancePolicy {
    fun isPairingTimeout(text: String?): Boolean =
        text != null && text.contains("配对就绪") && text.contains("没有手机连上")

    fun isWifiJoinTimeout(text: String?): Boolean =
        text != null && (
            text.contains("手机没在时限内连上车机 WiFi") ||
                text.contains("手机加入 WiFi失败") ||
                text.contains("建网超时")
            )
}
