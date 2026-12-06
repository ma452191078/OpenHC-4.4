package io.github.gcbond.openhc.input

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.platform.media.MediaKeyForwarder
import io.github.gcbond.openhc.platform.media.MediaKeySession

/**
 * 车机的方向盘、媒体键转给手机（全进程唯一；有线和无线同时只有一个连接）。日志标签 `OpenHC-Keys`。
 *
 * 两个入口共用一个 [MediaKeyForwarder]（配对按下抬起、去掉重复）：
 * - **前台窗口**：主界面先把按键交给 [onWindowKey]，是媒体键、又有能发键的连接就吃掉并转给手机；
 * - **媒体按钮会话**（[MediaKeySession]）：补本应用不在前台（例如回到车机桌面）的情况。只在「按键已就绪」且
 *   「我们替手机拿着媒体焦点」时存在；长期失去媒体焦点（车机收音机等）、手机放弃焦点、连接结束时关掉，
 *   方向盘键交还车机。
 *
 * 连接这边：手机选回了按键、接受了 PLAY 后调 [ready]，收尾时调 [gone]；音频焦点的变化经 [mediaFocus] 报进来
 * （可以早于 [ready]）。公开方法任意线程可调，状态都在主线程上改；[onWindowKey] 只在主线程上调。
 */
object MediaKeys {
    private const val TAG = "OpenHC-Keys"

    /** 一次连接：[label] 用于日志，[send] 把一个按键投到协议线程上发出（不阻塞，主线程上调用）。 */
    class Target(val label: String, val send: (HiSightInput.Key) -> Unit) {
        internal var keysReady = false
        internal var mediaFocus = false
        internal var retired = false
    }

    private val main = Handler(Looper.getMainLooper())

    // 以下只在主线程上访问。
    private val forwarder = MediaKeyForwarder()
    private var appContext: Context? = null
    private var target: Target? = null
    private var session: MediaKeySession? = null
    private var mediaButtonReceiver: BroadcastReceiver? = null
    private var ecarxChecked = false
    private var ecarxDevice = false

    /** 这次连接可以发键了（手机选回了按键事件、接受了 PLAY）。 */
    fun ready(context: Context, target: Target) {
        val app = context.applicationContext ?: context
        main.post {
            if (target.retired) return@post
            appContext = app
            this.target?.takeIf { it !== target }?.let {
                Log.w(TAG, "上一个连接（${it.label}）没报结束，按已结束处理")
                forwarder.ready = false
            }
            this.target = target
            target.keysReady = true
            forwarder.ready = true
            Log.i(TAG, "按键已就绪（${target.label}）：方向盘、媒体键转给手机；替手机拿着媒体焦点：${yesNo(target.mediaFocus)}")
            updateSession("按键就绪")
        }
    }

    /** 连接收尾：不再转键，关掉媒体按钮会话。可重复调用。 */
    fun gone(target: Target) {
        main.post {
            target.retired = true
            target.keysReady = false
            target.mediaFocus = false
            if (this.target !== target) return@post
            this.target = null
            forwarder.ready = false
            Log.i(TAG, "按键停用（${target.label}）：连接结束，媒体键交还车机")
            updateSession("连接结束")
        }
    }

    /** 我们是不是在替手机拿着媒体焦点（音频焦点控制报来的变化）。 */
    fun mediaFocus(target: Target, held: Boolean) {
        main.post {
            if (target.retired || target.mediaFocus == held) return@post
            target.mediaFocus = held
            if (this.target !== target) return@post
            Log.i(TAG, "替手机拿着媒体焦点：${yesNo(held)}（${target.label}）")
            updateSession(if (held) "拿到媒体焦点" else "媒体焦点放掉了")
        }
    }

    /** 投屏参数协商完了（任意线程）：记一行这次能不能转键。 */
    fun negotiated(target: Target, declared: Boolean, keyInput: Boolean) {
        when {
            !declared -> Log.i(TAG, "（${target.label}）设置里关了方向盘切歌，这次没声明按键")
            keyInput -> Log.i(TAG, "（${target.label}）手机选回了按键事件，手机接受 PLAY 后开始转键")
            else -> Log.w(TAG, "（${target.label}）手机没选回按键事件或没给回控端口：这次方向盘切歌不可用，投屏照常")
        }
    }

    /**
     * 协议线程上把一个按键交给会话（[send] 是会话的 sendInput），写一行发出了多少字节。不合法或顺序不对只记日志、
     * 不影响连接。不走触摸那条路：那边按触摸是否就绪放行，出错还会清掉触摸状态。
     */
    fun sendNow(label: String, key: HiSightInput.Key, send: (HiSightInput) -> List<SessionOutput>): List<SessionOutput> {
        val what = "${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} ${MediaKeyForwarder.label(key.keyCode)}"
        return try {
            val outputs = send(key)
            val bytes = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
            if (bytes > 0) {
                Log.i(TAG, "（$label）回控连接写出按键包：$what，$bytes 字节")
            } else {
                Log.w(TAG, "（$label）$what 没发出：回控连接还没就绪或会话已结束")
            }
            outputs
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "（$label）$what 没发出：${e.message}")
            emptyList()
        }
    }

    /**
     * 主界面收到的按键（主线程，在交给界面之前）。返回 true 表示吃掉了（转给了手机，或是已转过的按键的后续），
     * 调用方不要再往下派；返回 false 照常处理。
     */
    fun onWindowKey(event: KeyEvent): Boolean {
        if (event.keyCode !in MediaKeyForwarder.KEY_CODES) return false
        return handle(event, MediaKeyForwarder.Source.WINDOW)
    }

    // ---------------- 主线程 ----------------

    private fun handle(event: KeyEvent, source: MediaKeyForwarder.Source): Boolean {
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val result = forwarder.onKey(event.keyCode, down, event.repeatCount, event.eventTime)
        if (event.repeatCount == 0) {
            Log.i(
                TAG,
                "收到 ${MediaKeyForwarder.label(event.keyCode)} ${if (down) "按下" else "抬起"}，来自${source.label}：" +
                    "${result.note}${if (result.handled) "" else "（不吃掉）"}",
            )
        }
        deliver(result)
        return result.handled
    }

    private fun deliver(result: MediaKeyForwarder.Result) {
        if (result.keys.isEmpty()) return
        val current = target ?: return
        for (key in result.keys) {
            Log.i(
                TAG,
                "发给手机（${current.label}）：${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"} " +
                    MediaKeyForwarder.label(key.keyCode),
            )
            current.send(key)
        }
    }

    /**
     * 按键转发的三条路都在这里开关：
     * - 前台窗口和 MediaSession 处理标准媒体键，所有车型行为不变。
     * - 只有识别为 ECARX/吉利相关系统的车机，才额外注册 MEDIA_BUTTON 接收器。部分帝豪方向盘键被系统
     *   按键策略吃掉，但会以自定义键码的有序广播发出；其他车型不注册高优先级接收器，避免误吞媒体键。
     * - MediaSession 只在 API 21+ 且我们替手机拿着媒体焦点时存在，处理标准媒体键、不在前台的情况。
     */
    private fun updateSession(why: String) {
        val current = target
        val keysReady = current != null && current.keysReady

        if (keysReady && mediaButtonReceiver == null && isEcarxDevice()) {
            val context = appContext
            if (context != null) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (isOrderedBroadcast && onMediaButtonBroadcast(intent)) abortBroadcast()
                    }
                }
                val filter = IntentFilter(Intent.ACTION_MEDIA_BUTTON)
                filter.priority = MEDIA_BUTTON_PRIORITY
                try {
                    // 只接收系统广播；targetSdk 34 起动态注册必须明确导出标志。
                    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    mediaButtonReceiver = receiver
                    Log.i(TAG, "已注册 ECARX 方向盘自定义键广播（$why）：优先级 $MEDIA_BUTTON_PRIORITY")
                } catch (e: Exception) {
                    Log.w(TAG, "注册 ECARX 方向盘键广播接收器失败（${e.javaClass.simpleName}：${e.message}）")
                }
            }
        } else if ((!keysReady || !ecarxDevice) && mediaButtonReceiver != null) {
            try {
                mediaButtonReceiver?.let { appContext?.unregisterReceiver(it) }
            } catch (e: Exception) {
                Log.w(TAG, "注销方向盘键广播接收器失败（${e.javaClass.simpleName}：${e.message}）")
            }
            mediaButtonReceiver = null
            Log.i(TAG, "注销 ECARX 方向盘键广播接收器（$why）：方向盘键交还车机")
        }

        val want = keysReady && current?.mediaFocus == true
        val open = session
        if (want && open == null) {
            val context = appContext ?: return
            // MediaSession 是 API 21 才有；安卓 4.4 上没有它，前台窗口仍可处理标准媒体键。
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            session = try {
                MediaKeySession(context, SESSION_TAG, SessionListener)
            } catch (e: RuntimeException) {
                Log.w(TAG, "建媒体按钮会话失败（${e.javaClass.simpleName}：${e.message}），只能在投屏页前台时转键")
                null
            }
            if (session != null) Log.i(TAG, "建媒体按钮会话（$why）：不在前台时按方向盘也转给手机")
        } else if (!want && open != null) {
            open.close()
            session = null
            Log.i(TAG, "关媒体按钮会话（$why）：不在前台时方向盘键交还车机")
        }
    }

    /** 机型只识别一次；包存在作为 Build 字段被 ROM 改写时的兜底，不绑定具体车型年份。 */
    private fun isEcarxDevice(): Boolean {
        appContext?.let { context ->
            if (!ecarxChecked) {
                val byBuild = MediaKeyForwarder.isEcarxDevice(
                    Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE,
                    Build.PRODUCT, Build.HARDWARE, Build.BOARD, Build.DISPLAY, Build.FINGERPRINT,
                )
                val byService = try {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(ECARX_SERVICE_PACKAGE, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (e: RuntimeException) {
                    Log.w(TAG, "查询 ECARX 系统服务包失败：${e.javaClass.simpleName}：${e.message}")
                    false
                }
                ecarxDevice = byBuild || byService
                ecarxChecked = true
                Log.i(
                    TAG,
                    "ECARX 方向盘键适配：${if (ecarxDevice) "启用" else "不启用"}" +
                        "（机型特征=$byBuild，系统服务包=$byService；${Build.MANUFACTURER} / ${Build.BRAND} / " +
                        "${Build.MODEL} / ${Build.DEVICE} / ${Build.HARDWARE}）",
                )
            }
        }
        return ecarxDevice
    }

    /** 只处理 ECARX 自定义键码，其他事件立刻放行；翻译为标准键后复用完整的按下/抬起状态机。 */
    private fun onMediaButtonBroadcast(intent: Intent): Boolean {
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? KeyEvent ?: return false
        val standardKeyCode = MediaKeyForwarder.standardKeyForEcarx(event.keyCode) ?: return false
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val result = forwarder.onKey(standardKeyCode, down, event.repeatCount, event.eventTime)
        if (!result.handled) {
            Log.i(TAG, "收到 ECARX ${MediaKeyForwarder.label(event.keyCode)} 广播，但${result.note}（不拦截）")
            return false
        }
        Log.i(
            TAG,
            "收到 ECARX ${MediaKeyForwarder.label(event.keyCode)} ${if (down) "按下" else "抬起"}：" +
                "${result.note}，转给手机",
        )
        deliver(result)
        return true
    }

    private object SessionListener : MediaKeySession.Listener {
        override fun onMediaKey(event: KeyEvent): Boolean = handle(event, MediaKeyForwarder.Source.SESSION)

        override fun onCommand(command: MediaKeyForwarder.Command) {
            val result = forwarder.onCommand(command)
            Log.i(TAG, "收到播放控制命令 ${MediaKeyForwarder.label(command.keyCode)}，来自媒体会话：${result.note}")
            deliver(result)
        }
    }

    private fun yesNo(value: Boolean) = if (value) "是" else "否"

    private const val SESSION_TAG = "OpenHC"

    /** 系统 AudioService 的 MEDIA_BUTTON 接收器优先级是 1000；用 2000 保证先拿到车机自定义键。 */
    private const val MEDIA_BUTTON_PRIORITY = 2000
    private const val ECARX_SERVICE_PACKAGE = "com.ecarx.dim_interaction"
}
