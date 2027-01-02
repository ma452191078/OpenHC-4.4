package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 声明给手机的画布、DPI、帧率和关键帧间隔。 */
class DisplayPlanTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun autoUsesTheWholeScreenAndItsRefreshRate() {
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1920 to 1080, display.width to display.height)
        assertEquals(55, display.fps)
        assertEquals(240, display.dpi)
        assertEquals(1.5, display.density)
        assertEquals(110, display.gop, "默认就声明关键帧间隔：55fps 约 2 秒一个")
    }

    @Test
    fun gopFollowsTheDeclaredFps() {
        assertEquals(60, DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1280, 720), fpsSetting = 30).gop)
        assertEquals(120, DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 60).gop)
    }

    @Test
    fun gopIsAboutTwoSecondsWithinTheAllowedRange() {
        assertEquals(120, DisplayPlan.keyFrameInterval(60))
        assertEquals(96, DisplayPlan.keyFrameInterval(48))
        assertEquals(30, DisplayPlan.keyFrameInterval(15), "正好在下限")
        assertEquals(30, DisplayPlan.keyFrameInterval(10), "不足下限按下限")
        assertEquals(30, DisplayPlan.keyFrameInterval(1))
        assertEquals(600, DisplayPlan.keyFrameInterval(300), "正好在上限")
        assertEquals(600, DisplayPlan.keyFrameInterval(500), "超出上限按上限")
        assertEquals(600, DisplayPlan.keyFrameInterval(Int.MAX_VALUE), "不会溢出")
        assertFailsWith<IllegalArgumentException> { DisplayPlan.keyFrameInterval(0) }
    }

    @Test
    fun smallerCanvasScalesTheDpiDown() {
        // 1280×720 显示在 1920×1080 的屏上放大 1.5 倍：DPI 缩小 1.5 倍，界面元素实际大小不变。
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1280, 720), fpsSetting = 30)
        assertEquals(1280 to 720, display.width to display.height)
        assertEquals(30, display.fps)
        assertEquals(160, display.dpi)
        assertEquals(1.0, display.density)
    }

    @Test
    fun differentAspectRatioUsesTheFittingScale() {
        // 1024×600 在 1920×1080 上按高放大 1.8 倍（按宽是 1.875 倍，装不下）。
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1024, 600), fpsSetting = 0)
        assertEquals(133, display.dpi)
    }

    @Test
    fun oddSizesAreRoundedDownToEven() {
        val odd = ScreenSpec(width = 1365, height = 767, densityDpi = 160, autoFps = 60)
        val display = DisplayPlan.resolve(odd, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1364 to 766, display.width to display.height)
    }

    @Test
    fun rejectsBrokenScreenSpecs() {
        assertFailsWith<IllegalArgumentException> {
            DisplayPlan.resolve(ScreenSpec(0, 1080, 160, 60), ResolutionChoice.Auto, 0)
        }
    }

    @Test
    fun uiScaleShrinksDeclaredDpiWithoutChangingCanvasOrFps() {
        val standard = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 30)
        val scaled = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 30, uiScalePercent = 75)
        assertEquals(180, scaled.dpi)
        assertEquals(1.125, scaled.density)
        assertEquals(standard.width to standard.height, scaled.width to scaled.height)
        assertEquals(standard.fps, scaled.fps)
        assertEquals(204, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 30, uiScalePercent = 85).dpi)
        assertEquals(156, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 30, uiScalePercent = 65).dpi)
    }

    @Test
    fun uiScaleCombinesWithSmallerCanvasDpiCompensation() {
        // 1280×720 在 1920×1080 上先除以 1.5 放大倍数得到 160 DPI，再乘 75% 得 120 DPI。
        val display = DisplayPlan.resolve(
            screen,
            ResolutionChoice.Fixed(1280, 720),
            fpsSetting = 30,
            uiScalePercent = 75,
        )
        assertEquals(1280 to 720, display.width to display.height)
        assertEquals(120, display.dpi)
        assertEquals(0.75, display.density)
    }

    @Test
    fun uiScaleHasMinimumDpiAndRejectsOutOfRangePercent() {
        val lowDpiScreen = ScreenSpec(1920, 1080, densityDpi = 60, autoFps = 30)
        assertEquals(60, DisplayPlan.resolve(lowDpiScreen, ResolutionChoice.Auto, 30, uiScalePercent = 1).dpi)
        assertFailsWith<IllegalArgumentException> {
            DisplayPlan.resolve(screen, ResolutionChoice.Auto, 30, uiScalePercent = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            DisplayPlan.resolve(screen, ResolutionChoice.Auto, 30, uiScalePercent = 101)
        }
    }

    @Test
    fun windowSizePolicyUsesDecorWindowForWindowedProjection() {
        val emulator = ScreenSpec(1280, 800, 160, 30)
        val window = WindowSize(1280, 752)
        assertEquals(
            WindowSize(1280, 752),
            DisplaySizePolicy.choose(emulator, window, null, fullScreen = false, navigationBarHeight = 48, statusBarHeight = 25),
        )
        // 全屏只是额外隐藏导航栏；普通最大化窗口此时可达到物理屏高度。
        assertEquals(
            WindowSize(1280, 800),
            DisplaySizePolicy.choose(emulator, window, null, fullScreen = true, navigationBarHeight = 48, statusBarHeight = 25),
        )
    }

    @Test
    fun windowSizePolicyKeepsSplitAndFreeWindowsAtTheirActualSize() {
        val emulator = ScreenSpec(1280, 800, 160, 30)
        val split = WindowSize(960, 600)
        for (fullScreen in listOf(false, true)) {
            assertEquals(
                split,
                DisplaySizePolicy.choose(emulator, split, WindowSize(1280, 800), fullScreen, 48, 25),
                "fullScreen=$fullScreen",
            )
        }
        val shortWindow = WindowSize(1280, 600)
        assertEquals(
            shortWindow,
            DisplaySizePolicy.choose(emulator, shortWindow, null, fullScreen = true, navigationBarHeight = 48, statusBarHeight = 25),
        )
    }

    @Test
    fun windowSizePolicyUsesSameModeCacheOnlyWhenAppropriate() {
        val emulator = ScreenSpec(1280, 800, 160, 30)
        val fullCache = WindowSize(1280, 800)
        val windowedCache = WindowSize(1280, 730)
        // 当前窗口报告整屏（例如冷启动尚未完成布局、或车机有常驻底栏），下次却选非全屏：
        // 必须使用上次非全屏投屏的真实视图尺寸，不能被 DecorView 的估算值抢先。
        assertEquals(
            windowedCache,
            DisplaySizePolicy.choose(emulator, fullCache, windowedCache, false, 48, 25),
        )
        // 当前保留导航栏，下次选全屏：使用上次全屏实测值，而不是把 752 直接当成全屏画布。
        assertEquals(
            fullCache,
            DisplaySizePolicy.choose(emulator, WindowSize(1280, 752), fullCache, true, 48, 25),
        )
        // 车机有定制底栏：DecorView 报整屏，但上次投屏实测高度更小，仍以实测为准。
        assertEquals(
            WindowSize(1280, 730),
            DisplaySizePolicy.choose(emulator, WindowSize(1280, 800), WindowSize(1280, 730), true, 48, 25),
        )
    }

    @Test
    fun windowSizePolicyRejectsCacheFromAnotherWindowForm() {
        val emulator = ScreenSpec(1280, 800, 160, 30)
        // 上次分屏的窄窗口不能用于现在的最大化全屏。
        assertEquals(
            WindowSize(1280, 800),
            DisplaySizePolicy.choose(emulator, null, WindowSize(960, 600), true, 48, 25),
        )
        // 上次全屏高度不能用于现在的非全屏。
        assertEquals(
            WindowSize(1280, 752),
            DisplaySizePolicy.choose(emulator, null, WindowSize(1280, 800), false, 48, 25),
        )
    }

    @Test
    fun windowSizePolicyWithoutWindowUsesPhysicalScreenOrNavigationFallback() {
        val emulator = ScreenSpec(1280, 800, 160, 30)
        assertEquals(
            WindowSize(1280, 800),
            DisplaySizePolicy.choose(emulator, null, null, true, 48, 25),
        )
        assertEquals(
            WindowSize(1280, 752),
            DisplaySizePolicy.choose(emulator, null, null, false, 48, 25),
        )
    }

    @Test
    fun resolutionSettingRoundTrips() {
        assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(null))
        assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(ResolutionChoice.Auto.toString()))
        for (preset in DisplayPlan.PRESETS) assertEquals(preset, ResolutionChoice.parse(preset.toString()))
        for (bad in listOf("", "1920", "1920x", "x1080", "0x1080", "-1x2", "axb", "1x2x3")) {
            assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(bad), bad)
        }
    }
}
