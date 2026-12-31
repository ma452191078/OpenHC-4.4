package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 手机 `SocketDataChannel`（独立元数据 TCP 通道）的帧编解码。
 *
 * 515/517 等 5xx 元数据在新版手机 HiCar 里不走 DMSDP `$` 设备记录，而是走这条独立 TCP（手机监听端口，
 * 经 `module=1, type=17` 的 `cmdId="5"` 把端口通告给车机，车机主动连接）。
 *
 * 线上格式（真机首字节实测 `03 02 00 00` 即 515）：
 * `type(LE32) ‖ len(LE32) ‖ 载荷(len 字节)`，其中 `len` 是加密后的载荷字节数；
 * 载荷为 `IV(12 字节) ‖ AES-128-GCM 密文+16 字节认证标签`，密钥就是 16 字节 DMSDP 会话密钥。
 *
 * 本类只做字节处理，不碰 socket；内部缓存跨 feed 的不完整帧。不是线程安全的。
 */
internal class MetadataSocketChannel(sessionKey: ByteArray) {
    private val key = SecretKeySpec(sessionKey.copyOf(), "AES")
    private var pending = ByteArray(0)

    val bufferedSize: Int get() = pending.size

    /** 缓存里下一个待处理帧的前 8 字节（type/len 字段）hex 预览，不足 8 字节时返回已有字节。 */
    fun peekHex(): String = pending.take(8).joinToString(" ") { "%02X".format(it) }

    class Decoded(val type: Int, val body: ByteArray)

    /** 解析异常（帧长度非法或 GCM 认证失败）：调用方据此出诊断并关闭这条 socket，不影响 DMSDP 会话。 */
    class DecodeException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    fun reset() {
        pending = ByteArray(0)
    }

    /** 喂入一段 TCP 字节，返回本次凑齐并解密成功的完整帧；遇到坏帧抛 [DecodeException]。 */
    fun feed(data: ByteArray, offset: Int, length: Int): List<Decoded> {
        if (length == 0) return emptyList()
        if (pending.size + length > MAX_BUFFER_BYTES) {
            throw DecodeException("元数据通道未处理字节超过上限（${pending.size + length}）")
        }
        val merged = ByteArray(pending.size + length)
        System.arraycopy(pending, 0, merged, 0, pending.size)
        System.arraycopy(data, offset, merged, pending.size, length)

        val result = ArrayList<Decoded>()
        var pos = 0
        while (merged.size - pos >= 8) {
            val type = readLe32(merged, pos)
            val bodyLen = readLe32(merged, pos + 4)
            if (type <= 0 || bodyLen < MIN_BODY_BYTES || bodyLen > MAX_BODY_BYTES) {
                throw DecodeException("元数据帧头非法：type=$type, len=$bodyLen")
            }
            if (merged.size - pos - 8 < bodyLen) break
            val bodyStart = pos + 8
            val plain = decrypt(merged, bodyStart, bodyLen)
            result.add(Decoded(type, plain))
            pos = bodyStart + bodyLen
        }
        pending = merged.copyOfRange(pos, merged.size)
        return result
    }

    /** 加密并封装一条帧：`type(LE32) ‖ len(LE32) ‖ IV(12) ‖ 密文+tag`。 */
    fun encode(type: Int, plain: ByteArray): ByteArray {
        require(type > 0) { "type 必须为正数: $type" }
        val encrypted = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val body = cipher.doFinal(plain)
            iv + body
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("元数据帧加密失败", e)
        }
        val out = ByteArray(8 + encrypted.size)
        writeLe32(type, out, 0)
        writeLe32(encrypted.size, out, 4)
        System.arraycopy(encrypted, 0, out, 8, encrypted.size)
        return out
    }

    private fun decrypt(merged: ByteArray, bodyStart: Int, bodyLen: Int): ByteArray {
        val iv = merged.copyOfRange(bodyStart, bodyStart + IV_BYTES)
        val cipherTextLen = bodyLen - IV_BYTES
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(merged, bodyStart + IV_BYTES, cipherTextLen)
        } catch (e: GeneralSecurityException) {
            throw DecodeException("元数据帧 GCM 解密/认证失败（len=$bodyLen）", e)
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16

        /** 最少要装得下 12 字节 IV + 16 字节 GCM tag。 */
        private const val MIN_BODY_BYTES = IV_BYTES + GCM_TAG_BYTES

        /** 与官方 `SocketDataChannel.ILLEGAL_LENGTH`（10 MB）一致。 */
        private const val MAX_BODY_BYTES = 10 * 1024 * 1024
        private const val MAX_BUFFER_BYTES = MAX_BODY_BYTES + 64 * 1024

        const val CMD_ID_METADATA_PORT = "5"

        /** 若正文是 type 17 的 `cmdId="5"` 端口通告，返回端口；否则返回 null。 */
        fun parsePort(text: ByteArray): Int? {
            val obj = try {
                JsonCodec.parse(String(text, Charsets.UTF_8).trim { it <= ' ' }, "type 17 端口通知") as? JsonObject
            } catch (_: Exception) {
                return null
            } ?: return null
            val cmdId = (obj["cmdId"] as? JsonPrimitive)?.content ?: return null
            if (cmdId != CMD_ID_METADATA_PORT) return null
            val rawPort = (obj["port"] as? JsonPrimitive)?.content
                ?: (obj["info"] as? JsonObject)?.let { (it["port"] as? JsonPrimitive)?.content }
            val port = rawPort?.trim()?.toIntOrNull() ?: return null
            return port.takeIf { it in 1..0xFFFF }
        }

        /** 线上帧头为小端 LE32（实测首字节 `03 02 00 00` 即 515）。 */
        internal fun readLe32(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        internal fun writeLe32(value: Int, out: ByteArray, offset: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}
