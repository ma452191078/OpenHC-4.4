package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

/**
 * 手机在加密控制通道上发的硬件管理查询（module 1 / type 17，`DATA_TYPE_HARDWARE_MANAGER`）的标准回包。
 *
 * 手机在同一轮里常把两种格式各发一遍：1 字节 ASCII `'1'`/`'2'`，以及 `{"cmdId":"1","version":"2.0"}`。
 * 按官方 `HardwareManagerImpl` 的行为，同一条会话里每种命令只回一次：
 * - `cmdId="1"`：回 `{"cmdId":"1","version":"3.0","hash":"<硬件摘要 SHA-256 大写 hex>"}`；
 * - `cmdId="2"`：回 `{"cmdId":"2","version":"4.0","info":{"carIp":…,"phoneIp":…}}`（车机 IP 与手机 IP）。
 *
 * 日志/事件端口类命令（cmdId 3/4）以及文件分享专属命令（cmdId 7/8/9）不在此自动应答：
 * 不开额外的本机日志 socket，也不在未启用文件分享时冒充支持文件分享。
 */
internal class HardwareManagementReply(
    private val localIp: String,
    private val phoneIp: String,
    private val modelId: String,
) {
    private var featureReplied = false
    private var networkReplied = false

    /**
     * 普通类实现值语义，不用 data class：Kotlin 为 Boolean 生成的 hashCode() 会调 `Boolean.hashCode(boolean)`，
     * 该方法在 Android 4.3/4.4（API 18/19）上均不存在（AnimalSniffer 违规）。1231/1237 与 `Boolean.hashCode` 的返回值一致，
     * 相等性与哈希契约保持不变。
     */
    class Outcome(val reply: Pair<String, ByteArray>?, val recognized: Boolean) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Outcome && reply == other.reply && recognized == other.recognized)

        override fun hashCode(): Int = 31 * (reply?.hashCode() ?: 0) + if (recognized) 1231 else 1237

        override fun toString(): String = "Outcome(reply=$reply, recognized=$recognized)"
    }

    /**
     * 处理一条硬件管理查询：[Outcome.reply] 为本次要回发的报文（无需回发为 null）；
     * [Outcome.recognized] 表示 cmdId 属于本类处理的 1/2（含已回复过的重复查询），不认识的命令返回 false 交上层按未处理输出。
     */
    fun handle(raw: ByteArray): Outcome {
        val data = raw.dropLastWhile { it.toInt() == 0 }.toByteArray()
        if (data.isEmpty()) return Outcome(null, false)
        val cmdId = if (data.size == 1) {
            when (val b = data[0].toInt() and 0xFF) {
                0x31, 0x01 -> "1"
                0x32, 0x02 -> "2"
                else -> return Outcome(null, false)
            }
        } else {
            val obj = runCatching { JsonCodec.parse(String(data, Charsets.UTF_8), "硬件管理消息") as? JsonObject }.getOrNull()
                ?: return Outcome(null, false)
            val primitive = obj["cmdId"] as? JsonPrimitive ?: return Outcome(null, false)
            primitive.content
        }
        return when (cmdId) {
            "1" -> {
                if (featureReplied) return Outcome(null, true)
                featureReplied = true
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest("openhc-hw|$modelId|$localIp".toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02X".format(it.toInt() and 0xFF) }
                val bytes = JsonCodec.encodeToUtf8(
                    buildJsonObject {
                        put("cmdId", "1")
                        put("version", FEATURE_VERSION)
                        put("hash", hash)
                    },
                )
                Outcome("1" to bytes, true)
            }
            "2" -> {
                if (networkReplied) return Outcome(null, true)
                networkReplied = true
                val bytes = JsonCodec.encodeToUtf8(
                    buildJsonObject {
                        put("cmdId", "2")
                        put("version", NETWORK_VERSION)
                        putJsonObject("info") {
                            put("carIp", localIp)
                            put("phoneIp", phoneIp)
                        }
                    },
                )
                Outcome("2" to bytes, true)
            }
            else -> Outcome(null, false)
        }
    }

    private companion object {
        const val FEATURE_VERSION = "3.0"
        const val NETWORK_VERSION = "4.0"
    }
}
