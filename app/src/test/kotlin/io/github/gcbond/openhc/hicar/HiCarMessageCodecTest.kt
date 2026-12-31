package io.github.gcbond.openhc.hicar

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HiCarMessageCodecTest {

    private val sample = """
        {"MessageData":{"Status":0,"Type":2,"Id":1020,"Title":"消息",
        "MainText":"是否允许访问通话数据？","SubText":"允许后，连接中的设备可使用手机通话数据。",
        "Button1":{"BtnText":"确认","BtnType":"emphasize"},
        "Button2":{"BtnText":"取消","BtnType":"normal"},
        "Button3":{"BtnText":"不再提示","BtnType":"check"}}}
    """.trimIndent()

    @Test
    fun parsesOfficialSampleFieldsAndButtons() {
        val msg = HiCarMessageData.parse(sample)!!
        assertEquals(1020, msg.id)
        assertEquals(2, msg.type)
        assertEquals("消息", msg.title)
        assertEquals("是否允许访问通话数据？", msg.mainText)
        assertEquals(listOf(1, 2, 3), msg.buttons.map { it.slot })
        assertEquals(listOf("确认", "取消", "不再提示"), msg.buttons.map { it.text })
        assertEquals(1, msg.defaultSlot())
        assertEquals(2, msg.cancelSlot())
    }

    @Test
    fun responseBytesMatchSelectedButtonSlot() {
        val msg = HiCarMessageData.parse(sample)!!
        val resp1 = JsonCodec.parseObject(String(msg.responseBytes(1), Charsets.UTF_8), "resp")
            .getValue("MessageDataResp").jsonObject
        assertEquals(100000, resp1.getValue("RespCode").jsonPrimitive.int)
        assertEquals(1020, resp1.getValue("Id").jsonPrimitive.int)
        assertEquals(2, resp1.getValue("Type").jsonPrimitive.int)
        assertTrue(resp1.getValue("Button1").jsonPrimitive.boolean)
        assertTrue(!resp1.getValue("Button2").jsonPrimitive.boolean && !resp1.getValue("Button3").jsonPrimitive.boolean)

        val resp3 = JsonCodec.parseObject(String(msg.responseBytes(3), Charsets.UTF_8), "resp")
            .getValue("MessageDataResp").jsonObject
        assertTrue(resp3.getValue("Button3").jsonPrimitive.boolean)
        assertTrue(!resp3.getValue("Button1").jsonPrimitive.boolean)
    }

    @Test
    fun nonPopupOrMalformedPayloadReturnsNull() {
        assertNull(HiCarMessageData.parse("{\"CallData\":{}}"))
        assertNull(HiCarMessageData.parse("not json"))
    }
}
