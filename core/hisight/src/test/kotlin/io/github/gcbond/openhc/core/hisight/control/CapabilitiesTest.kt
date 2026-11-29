/*
 * OpenHC - HiSight 能力协商单元测试：宽容规则。
 *
 * 手机选了车机没声明的可选服务（音频、扩展媒体、VTP、输入、输入功能）时，
 * select() 忽略该选择并返回说明，不再按协议错误结束（实测有手机会选，真车机也宽容）。
 */
package io.github.gcbond.openhc.core.hisight.control

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.hisight.HiSightConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CapabilitiesTest {
    private val config = HiSightConfig(
        screenWidth = 1280,
        screenHeight = 720,
        videoWidth = 1280,
        videoHeight = 720,
        fps = 60,
        dpi = 160,
    )

    private fun baseFields() = mapOf(
        "his_version" to "1.1",
        "his_video_formats" to "codecs 1;fps 30;dpi 160;scr-w 1280;scr-h 720;width 1280;height 720",
        "his_device_type" to "device_type 4;subtype 0;",
    )

    @Test
    fun `未声明的可选服务选择全部宽容接受并返回说明`() {
        val caps = Capabilities(config)
        val fields = baseFields() + mapOf(
            "his_audio_codecs" to "pcm",
            "his_media_capability" to "his_media_0",
            "his_vtp" to "tcp",
            "his_feature" to "input_feature_set=abc;",
            "his_uibc_capability" to "input_category_list=GENERIC;generic_cap_list=single_touch;",
        )
        val notes = caps.select(fields)
        assertEquals(5, notes.size, "每项未声明的选择各一条说明：$notes")
        val joined = notes.joinToString("\n")
        assertTrue(notes.any { it.contains("音频") && it.contains("pcm") }, joined)
        assertTrue(notes.any { it.contains("扩展媒体") }, joined)
        assertTrue(notes.any { it.contains("VTP") }, joined)
        assertTrue(notes.any { it.contains("输入功能") }, joined)
        assertTrue(notes.any { it.contains("输入能力") && it.contains("输入选择") }, joined)
        val sel = assertNotNull(caps.selection, "宽容不影响视频选择的生效")
        assertEquals(VideoSelection(1280, 720, 30).let { listOf(it.width, it.height, it.fps) }, listOf(sel.width, sel.height, sel.fps))
    }

    @Test
    fun `选 none 不产生说明`() {
        val caps = Capabilities(config)
        val fields = baseFields() + mapOf(
            "his_audio_codecs" to "none",
            "his_media_capability" to "none",
            "his_feature" to "input_feature_set=;",
        )
        assertEquals(emptyList(), caps.select(fields))
        assertNotNull(caps.selection)
    }

    @Test
    fun `未知字段仍然按协议错误拒绝`() {
        val caps = Capabilities(config)
        val fields = baseFields() + mapOf("his_unknown_field" to "x")
        assertFailsWith<MalformedMessageException> { caps.select(fields) }
    }
}
