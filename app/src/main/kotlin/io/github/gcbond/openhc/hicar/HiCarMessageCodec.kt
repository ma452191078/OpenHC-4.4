package io.github.gcbond.openhc.hicar

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal data class HiCarMessageButton(val slot: Int, val text: String, val emphasis: Boolean)

/**
 * HiCar 消息元数据（dataType 531）弹窗正文：融合桌面下手机不发系统弹窗，而是把车机要画的弹框发过来，
 * 车机弹给用户后回 `MessageDataResp`（对应点击的那个按钮布尔值为 true）。
 */
internal data class HiCarMessageData(
    val id: Int,
    val type: Int,
    val title: String,
    val mainText: String,
    val subText: String,
    val buttons: List<HiCarMessageButton>,
) {
    fun responseBytes(selectedSlot: Int): ByteArray {
        val chosen = selectedSlot.takeIf { s -> buttons.isEmpty() || buttons.any { it.slot == s } } ?: 1
        return JsonCodec.encodeToUtf8(
            buildJsonObject {
                putJsonObject("MessageDataResp") {
                    put("RespCode", 100000)
                    put("Id", id)
                    put("Type", type)
                    put("Button1", chosen == 1)
                    put("Button2", chosen == 2)
                    put("Button3", chosen == 3)
                }
            },
        )
    }

    /** 弹窗右上角叉号/返回键取消时选的按钮：优先 Button2（取消），没有则用第一个按钮。 */
    fun cancelSlot(): Int = buttons.firstOrNull { it.slot == 2 }?.slot ?: defaultSlot()

    /** 默认同意/确认按钮：优先 emphasis 样式的按钮，其次第一个按钮。 */
    fun defaultSlot(): Int =
        buttons.firstOrNull { it.emphasis }?.slot ?: buttons.firstOrNull()?.slot ?: 1

    companion object {
        fun parse(json: String): HiCarMessageData? {
            val root = runCatching { JsonCodec.parseObject(json.trimEnd('\u0000'), "MessageData") }.getOrNull()
                ?: return null
            val data = root["MessageData"] as? JsonObject ?: return null
            val buttons = (1..3).mapNotNull { slot ->
                val obj = data["Button$slot"] as? JsonObject ?: return@mapNotNull null
                HiCarMessageButton(slot, obj.string("BtnText").ifBlank { fallbackLabel(slot) }, obj.string("BtnType") == "emphasize")
            }
            return HiCarMessageData(
                id = data.int("Id"),
                type = data.int("Type"),
                title = data.string("Title"),
                mainText = data.string("MainText"),
                subText = data.string("SubText"),
                buttons = buttons,
            )
        }

        private fun fallbackLabel(slot: Int) = when (slot) {
            1 -> "确认"
            2 -> "取消"
            else -> "选项$slot"
        }

        private fun JsonObject.string(key: String): String =
            (get(key) as? JsonPrimitive)?.content?.trim().orEmpty()

        private fun JsonObject.int(key: String): Int =
            (get(key) as? JsonPrimitive)?.content?.trim()?.toIntOrNull() ?: 0
    }
}
