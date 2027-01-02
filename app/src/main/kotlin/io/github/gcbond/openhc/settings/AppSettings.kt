package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.connection.DisplayPlan

/**
 * 应用设置（SharedPreferences）。改动在下一次连接时生效。任意线程可读写。
 */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 声明给手机的帧率；默认固定 30，0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, DEFAULT_FPS).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = sanitizeUiScalePercent(prefs.getInt(KEY_UI_SCALE, DisplayPlan.DEFAULT_UI_SCALE))
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, sanitizeUiScalePercent(value)) }

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 应用被「设备接入」拉起过：用户在系统框里同意过用本应用打开手机（勾了「默认」之后系统会自动授权）。
     * 这之后（「插线时不再弹窗」开着时）有线会话先等一会儿看系统会不会自动授权，再自己弹授权框，免掉一个多余的框。
     */
    var usbAttachAccepted: Boolean
        get() = prefs.getBoolean(KEY_USB_ATTACH_ACCEPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_USB_ATTACH_ACCEPTED, value) }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    /**
     * 启用有线连接（默认开）：开时首页可以选择有线 / 无线，设置里出现有线相关项，插线拉起的入口生效；
     * 关时只显示无线，插线拉起、开机等插线都不处理。改动在下一次打开首页/设置时生效。
     */
    var wiredEnabled: Boolean
        get() = prefs.getBoolean(KEY_WIRED_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_WIRED_ENABLED, value) }

    /**
     * 已经发给手机、但还没收尾的控制端口；0 表示没有待接管的会话。
     *
     * 车机上插线后喵驾会抢到前台，本应用退到后台被系统清掉，而这时手机已经切成 USB 网卡、正拿着
     * carInfo 里的端口来连车机。新进程如果换端口，手机连不上就只能干等。
     * 发 carInfo 之前记下端口，正常收尾（收到手机连接、或用户停止、或连接彻底结束）时清零。
     */
    var pendingControlPort: Int
        get() = prefs.getInt(KEY_PENDING_PORT, 0)
        set(value) = prefs.edit {
            if (value <= 0) remove(KEY_PENDING_PORT) else putInt(KEY_PENDING_PORT, value)
        }

    companion object {
        /** 只接受设置页列出的界面大小档位，非法值回退默认 100%。 */
        internal fun sanitizeUiScalePercent(value: Int): Int =
            value.takeIf { it in DisplayPlan.UI_SCALE_CHOICES } ?: DisplayPlan.DEFAULT_UI_SCALE

        private const val FILE = "openhc-settings"
        private const val DEFAULT_FPS = 30
        private const val KEY_FPS = "fps"
        private const val KEY_UI_SCALE = "ui_scale_percent"
        private const val KEY_MANUAL_BT = "manual_bluetooth_address"
        private const val KEY_USB_ATTACH_ACCEPTED = "usb_attach_accepted"
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val KEY_FULL_SCREEN = "full_screen"
        private const val KEY_WIRED_ENABLED = "wired_enabled"
        private const val KEY_PENDING_PORT = "pending_control_port"
    }
}
