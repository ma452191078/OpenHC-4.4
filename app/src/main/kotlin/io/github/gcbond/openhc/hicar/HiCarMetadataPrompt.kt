package io.github.gcbond.openhc.hicar

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 处理手机发来的消息元数据弹窗（dataType 531）：
 * - 车机界面在前台时弹出原生 AlertDialog，让用户选「允许/取消」等按钮后回 `MessageDataResp`；
 * - 界面不在前台时不把授权请求晾着（手机在等回包才继续流程），按默认确认按钮回 `MessageDataResp` 并写日志。
 */
class HiCarMetadataPrompt : Application.ActivityLifecycleCallbacks {

    private val handler = Handler(Looper.getMainLooper())
    private var resumed: Activity? = null
    private var activeDialog: AlertDialog? = null

    fun onMessage(json: String, reply: (ByteArray) -> Unit) {
        val msg = HiCarMessageData.parse(json)
        if (msg == null) {
            Log.i(TAG, "收到非弹窗类消息元数据（type 531），原文=${json.trimEnd('\u0000').take(200)}")
            return
        }
        val labels = msg.buttons.joinToString("、") { "${it.slot}:${it.text}" }
        Log.i(TAG, "HiCar 消息元数据弹窗（531）：标题=${msg.title}，正文=${msg.mainText} ${msg.subText}，按钮=[$labels]")
        handler.post { showDialog(msg, reply) }
    }

    private fun showDialog(msg: HiCarMessageData, reply: (ByteArray) -> Unit) {
        val activity = resumed
        if (activity == null || activity.isFinishing) {
            val slot = msg.defaultSlot()
            Log.i(TAG, "界面不在前台，元数据授权弹窗按默认确认按钮（第 $slot 个）回复")
            reply(msg.responseBytes(slot))
            return
        }
        activeDialog?.dismiss()
        var answered = false
        fun answer(slot: Int) {
            if (answered) return
            answered = true
            Log.i(TAG, "元数据弹窗已选择回复按钮 slot=$slot（id=${msg.id}）")
            reply(msg.responseBytes(slot))
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(msg.title.ifBlank { "HiCar 权限申请" })
            .setMessage(
                listOf(msg.mainText, msg.subText).filter { it.isNotBlank() }.joinToString("\n")
                    .ifBlank { "是否允许 HiCar 访问相关数据？" },
            )
            .setCancelable(true)
        val present = msg.buttons.toMapBySlot()
        present[1]?.let { b -> builder.setPositiveButton(b.text) { _, _ -> answer(1) } }
        present[2]?.let { b -> builder.setNegativeButton(b.text) { _, _ -> answer(2) } }
        present[3]?.let { b -> builder.setNeutralButton(b.text) { _, _ -> answer(3) } }
        if (present.isEmpty()) {
            builder.setPositiveButton("确认") { _, _ -> answer(1) }
        }

        val dialog = builder.create()
        dialog.setOnCancelListener { answer(msg.cancelSlot()) }
        dialog.setOnDismissListener {
            if (!answered) answer(msg.cancelSlot())
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        try {
            dialog.show()
        } catch (e: Exception) {
            Log.w(TAG, "弹出元数据授权对话框失败，改按默认确认回复：${e.javaClass.simpleName}")
            if (activeDialog === dialog) activeDialog = null
            answer(msg.defaultSlot())
        }
    }

    private fun List<HiCarMessageButton>.toMapBySlot(): Map<Int, HiCarMessageButton> = associateBy { it.slot }

    override fun onActivityResumed(activity: Activity) {
        resumed = activity
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val TAG = "OpenHC-HiCarMsg"
    }
}
