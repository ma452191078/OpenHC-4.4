package io.github.gcbond.openhc.startup

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log

/** 启动 Wi-Fi 提醒的纯判定逻辑：只在 Wi-Fi 开启且本次进程还没提醒过时提醒一次，不做任何开关动作。 */
internal object WifiStartupReminderPolicy {
    fun shouldRemind(wifiEnabled: Boolean, alreadyReminded: Boolean): Boolean = wifiEnabled && !alreadyReminded
}

/**
 * 启动时检查车机 Wi-Fi 是否开启：开启则弹窗提醒车主「开启 Wi-Fi 可能导致无线连接失败」，由车主手动处理。
 * 绝不调用 `WifiManager.setWifiEnabled`，不自动改变车机网络状态。每次进程冷启动最多弹一次。
 */
class WifiStartupReminder : Application.ActivityLifecycleCallbacks {
    private var alreadyReminded = false
    private var activeDialog: AlertDialog? = null

    override fun onActivityResumed(activity: Activity) {
        if (alreadyReminded || activity.isFinishing) return
        val wifiEnabled = try {
            (activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
        } catch (e: RuntimeException) {
            Log.w(TAG, "读取车机 Wi-Fi 状态失败（${e.javaClass.simpleName}），跳过启动提醒")
            false
        }
        if (!WifiStartupReminderPolicy.shouldRemind(wifiEnabled, alreadyReminded)) {
            alreadyReminded = true
            return
        }
        alreadyReminded = true
        Log.i(TAG, "启动时检测到车机 Wi-Fi 已开启：弹窗提醒车主（不自动关闭 Wi-Fi）")

        val dialog = AlertDialog.Builder(activity)
            .setTitle("车机 Wi-Fi 已开启")
            .setMessage(
                "检测到车机 Wi-Fi 当前是开启状态。\n\n" +
                    "如果要使用无线连接，请关闭 Wi-Fi；如果使用有线连接，可直接忽略此提示。",
            )
            .setPositiveButton("知道了", null)
            .setNegativeButton("去 Wi-Fi 设置") { _, _ ->
                try {
                    activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                } catch (e: RuntimeException) {
                    Log.w(TAG, "打开系统 Wi-Fi 设置失败（${e.javaClass.simpleName}）：${e.message}")
                }
            }
            .setCancelable(true)
            .create()
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        activeDialog = dialog
        try {
            dialog.show()
        } catch (e: Exception) {
            Log.w(TAG, "弹出 Wi-Fi 提醒失败（${e.javaClass.simpleName}）")
            activeDialog = null
        }
    }

    override fun onActivityPaused(activity: Activity) {
        activeDialog?.dismiss()
        activeDialog = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val TAG = "OpenHC-WifiReminder"
    }
}
