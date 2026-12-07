package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log

/**
 * 投屏画面区域。声明给手机的画布必须接近投屏页的真实窗口大小：
 * - 非全屏：保留系统导航栏，使用 DecorView/投屏视图的实际可用尺寸；
 * - 全屏：隐藏状态栏和导航栏，普通最大化窗口可达到物理屏大小，分屏/自由窗口仍按实际窗口；
 * - 两种模式分别缓存实测值，避免切换设置后把另一种模式的高度误用过来。
 */
internal object DisplayArea {
    private const val TAG = "OpenHC-Display"
    private const val PREFS = "openhc-display"

    /** 旧版本只有一份缓存；只把它作为非全屏的历史值，避免全屏首次连接误用偏小高度。 */
    private const val KEY_LEGACY_WIDTH = "content_width"
    private const val KEY_LEGACY_HEIGHT = "content_height"
    private const val KEY_FULL_WIDTH = "full_content_width"
    private const val KEY_FULL_HEIGHT = "full_content_height"
    private const val KEY_WINDOWED_WIDTH = "windowed_content_width"
    private const val KEY_WINDOWED_HEIGHT = "windowed_content_height"
    private const val KEY_SCREEN_WIDTH = "screen_width"
    private const val KEY_SCREEN_HEIGHT = "screen_height"

    /** 本次连接及投屏页使用的全屏设置。 */
    @Volatile
    var activeFullScreen: Boolean = true

    /** 实测的底部导航栏高度（像素）；0 表示尚未测到，最后退回系统资源值。 */
    @Volatile
    var measuredNavigationBarHeight: Int = 0

    /** 当前 DecorView 的实际尺寸（像素），由 Activity 在布局变化时更新。 */
    @Volatile
    private var currentWindow: WindowSize? = null

    @Volatile
    private var fullContent: WindowSize? = null

    @Volatile
    private var windowedContent: WindowSize? = null

    /** 0.0.10 及更早版本留下的旧缓存：没有区分全屏/非全屏，只在升级后两种模式都还没实测时兜底一次。 */
    @Volatile
    private var legacyContent: WindowSize? = null

    @Volatile
    private var cachedScreenSize: WindowSize? = null

    @Volatile
    private var loaded: Boolean = false

    /** 当前程序窗口的实际大小；只接受正数，旧/新 Activity 切换时直接覆盖。 */
    fun recordWindowSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val next = WindowSize(width, height)
        if (currentWindow != next) Log.i(TAG, "程序窗口实际尺寸：${width}x$height")
        currentWindow = next
    }

    /** 按本次全屏设置选择要声明的屏幕参数。 */
    fun screenFor(context: Context, fullScreen: Boolean = activeFullScreen): ScreenSpec {
        loadOnce(context)
        val screen = DeviceInfo.screen(context)
        // 自动连接可能早于 DecorView 第一次布局：getMetrics 的可用区域作为兜底，后续以 View 实测为准。
        val window = currentWindow ?: DeviceInfo.windowSize(context)
        // 历史尺寸只对同一物理分辨率有效；改过分辨率后重新实测，不能沿用旧画布。
        val cachedScreen = cachedScreenSize
        val cacheMatchesScreen = cachedScreen == null || cachedScreen == WindowSize(screen.width, screen.height)
        val cached = if (!cacheMatchesScreen) {
            null
        } else {
            val sameMode = if (fullScreen) fullContent else windowedContent
            sameMode ?: if (fullContent == null && windowedContent == null) legacyContent else null
        }
        val size = DisplaySizePolicy.choose(
            screen = screen,
            window = window,
            cached = cached,
            fullScreen = fullScreen,
            navigationBarHeight = navigationBarHeight(context),
            statusBarHeight = statusBarHeight(context),
        )
        Log.i(
            TAG,
            "画布区域 ${size.width}x${size.height}（全屏=$fullScreen，物理屏=${screen.width}x${screen.height}，" +
                "当前窗口=${window?.let { "${it.width}x${it.height}" } ?: "未知"}" +
                    "（View 实测=${currentWindow?.let { "是" } ?: "否"}），" +
                "上次同模式实测=${cached?.let { "${it.width}x${it.height}" } ?: "无"}）",
        )
        return screen.copy(width = size.width, height = size.height)
    }

    /** 投屏视图布局完成时记录真实尺寸；全屏与非全屏分开保存。 */
    fun recordContentSize(context: Context, width: Int, height: Int, fullScreen: Boolean = activeFullScreen) {
        if (width <= 0 || height <= 0) return
        val screen = DeviceInfo.screen(context)
        val physicalSize = WindowSize(screen.width, screen.height)
        val samePhysicalScreen = cachedScreenSize == physicalSize
        cachedScreenSize = physicalSize
        val next = WindowSize(width, height)
        val previous = if (fullScreen) fullContent else windowedContent
        if (previous == next && samePhysicalScreen) return
        if (fullScreen) fullContent = next else windowedContent = next
        Log.i(TAG, "投屏视图实际尺寸：${width}x$height（全屏=$fullScreen）")
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
                putInt(KEY_SCREEN_WIDTH, screen.width).putInt(KEY_SCREEN_HEIGHT, screen.height)
                if (fullScreen) {
                    putInt(KEY_FULL_WIDTH, width).putInt(KEY_FULL_HEIGHT, height)
                } else {
                    putInt(KEY_WINDOWED_WIDTH, width).putInt(KEY_WINDOWED_HEIGHT, height)
                }
            }.apply()
        } catch (e: RuntimeException) {
            // 存不下就只在本次进程内有效。
        }
    }

    private fun loadOnce(context: Context) {
        if (loaded) return
        loaded = true
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            fullContent = readSize(prefs, KEY_FULL_WIDTH, KEY_FULL_HEIGHT)
            windowedContent = readSize(prefs, KEY_WINDOWED_WIDTH, KEY_WINDOWED_HEIGHT)
            legacyContent = readSize(prefs, KEY_LEGACY_WIDTH, KEY_LEGACY_HEIGHT)
            cachedScreenSize = readSize(prefs, KEY_SCREEN_WIDTH, KEY_SCREEN_HEIGHT)
        } catch (e: RuntimeException) {
            // 读不到就按没有历史实测值处理。
        }
    }

    private fun readSize(prefs: android.content.SharedPreferences, widthKey: String, heightKey: String): WindowSize? {
        val width = prefs.getInt(widthKey, 0)
        val height = prefs.getInt(heightKey, 0)
        return if (width > 0 && height > 0) WindowSize(width, height) else null
    }

    /** 底部导航栏高度：优先用实测值，没有就用系统资源里的默认高度，再没有就是 0。 */
    fun navigationBarHeight(context: Context): Int = systemDimen(context, "navigation_bar_height")

    /** 状态栏高度只用于辨别正常系统栏占位与分屏/自由窗口的大幅尺寸变化。 */
    private fun statusBarHeight(context: Context): Int = systemDimen(context, "status_bar_height")

    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun systemDimen(context: Context, name: String): Int {
        if (name == "navigation_bar_height") {
            measuredNavigationBarHeight.takeIf { it > 0 }?.let { return it }
        }
        val id = context.resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }
}
