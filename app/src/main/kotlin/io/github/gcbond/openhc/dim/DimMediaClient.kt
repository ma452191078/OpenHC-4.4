package io.github.gcbond.openhc.dim

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.ecarx.dim_interaction.bussiness.bean.IAdapterDI
import com.ecarx.dim_interaction.bussiness.bean.IMediaDI
import com.ecarx.dim_interaction.bussiness.bean.IMediaDiListener
import com.ecarx.dim_interaction.bussiness.bean.INavigationDI
import com.ecarx.dim_interaction.bussiness.bean.Media
import com.ecarx.dim_interaction.bussiness.bean.Turn

/**
 * 一条要投到仪表盘的媒体信息。[coverPath] 传本机图片的绝对路径（会以 file:// 交给车机服务端读取）。
 */
data class DimMediaInfo(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val playing: Boolean = true,
    val coverPath: String? = null,
    /** 音源类型：0 本地 / 1 USB / 2 蓝牙 / 3 FM / 4 AM / 5 AUX / 6 在线 / 7 USB2 / 8 播客。 */
    val mediaType: Int = MEDIA_TYPE_ONLINE,
) {
    companion object {
        const val MEDIA_TYPE_ONLINE = 6
    }
}

/**
 * 仪表盘多媒体信息投放（ECARX DiServer）。
 *
 * 链路：绑定 com.ecarx.dim_interaction/.server.DiServer（exported，无权限）→ 取 IMediaDI
 * → updateMediaSourceList / updateCurrentSourceType / updateMediaInfo / updateCurrentProgress。
 * 服务端再把媒体帧经 carsignal 发给仪表盘。
 *
 * 注意两个车机侧特性（已实测）：
 * - onBind 只在首个客户端绑定时调用一次，之后所有绑定方复用当时缓存的 binder，可能是 IAdapterDI
 *   也可能是 IMediaDI，所以先试 IAdapterDI.getIMediaDI() 再退回 IMediaDI。
 * - 媒体类型用 0–8 原始值，不是客户端 SDK 的 768+ 映射；本应用统一报「在线」(6)。
 *
 * 非 ECARX 车机上绑定直接失败，只记一条日志，不影响其它功能。所有 binder 调用都在自己的线程上。
 */
class DimMediaClient(context: Context) {
    private val app: Context = context.applicationContext
    private val thread = HandlerThread("OpenHC-Dim")
    private val handler: Handler by lazy {
        thread.start()
        Handler(thread.looper)
    }

    @Volatile
    private var mediaDI: IMediaDI? = null

    @Volatile
    private var navigationDI: INavigationDI? = null

    /** 还没连上时先记下最新一条，连上后补发。 */
    @Volatile
    private var pending: DimMediaInfo? = null

    @Volatile
    private var pendingTurn: Turn? = null

    private var lastSignature: String? = null
    private var lastTurnSignature: String? = null
    private var bindRequested = false
    private var listener: IMediaDiListener? = null

    /** 仪表盘（方向盘）切音源回调，在 binder 线程上调用；为 null 时不注册监听。 */
    @Volatile
    var onSwitchSource: ((Int) -> Unit)? = null
        set(value) {
            field = value
            post { registerListener() }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            post { onConnected(service) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mediaDI = null
            navigationDI = null
        }
    }

    /** 绑定仪表盘服务；重复调用无副作用。 */
    fun start() {
        if (bindRequested) return
        bindRequested = bindDiServer(APP_TYPE_TOTAL)
        if (!bindRequested) {
            bindRequested = bindDiServer(APP_TYPE_MEDIA)
        }
        if (!bindRequested) Log.i(TAG, "本机没有 ECARX 仪表盘服务，跳过")
    }

    private fun bindDiServer(appType: String): Boolean {
        val intent = Intent().apply {
            component = ComponentName(SERVICE_PACKAGE, SERVICE_CLASS)
            putExtra(EXTRA_APP_TYPE, appType)
        }
        return try {
            app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            Log.i(TAG, "绑定仪表盘服务失败（app_type=$appType）：${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    /** 推送当前媒体信息；内容没变时只更新进度。任意线程可调。 */
    fun update(info: DimMediaInfo) {
        pending = info
        post { push(info) }
    }

    /** 推送一条导航转向（turnState=3 表示结束并清除导航卡片）。任意线程可调。 */
    fun updateNavigation(turn: Turn) {
        pendingTurn = turn
        post { pushTurn(turn) }
    }

    /**
     * 心跳重发当前媒体与导航卡片（不受去重签名限制）。
     * 车机仪表在用车模式切换/模板重握手后会清掉卡片，而 DiServer 的导航投屏不参与重发，
     * 车机自己的媒体中心也可能在抢焦点后把媒体卡片顶掉，靠定时重发把内容补回仪表。
     */
    fun refreshDisplayed(media: Boolean, navigation: Boolean) {
        post {
            if (media) pending?.let { push(it, force = true) }
            if (navigation) pendingTurn?.takeIf { it.turnState == NAV_STATE_GUIDANCE }?.let { pushTurn(it, force = true) }
        }
    }

    /** 只更新播放进度（毫秒）。任意线程可调。 */
    fun updateProgress(positionMs: Long) {
        post {
            val di = mediaDI ?: return@post
            try {
                di.updateCurrentProgress(positionMs)
            } catch (t: Throwable) {
                Log.w(TAG, "更新进度失败：${t.javaClass.simpleName}")
            }
        }
    }

    /**
     * 新连接开始/旧连接结束：清掉去重签名缓存，下次收到同样内容也会重新推一遍。
     * 不清的话重连后播放同一首歌（歌名、歌手、播放状态都和上次一样）会被当成重复内容跳过，仪表一直不显示。
     */
    fun resetSessionCache() {
        post {
            lastSignature = null
            lastTurnSignature = null
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun onConnected(binder: IBinder) {
        val descriptor = interfaceDescriptorOf(binder)
        var media: IMediaDI? = null
        var nav: INavigationDI? = null
        // DiServer.onBind 只执行一次并缓存 binder：优先按官方 SDK 的整包接口同时取媒体与导航子接口。
        if (descriptor != DESC_NAV) {
            try {
                IAdapterDI.Stub.asInterface(binder)?.getIMediaDI()?.let { b ->
                    val bd = interfaceDescriptorOf(b.asBinder())
                    if (bd == null || bd == DESC_MEDIA) media = b
                }
            } catch (t: Throwable) {
                Log.d(TAG, "整包接口 getIMediaDI 不可用：${t.javaClass.simpleName}")
            }
        }
        if (descriptor != DESC_MEDIA) {
            try {
                IAdapterDI.Stub.asInterface(binder)?.getINavigationDI()?.let { b ->
                    val bd = interfaceDescriptorOf(b.asBinder())
                    if (bd == null || bd == DESC_NAV) nav = b
                }
            } catch (t: Throwable) {
                Log.d(TAG, "整包接口 getINavigationDI 不可用：${t.javaClass.simpleName}")
            }
        }
        if (media == null && descriptor != DESC_NAV) {
            media = try { IMediaDI.Stub.asInterface(binder) } catch (_: Throwable) { null }
        }
        if (nav == null && descriptor != DESC_MEDIA) {
            nav = try { INavigationDI.Stub.asInterface(binder) } catch (_: Throwable) { null }
        }
        mediaDI = media
        navigationDI = nav
        if (media == null && nav == null) {
            Log.w(TAG, "仪表盘 binder 既不是 IAdapterDI 也不是媒体/导航接口：$descriptor")
            return
        }
        try {
            registerListener()
            pending?.let { push(it) }
            pendingTurn?.let { pushTurn(it) }
            Log.i(TAG, "仪表盘通道已连上：媒体=${media != null}，导航=${nav != null}")
        } catch (t: Throwable) {
            Log.w(TAG, "仪表盘通道初始化失败：${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun interfaceDescriptorOf(binder: IBinder?): String? =
        try {
            binder?.interfaceDescriptor
        } catch (_: Throwable) {
            null
        }

    private fun registerListener() {
        val callback = onSwitchSource ?: return
        val di = mediaDI ?: return
        val stub = object : IMediaDiListener.Stub() {
            override fun switchSource(sourceType: Int) {
                callback(sourceType)
            }
        }
        try {
            di.registerListener(stub)
            listener = stub
        } catch (t: Throwable) {
            Log.w(TAG, "注册仪表盘反控失败：${t.javaClass.simpleName}")
        }
    }

    private fun push(info: DimMediaInfo, force: Boolean = false) {
        val di = mediaDI ?: return
        val signature = "${info.title}\u0000${info.artist}\u0000${info.album}\u0000" +
            "${info.playing}\u0000${info.durationMs}\u0000${info.coverPath}"
        val changed = signature != lastSignature
        if (changed || force) {
            lastSignature = signature
            val media = Media().apply {
                baseMediaType = info.mediaType
                basePlayState = if (info.playing) 1 else 0
                baseCurrentTime = info.positionMs
                baseTotalTime = info.durationMs
                playIcon1 = if (info.playing) 1 else 0
                albumCover2 = info.coverPath?.let { Uri.parse("file://$it") }
                currentSource8 = " "
                albumName9 = info.album
                songTitle10 = info.title
                artistName11 = info.artist
                sourceIcon17 = info.mediaType
            }
            try {
                // 只在真要显示媒体信息时才动仪表；不声明音源菜单、不切当前音源，
                // 免得把车机自己的蓝牙音乐/多媒体显示顶掉（4.4 车机上这两项本来就能在仪表显示歌名）。
                di.updateMediaInfo(media)
                if (changed) {
                    Log.i(TAG, "仪表盘媒体信息已更新：${info.title} - ${info.artist}")
                } else {
                    Log.d(TAG, "仪表盘媒体信息已重发：${info.title} - ${info.artist}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "更新媒体信息失败：${t.javaClass.simpleName} ${t.message}")
                return
            }
        }
        try {
            di.updateCurrentProgress(info.positionMs)
        } catch (e: RemoteException) {
            Log.w(TAG, "更新进度失败：${e.javaClass.simpleName}")
        }
    }

    private fun pushTurn(turn: Turn, force: Boolean = false) {
        val di = navigationDI ?: return
        val signature = "${turn.turnState}\u0000${turn.arrow2}\u0000${turn.streetName3}\u0000" +
            "${turn.distance5}\u0000${turn.timeEstimated7}\u0000${turn.distanceToNextGuidance9}"
        val changed = signature != lastTurnSignature
        if (!changed && !force) return
        try {
            di.turnByTurn(turn)
            lastTurnSignature = signature
            if (changed) {
                Log.i(TAG, "仪表盘导航已更新：state=${turn.turnState} arrow=${turn.arrow2} 路名=${turn.streetName3} 下一点=${turn.distanceToNextGuidance9}m 终点=${turn.distance5}m")
            } else {
                Log.d(TAG, "仪表盘导航已重发：state=${turn.turnState} arrow=${turn.arrow2} 路名=${turn.streetName3}")
            }
        } catch (t: Throwable) {
            // 必须兜住 Error（例如 ROM 同名类链接差异），绝不能让协议线程未捕获闪退整个应用。
            Log.w(TAG, "推送仪表盘导航失败：${t.javaClass.name} ${t.message}")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Dim"
        const val SERVICE_PACKAGE = "com.ecarx.dim_interaction"
        const val SERVICE_CLASS = "com.ecarx.dim_interaction.server.DiServer"
        const val EXTRA_APP_TYPE = "app_type"

        /** 官方客户端 SDK 统一使用的整包 app_type，可同时拿到 IAdapterDI 的媒体和导航接口。 */
        const val APP_TYPE_TOTAL = "com.ecarx.di_server"
        const val APP_TYPE_MEDIA = "com.ecarx.media_center"

        const val DESC_MEDIA = "com.ecarx.dim_interaction.bussiness.bean.IMediaDI"
        const val DESC_NAV = "com.ecarx.dim_interaction.bussiness.bean.INavigationDI"

        /** 导航卡片“导航中”状态（turnState=1）；结束清卡是 3，心跳只重发导航中的卡片。 */
        const val NAV_STATE_GUIDANCE = 1
    }
}
