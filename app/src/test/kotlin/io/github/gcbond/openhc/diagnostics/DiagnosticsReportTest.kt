package io.github.gcbond.openhc.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsReportTest {

    @Test
    fun fileNameCarriesTheTime() {
        assertEquals("openhc-diagnostics-20261122-201530.txt", DiagnosticsReport.fileName("20261122-201530"))
    }

    @Test
    fun headerListsEveryFactAndSaysWhatIsLeftOut() {
        val header = DiagnosticsReport.header(listOf("OpenHC" to "0.2.0（200，release）", "固件" to ""))
        assertTrue(header.startsWith("OpenHC 诊断日志\n"))
        assertTrue("不含连接密钥和 WiFi 密码" in header)
        assertTrue("OpenHC：0.2.0（200，release）\n" in header)
        assertTrue("固件：（空）\n" in header, "空值写明是空的，免得以为漏了")
    }

    @Test
    fun fullAddressesKeepOnlyTheEnds() {
        assertEquals(
            "BluetoothSocket: connect to 3C:**:**:**:9A:0B, ok",
            DiagnosticsReport.redact("BluetoothSocket: connect to 3C:4D:5E:6F:9A:0B, ok"),
        )
        assertEquals("device 3c:**:**:**:9a:0b: bonded", DiagnosticsReport.redact("device 3c:4d:5e:6f:9a:0b: bonded"))
        assertEquals("a=10:**:**:**:50:60 b=aa:**:**:**:ee:ff", DiagnosticsReport.redact("a=10:20:30:40:50:60 b=aa:bb:cc:dd:ee:ff"))
    }

    @Test
    fun placeholdersMaskedAddressesAndOtherNumbersStay() {
        val untouched = listOf(
            "BSSID 02:00:00:00:00:00（占位）",
            "BSSID 0a:**:**:**:4e:5f",
            "01-02 03:04:05.678  4321  4400 I OpenHC-Wireless: [1] 192.168.0.1，2437 MHz",
            "fe80::1:2:3:4:5:6",
            "1a:2b:3c:4d:5e:6f:70",
        )
        for (line in untouched) assertEquals(line, DiagnosticsReport.redact(line))
    }

    @Test
    fun onlyLinesOfOurOwnProcessAreKept() {
        assertTrue(DiagnosticsReport.fromProcess("01-02 03:04:05.678  4321  4400 I OpenHC-Wireless: [1] 开始", "4321"))
        assertFalse(DiagnosticsReport.fromProcess("01-02 03:04:05.678  1234  1250 D SomeOtherApp: 别人的日志", "4321"))
        assertFalse(DiagnosticsReport.fromProcess("01-02 03:04:05.678 43210  4400 I X: 进程号只是开头相同", "4321"))
        assertTrue(DiagnosticsReport.fromProcess("--------- beginning of main", "4321"))
    }

    @Test
    fun sectionTitlesStandOut() {
        assertEquals("\n===== 运行日志 =====\n", DiagnosticsReport.section("运行日志"))
    }

    @Test
    fun stackTraceIncludesCauseChainAndThreadInformationIsAddedByRecorder() {
        val error = IllegalStateException("外层失败", RuntimeException("根因"))
        val text = buildString { DiagnosticsReport.appendStackTrace(this, error) }
        assertTrue(text.startsWith("java.lang.IllegalStateException: 外层失败\n"))
        assertTrue("\tat io.github.gcbond.openhc.diagnostics.DiagnosticsReportTest" in text)
        assertTrue("Caused by: java.lang.RuntimeException: 根因" in text)
    }

    @Test
    fun systemCrashExtractionKeepsOnlyOurJavaCrash() {
        val text = """
            12-06 18:03:20.000  1111  1111 E AndroidRuntime: FATAL EXCEPTION: main
            12-06 18:03:20.000  1111  1111 E AndroidRuntime: Process: com.other.app, PID: 1111
            12-06 18:03:20.000  1111  1111 E AndroidRuntime: java.lang.RuntimeException: other
            12-06 18:03:20.010  1111  1111 E AndroidRuntime: 	at com.other.App.main(App.java:1)
            12-06 18:03:21.000  2584  2584 E AndroidRuntime: FATAL EXCEPTION: main
            12-06 18:03:21.000  2584  2584 E AndroidRuntime: Process: io.github.gcbond.openhc, PID: 2584
            12-06 18:03:21.000  2584  2584 E AndroidRuntime: java.lang.IllegalStateException: ours
            12-06 18:03:21.010  2584  2584 E AndroidRuntime: 	at io.github.gcbond.openhc.MainActivity.onCreate(MainActivity.kt:1)
            12-06 18:03:21.100  2584  2600 I OpenHC-Display: 后续普通日志不属于崩溃块
        """.trimIndent()
        val extracted = DiagnosticsReport.extractSystemCrashes(text, "2584", "io.github.gcbond.openhc")
        assertTrue("ours" in extracted)
        assertTrue("MainActivity.onCreate" in extracted)
        assertFalse("com.other.app" in extracted)
        assertFalse("other" in extracted)
        assertFalse("后续普通日志" in extracted)
    }

    @Test
    fun systemCrashExtractionKeepsNativeTombstoneForPreviousPid() {
        val text = """
            12-06 18:03:21.000  1900  1900 F libc    : Fatal signal 11 (SIGSEGV), code 1, fault addr 0 in tid 6518 (OpenHC-Video)
            12-06 18:03:21.100  1900  1900 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
            12-06 18:03:21.100  1900  1900 F DEBUG   : pid: 2584, tid: 6518, name: OpenHC-Video  >>> io.github.gcbond.openhc <<<
            12-06 18:03:21.110  1900  1900 F DEBUG   : backtrace:
            12-06 18:03:21.110  1900  1900 F DEBUG   :     #00 pc 00012345  /system/lib/libomx.so
        """.trimIndent()
        val extracted = DiagnosticsReport.extractSystemCrashes(text, "2584", "io.github.gcbond.openhc")
        assertTrue("Fatal signal 11" in extracted)
        assertTrue("libomx.so" in extracted)
    }

    @Test
    fun systemCrashExtractionRejectsNativeTombstoneFromOtherProcess() {
        val text = """
            12-06 18:03:21.000  1900  1900 F libc    : Fatal signal 11 (SIGSEGV), code 1 in tid 6518
            12-06 18:03:21.100  1900  1900 F DEBUG   : pid: 9999, tid: 6518, name: other  >>> com.other.app <<<
            12-06 18:03:21.110  1900  1900 F DEBUG   :     #00 pc 00012345  /system/lib/libother.so
        """.trimIndent()
        assertEquals("", DiagnosticsReport.extractSystemCrashes(text, "2584", "io.github.gcbond.openhc"))
    }
}
