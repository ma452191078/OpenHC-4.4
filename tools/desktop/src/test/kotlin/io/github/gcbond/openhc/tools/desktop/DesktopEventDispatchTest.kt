package io.github.gcbond.openhc.tools.desktop

import io.github.gcbond.openhc.core.session.SessionEvent
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopEventDispatchTest {
    private fun newApp(): Pair<DesktopApp, ByteArrayOutputStream> {
        val options = DesktopOptions.parse(
            arrayOf(
                "--identity", "/tmp/id.json", "--trust-dir", "/tmp/trust",
                "--ip", "192.168.66.150", "--port", "32000", "--bt", "0A:1B:2C:3D:4E:5F", "--video-out", "/tmp/out.h264",
            ),
        )
        val baos = ByteArrayOutputStream()
        val out = PrintStream(baos, true, Charsets.UTF_8.name())
        return DesktopApp(options, out) to baos
    }

    @Test
    fun navigationFocusIsHandledExplicitlyWithoutLeakingPayload() {
        val (app, baos) = newApp()
        app.onEvent(SessionEvent.NavigationFocus(module = 1L, json = """{"navFocus":"HICAR_STOP","secretMarker":"xyz"}"""))
        app.onEvent(SessionEvent.NavigationFocus(module = 1L, json = """{"navFocus":"NATIVE","secretMarker":"abc"}"""))

        val text = baos.toString(Charsets.UTF_8.name())
        assertTrue(text.contains("HiCar 导航焦点") && text.contains("导航结束"), text)
        assertTrue(text.contains("状态更新"), text)
        assertFalse(text.contains("secretMarker"), "导航焦点正文不应原样落日志：$text")
    }

    @Test
    fun existingControlAndMediaEventsStillDispatch() {
        val (app, baos) = newApp()
        app.onEvent(SessionEvent.ControlListening(port = 32000))
        app.onEvent(SessionEvent.PlayAccepted)
        app.onEvent(SessionEvent.MediaMetadata(module = 1L, json = """{"ElapsedTime":1}"""))
        app.onEvent(SessionEvent.DisplayPaused)
        app.onEvent(SessionEvent.DisplayResumed)

        val text = baos.toString(Charsets.UTF_8.name())
        assertTrue(text.contains("控制监听已就绪"), text)
        assertTrue(text.contains("手机已接受 PLAY"), text)
        assertTrue(text.contains("HiCar 音频元数据"), text)
        assertTrue(text.contains("切到后台"), text)
        assertTrue(text.contains("切回前台"), text)
    }
}
