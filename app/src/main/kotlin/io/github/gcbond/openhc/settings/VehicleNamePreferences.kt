package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit

/**
 * 车辆名称备注和系统蓝牙改名的恢复信息。
 *
 * [customName] 是用户在 OpenHC 里设置的显示名；为空时依次回退到品牌名、车机蓝牙名和身份默认名。
 * [bluetoothOriginalName] 只在本应用成功修改过本机蓝牙名后记录，供清除备注时尽力恢复；
 * 它不是当前蓝牙名，也不参与显示名优先级。
 */
internal class VehicleNamePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    val customName: String?
        get() = prefs.getString(KEY_CUSTOM_NAME, null)?.takeIf { it.isNotBlank() }

    val bluetoothOriginalName: String?
        get() = prefs.getString(KEY_BLUETOOTH_ORIGINAL_NAME, null)?.takeIf { it.isNotBlank() }

    /** 本应用最后一次成功写入的蓝牙名，用来判断当前系统名是否仍待恢复。 */
    val bluetoothAppliedName: String?
        get() = prefs.getString(KEY_BLUETOOTH_APPLIED_NAME, null)?.takeIf { it.isNotBlank() }

    fun setCustomName(name: String?, bluetoothOriginalName: String?, bluetoothAppliedName: String?) {
        prefs.edit {
            if (name.isNullOrBlank()) remove(KEY_CUSTOM_NAME) else putString(KEY_CUSTOM_NAME, name)
            if (bluetoothOriginalName.isNullOrBlank()) {
                remove(KEY_BLUETOOTH_ORIGINAL_NAME)
            } else {
                putString(KEY_BLUETOOTH_ORIGINAL_NAME, bluetoothOriginalName)
            }
            if (bluetoothAppliedName.isNullOrBlank()) {
                remove(KEY_BLUETOOTH_APPLIED_NAME)
            } else {
                putString(KEY_BLUETOOTH_APPLIED_NAME, bluetoothAppliedName)
            }
        }
    }

    private companion object {
        const val FILE = "openhc-vehicle-name"
        const val KEY_CUSTOM_NAME = "custom_name"
        const val KEY_BLUETOOTH_ORIGINAL_NAME = "bluetooth_original_name"
        const val KEY_BLUETOOTH_APPLIED_NAME = "bluetooth_applied_name"
    }
}
