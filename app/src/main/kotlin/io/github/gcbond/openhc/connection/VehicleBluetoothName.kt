package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.util.Log
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus

/** 读取和尽力修改车机本机蓝牙名称；部分 ROM 或新系统权限会拒绝，调用方必须能继续工作。 */
internal object VehicleBluetoothName {
    private const val TAG = "OpenHC-VehicleName"

    @SuppressLint("MissingPermission") // 已捕获 SecurityException；无权限时按读不到处理，不影响连接。
    fun read(context: Context): String? = try {
        adapter(context)?.name?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: RuntimeException) {
        Log.w(TAG, "读取车机蓝牙名失败：${e.javaClass.simpleName}")
        null
    }

    /**
     * 修改本机蓝牙名。`BluetoothAdapter.setName` 从 API 1 就存在，但属于系统设置能力，
     * 普通应用在部分系统上会被权限或 ROM 拒绝；返回 false 时不影响 OpenHC 内的名称覆盖。
     */
    @SuppressLint("MissingPermission")
    fun trySet(context: Context, name: String): Boolean {
        if (name.isBlank()) return false
        return try {
            val adapter = adapter(context) ?: return false
            if (!adapter.isEnabled) return false
            @Suppress("DEPRECATION")
            adapter.setName(name)
        } catch (e: RuntimeException) {
            Log.w(TAG, "修改车机蓝牙名被拒绝：${e.javaClass.simpleName}：${e.message}")
            false
        }
    }

    private fun adapter(context: Context): BluetoothAdapter? = BluetoothStatus.adapter(context)
}
