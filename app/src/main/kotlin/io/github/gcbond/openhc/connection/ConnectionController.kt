package io.github.gcbond.openhc.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.BrandIcon
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.connection.stack.UsbSocketRunner
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.hicar.HicarMetadataPolicy
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredNetwork
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.settings.WiredRoute
import io.github.gcbond.openhc.settings.WiredRoutePolicy
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、查 VPN 授权、打开信任库、定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务；用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机
 *    （监听事先绑在通配地址上，网卡就绪时不用再绑）；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    // 4.4 fork：noBackupFilesDir 是安卓 5 起才有；更早的系统退回 filesDir（本应用清单里 allowBackup=false，不参与备份，等价）。
    private val trustDir by lazy {
        File(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) app.noBackupFilesDir else app.filesDir,
            TRUST_DIR,
        )
    }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false

    /** 用户在手机插着时点了「停止」：界面回到前台时不再自动开始（见 [startIfPlugged]）。只在调度线程上读写。 */
    private var stoppedWhilePlugged = false
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 未发 carInfo 前瞬时失败的有界重试计数与受管延时任务（用户停止/新插线/手动开始时取消或清零）。 */
    private var preCarRetryCount = 0
    private var preCarRetry: Runnable? = null

    /** 有线音频死软恢复的连续重试次数：仅在收到新的可播放音频包或用户手动重开时清零，防「有画面没声音」高频死循环。 */
    private var wiredAudioRecoveryStreak = 0
    private var lastSeenWiredAudioAt = 0L

    /** 串行收尾后台线程：避免 SocketRunner.close()（最长约 6s）阻塞调度线程。 */
    private val teardownExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-Wired-Teardown").apply { isDaemon = true }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    /** 触摸被丢弃的日志每次连接只记第一次（免得每次触摸刷屏）；每次开始连接时重置。 */
    private val droppedNoTarget = java.util.concurrent.atomic.AtomicBoolean(false)
    private val droppedNotReady = java.util.concurrent.atomic.AtomicBoolean(false)

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start() = post {
        cancelPreCarRetry()
        preCarRetryCount = 0
        wiredAudioRecoveryStreak = 0
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.BUTTON)
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post {
        // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
        if (gateOpen()) {
            stoppedWhilePlugged = false
            preCarRetryCount = 0
            wiredAudioRecoveryStreak = 0
            cancelPreCarRetry()
        }
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = attempt == null && !connectionWanted && gateOpen()
        mainHandler.post { result(real) }
    }

    /**
     * 界面回到前台时：手机插着、没在连接、闸门开着、用户也没在这次插入上点过「停止」，就在主线程上调 [start]（当作刚插上）。
     */
    fun startIfPlugged(start: () -> Unit) = post {
        if (!phonePresent()) {
            stoppedWhilePlugged = false
            return@post
        }
        if (attempt == null && !connectionWanted && !stoppedWhilePlugged && gateOpen()) {
            Log.i(TAG, "界面回到前台时手机插着：当作刚插上")
            mainHandler.post(start)
        }
    }

    /** 车机上插着华为 / 荣耀手机（首页据此给出「连接插着的手机」）。任意线程可调。 */
    fun phonePlugged(): Boolean = phonePresent()

    /**
     * 界面回到前台：正在等 USB 授权的话补一次。
     *
     * 车机上插线常被别的应用抢到前台，用户去关掉它时系统的授权框会被当成「取消」，或者用户压根没点。
     * 这里让平台层立刻复查授权、没给就重新弹框，用户不用自己发现「卡住了」再去拔线。
     */
    fun onUiForeground() = post {
        attempt?.wired?.onUiForeground()
    }

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() = post {
        if (attempt != null) return@post
        cancelPreCarRetry()
        preCarRetryCount = 0
        wiredAudioRecoveryStreak = 0
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /**
     * 用户从首页点「回到投屏画面」：清掉暂停标记，并请手机把 HiCar 切回前台（dataType 532，Background=false）。
     * 不这样做的话手机还停在后台状态，再点车辆品牌图标不会再发暂停通知。
     */
    fun projectionForeground() = post {
        apply(ConnectionSignal.ProjectionForeground)
        val current = attempt ?: return@post
        if (current.tearingDown || current.finished) return@post
        Log.i(TAG, "回到投屏画面：请手机把 HiCar 切回前台")
        current.post {
            current.session.sendDeviceData(1L, HICAR_TYPE_PROJECT_ACTION, PROJECT_ACTION_FOREGROUND)
        }
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        connectionWanted = false
        cancelPreCarRetry()
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        Log.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        cancelPreCarRetry()
        preCarRetryCount = 0
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                Log.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: run {
            if (droppedNoTarget.compareAndSet(false, true)) Log.w(TAG, "触摸被丢弃：当前没有连接（只记一次）")
            return
        }
        if (!current.inputReady) {
            if (droppedNotReady.compareAndSet(false, true)) {
                Log.w(TAG, "第 ${current.id} 次连接的触摸被丢弃：回控还没就绪（只记一次）")
            }
            return
        }
        // TUN 模式走内核执行器（submitInput 是优先队列，输入要抢先于投屏数据）；
        // 用户态协议栈模式走 usbRunner，它没有优先队列，等价的 submit 即可。
        if (!current.userStackMode) {
            current.runner.submitInput {
                try {
                    current.session.sendInput(input)
                } catch (e: IllegalStateException) {
                    // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                    Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                    mutableTouchResets.update { it + 1 }
                    emptyList()
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                    emptyList()
                }
            }
        } else {
            current.usbRunner?.submit {
                try {
                    current.session.sendInput(input)
                } catch (e: IllegalStateException) {
                    Log.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                    mutableTouchResets.update { it + 1 }
                    emptyList()
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "触摸不合法，丢弃：${e.message}")
                    emptyList()
                }
            }
        }
    }

    /**
     * 调试探针：在当前的设备控制连接上发一条 `$` 记录（例如 HiCar 元数据请求 dataType=514）。
     * 没有连接、设备控制连接还没加密时什么都不做。任意线程可调。
     */
    fun sendDeviceData(module: Long, type: Int, data: ByteArray) {
        val current = inputTarget ?: return
        Log.i(TAG, "发送设备数据：module=$module type=$type ${data.size} 字节")
        current.post { current.session.sendDeviceData(module, type, data) }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }
    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        cancelPreCarRetry()
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        Log.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        cancelPreCarRetry()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        Log.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 有线走哪条路由设置决定（自动 / 总是 TUN / 总是用户态协议栈，见 WiredRoutePolicy）。
        // VPN 授权不是前提：自动模式下没授权就降级到用户态协议栈。这里只记一笔，方便对着诊断日志看这次走的是哪条路。
        val vpnGranted = VpnConsent.isGranted(app)
        val wiredRoute = WiredRoutePolicy.decide(WiredNetworkPreferences(app).mode, vpnGranted)
        Log.i(TAG, "VPN 授权：${if (vpnGranted) "有" else "无"}；有线方式：${wiredRoute.reason}")
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
        val fullScreen = settings.fullScreen
        // 先写入本次的全屏设置：screenFor 首次连接时要按它决定画布是否扣导航栏（全屏开=整屏，不留黑边）。
        DisplayArea.activeFullScreen = fullScreen
        val uiScalePercent = settings.uiScalePercent
        val display = try {
            DisplayPlan.resolve(DisplayArea.screenFor(app, fullScreen), ResolutionChoice.Auto, settings.fps, uiScalePercent)
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        val clarity = ClarityPreferences(app).clarity
        // 上次发出去的 carInfo 还没收尾（进程被杀过）：必须复用那个端口，手机是拿它来连的，换端口连不上。
        val resumePort = settings.pendingControlPort
        val port = if (resumePort > 0) {
            Log.i(TAG, "接管上次没完成的连接：复用控制端口 $resumePort（手机可能已经切成 USB 网卡）")
            resumePort
        } else {
            try {
                pickControlPort()
            } catch (e: IOException) {
                return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
            }
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
                // 「设置 → 车辆品牌」选中的车标作为品牌图标回传（dataType 502）；「默认」时为 null。
                brandIcon = BrandIcon.load(app),
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, identity, config, grace, resumePort)
        attempt = current
        lastSeenWiredAudioAt = 0L
        watchWiredAudioFlow(current)
        inputTarget = current
        droppedNoTarget.set(false)
        droppedNotReady.set(false)
        Log.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${uiScalePercent}%）GOP ${display.gop}" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        Log.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        Log.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        Log.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        // 用户态协议栈模式下 runner 不能启：它会把 session 启动掉（一个 session 只能 start 一次），
        // 而且它监听的端口在内核里，手机经 USB 网卡发来的连接到不了那儿。
        // 那条路要等手机切成 USB 网卡、WiredSession 把链路交上来才建 UsbSocketRunner。
        // 必须用 startWired 里同一个判定结果（设置说了算），不能只看 VPN 授权：
        // 设置选「用户态协议栈」但授权还在时，!vpnGranted 是 false，会先启内核 runner，
        // 接着 startWired 又建 UsbSocketRunner 调 session.start，撞「start 只能调用一次」直接死。
        current.route = wiredRoute
        current.userStackMode = wiredRoute.userStack
        apply(ConnectionSignal.AttemptStarted(current.id))
        if (current.userStackMode) {
            // 用户态协议栈模式下没有内核监听，等不来 ControlListening 事件，必须自己先把有线流程推起来：
            // 发 carInfo 让手机切成 USB 网卡 → 链路交上来 → 才建 UsbSocketRunner（它会调用 session.start，
            // 那个 Listen 动作由它自己在用户态栈上开，端口就是 carInfo 里这个）。
            startWired(current, port)
        } else {
            current.runner.start()
        }
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        Log.w(TAG, "不能开始：$notice")
        connectionWanted = false
        cancelPreCarRetry()
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
        /** 接管上一次没完成的连接时要复用的控制端口；0 表示正常从头开始。 */
        val resumePort: Int = 0,
    ) {
        val sink = ForwardingSink()

        /** 已经拿到手机的元数据能力应答（514），不用再重试。 */
        var metadataGranted = false

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id") { key ->
            if (!tearingDown) post { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         */
        val audio: AudioOutput = AudioOutput(
            app, id,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            tellPhone = { change -> post { session.sendAudioFocus(change) } },
            onChannelSuspect = { consecutive -> onAudioChannelSuspect(this@Attempt, consecutive) },
        )

        /** 本轮 teardown 是「音频死原地软恢复」触发的：静默断 socket（不发 TEARDOWN）并临时豁免物理拔插闸门。 */
        var softAudioRecovering = false

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        val session: ReceiverSession = ReceiverSession(config, sink, audio, mic)

        /**
         * 有线连接的用户态协议栈执行器。
         *
         * 只有 [WiredSessionConfig.NetworkMode.USER_STACK] 模式才会创建：那时没有 TUN，
         * 由它自己从 USB 网卡读帧、跑 TCP、把数据交给 [session]。
         * 无线连接和 TUN 模式都是 null，走 [runner]。
         */
        var usbRunner: UsbSocketRunner? = null

        /**
         * 这次连接的有线部分走用户态协议栈。
         *
         * 这时 [runner] 全程不启动：一个 [session] 只能被 start 一次，两个执行器都启会撞车；
         * 而且 [runner] 用的是内核 socket，手机在 USB 网卡上的流量根本到不了它，启了也没用。
         * 协议线程、收发、定时全由 [usbRunner] 一个人管。
         */
        var userStackMode: Boolean = false

        /** 这次连接定的有线路由（设置 + VPN 授权一起决定）；[userStackMode] 与它同源。 */
        var route: WiredRoute = WiredRoute(userStack = false, reason = "")

        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Session-$id", log = { Log.i(TAG_SESSION, "[$id] $it") }),
        )

        /**
         * 把任务投到当前真正在跑的那个执行器上。
         *
         * 上层（触摸、媒体键、音频焦点、麦克风）只认这个入口，不关心走的是 TUN 还是用户态协议栈。
         * 用户态协议栈模式要等手机切成 USB 网卡、[usbRunner] 建好才开始收任务；在那之前丢掉即可
         * （那时会话还没连上手机，输入本来也没意义）。
         */
        fun post(task: (Long) -> List<SessionOutput>) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            (usbRunner ?: return).submit(task)
        }

        init {
            mic.attach { bytes, done ->
                post { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) {
            // 这台车机的 Flyme 关了 D 级日志；排查元数据时临时按 Info 记录，方便看手机上报了什么。
            if (LOG_SESSION_DIAGNOSTICS) Log.i(TAG_SESSION, "[${current.id}] $event") else Log.d(TAG_SESSION, "[${current.id}] $event")
        } else {
            Log.i(TAG_SESSION, "[${current.id}] $event")
        }
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        val decoder = current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
            current.videoDecoder = it
            current.sink.target = it
            mutableDecoder.value = it
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                Log.i(
                    TAG,
                    "第 ${current.id} 次连接的协商结果：触控 ${if (event.video.touchInput) "协商到" else "未协商到"}，" +
                        "按键 ${if (event.video.keyInput) "协商到" else "未协商到"}，" +
                        "画布 ${event.video.width}x${event.video.height}@${event.video.fps}",
                )
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            is SessionEvent.VideoStarted ->
                Log.i(TAG, "第 ${current.id} 次有线连接投屏成功：配对凭据已保留，后续插入手机会自动连接")
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                Log.i(
                    TAG,
                    "第 ${current.id} 次连接：回控就绪=${current.inputReady}" +
                        "（触控协商 ${current.touchNegotiated}，正在断开 ${current.tearingDown}）",
                )
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            // HiCar 元数据：加密连上后先查一次能力，手机之后才会推 515（曲目/进度）。
            is SessionEvent.DeviceSessionReady -> requestHiCarMetadata(current)
            is SessionEvent.MetadataCapability -> {
                current.metadataGranted = true
                (app as? OpenHcApp)?.hicarMedia?.onCapability(event.json)
            }
            is SessionEvent.MediaMetadata -> {
                current.metadataGranted = true
                (app as? OpenHcApp)?.hicarMedia?.onMetadata(event.json)
            }
            is SessionEvent.NavigationMetadata -> {
                current.metadataGranted = true
                (app as? OpenHcApp)?.hicarMedia?.onNavigation(event.json)
            }
            is SessionEvent.NavigationFocus -> (app as? OpenHcApp)?.hicarMedia?.onNavigationFocus(event.json)
            is SessionEvent.MessageMetadata -> (app as? OpenHcApp)?.hicarMetadataPrompt?.onMessage(event.json) { bytes ->
                current.post { current.session.sendDeviceData(event.module, HICAR_TYPE_MESSAGE_METADATA, bytes) }
            }
            else -> Unit
        }
    }

    /**
     * 查询 HiCar 可开放的元数据类型（dataType 514，module 1）。手机之后才会推 515（曲目/进度）和 517（导航）。
     *
     * 刚加密完就发时手机有时还不接（实测第一发没有应答），隔 2s、5s 再补发；之后每 15s 继续补发直到手机应答
     * （重连后手机 HiCar 的元数据服务可能晚很久才就绪，之前只发 3 次就放弃，导致重连后仪表一直不显示媒体）。
     */
    private fun requestHiCarMetadata(current: Attempt) = requestHiCarMetadata(current, 0)

    private fun requestHiCarMetadata(current: Attempt, step: Int) {
        if (!HicarMetadataPolicy.shouldRequest(step)) return
        handler.postDelayed({
            if (current.metadataGranted || current.tearingDown || attempt !== current) return@postDelayed
            val request = HicarMetadataPolicy.requestPayload(current.identity.host.fullModel)
            for (module in HicarMetadataPolicy.MODULES) {
                Log.i(TAG, "第 ${current.id} 次连接：请求 HiCar 元数据能力（module=$module type=${HicarMetadataPolicy.TYPE_METADATA_ABILITY}，第 ${step + 1} 次）")
                current.post { current.session.sendDeviceData(module, HicarMetadataPolicy.TYPE_METADATA_ABILITY, request) }
            }
            requestHiCarMetadata(current, step + 1)
        }, HicarMetadataPolicy.delayMs(step))
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        // 走哪条路由在 beginAttempt 里就定了（设置 + 当时的 VPN 授权一起决定），这里复用同一个结果：
        // 重新算一次会在中途授权状态变化时和 userStackMode 分叉，出现「两个执行器都启」的撞车。
        val route = current.route
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            networkMode = if (route.userStack) {
                WiredSessionConfig.NetworkMode.USER_STACK
            } else {
                WiredSessionConfig.NetworkMode.VPN_TUN
            },
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
            resumePort = current.resumePort,
        )
        Log.i(TAG, "有线方式：${route.reason}")
        if (route.userStack) {
            Log.i(TAG, "走用户态协议栈（不建 TUN，不需要特权）")
        }
        // 先记下端口再发 carInfo：万一本进程在手机切成网卡之后被杀，下次启动靠它接管（见 Attempt.resumePort）。
        settings.pendingControlPort = port
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            // 用户态协议栈模式：网卡就绪时把链路接给 UsbSocketRunner，由它自己收发帧。
            override fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {
                val usbRunner = UsbSocketRunner(
                    current.session,
                    { event -> onProtocolEvent(current, event) },
                    link,
                    CAR_ADDRESS.address,
                    UsbSocketRunner.Options(
                        threadName = "OpenHC-UsbStack-${current.id}",
                        log = { Log.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                    ),
                )
                current.usbRunner = usbRunner
                usbRunner.start()
                Log.i(TAG, "用户态协议栈已启动，开始处理手机连接")
            }
        })
        current.wired = wired
        Log.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看：手机连续不在 [REPLUG_ABSENT_MS] 就结束这次连接，
     * 这段离开算作已经满足拔线重插，马上开始下一次等插线。正常切换只断开一两秒，等用户在手机上点「连接」时手机一直在。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    current.switchWatchRunning = false
                    Log.i(TAG, "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线")
                    current.replugSatisfied = true
                    current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                    return
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
            try {
                // 用户态协议栈模式下 runner 根本没启动，等它永远等不到；要等的是真正在跑的那个。
                while (!awaitRunnerTermination(current, WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    /** 等这次连接真正在跑的执行器结束。[current] 里那个是哪个，取决于走的是 TUN 还是用户态协议栈。 */
    private fun awaitRunnerTermination(current: Attempt, sliceMillis: Long): Boolean {
        if (!current.userStackMode) return current.runner.awaitTermination(sliceMillis)
        // usbRunner 是手机切成 USB 网卡之后才建的；在那之前一直等（除非这次连接已经在收尾）。
        val runner = current.usbRunner ?: return current.tearingDown || current.finished
        return runner.awaitTermination(sliceMillis)
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        // 用户态协议栈模式下真正在跑的是 usbRunner，它的失败才是这次连接的失败。
        val failure = if (current.userStackMode) current.usbRunner?.failure else current.runner.failure
        failure?.let {
            Log.e(TAG, "第 ${current.id} 次连接的执行器意外结束", it)
            current.causes.onFailure("执行器意外结束：${it.javaClass.simpleName}：${it.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /**
     * 按顺序收尾（非阻塞两段式）：调度线程立即置 tearingDown，关闭 runner/音频/解码器等阻塞动作在后台串行执行，
     * 完成后再回调度线程执行 LINK_DRAIN 与 maybeFinish。避免收尾占住调度线程导致停止/插拔回调排队数秒。
     */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        (app as? OpenHcApp)?.hicarMedia?.onConnectionEnded()
        MediaKeys.gone(current.keys)
        if (current.softAudioRecovering) apply(ConnectionSignal.StopRequested)
        teardownExecutor.execute {
            // 1. 协议层：软恢复用静默断链不发会话 TEARDOWN（手机留在 USB 网卡与 HiCar 态）；普通收尾走正常 session.stop。
            // 用户态栈 UsbSocketRunner.close 本身就不发 session.stop 也不关底层 link，TUN 内核栈用 abandonAndClose。
            current.usbRunner?.close()
            if (current.softAudioRecovering) current.runner.abandonAndClose() else current.runner.close()
            // 2. 声音、麦克风、解码器：执行器停后统一在后台线程释放。
            current.audio.close()
            current.mic.close()
            current.sink.target = null
            current.videoDecoder?.close()
            current.videoDecoder = null
            handler.post {
                mutableDecoder.value = null
                // 3. 有线链路：稍等让 TEARDOWN 和关连接包经 TUN、USB 发到手机再停（保持原有 drain 顺序与超时上限）。
                val wired = current.wired
                if (wired != null && !current.wiredEnded) {
                    val drainMs = if (current.softAudioRecovering) 0L else LINK_DRAIN_MS
                    handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, drainMs)
                    handler.postDelayed({
                        if (!current.finished && !current.wiredEnded) {
                            Log.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                            current.wiredEnded = true
                            maybeFinish(current)
                        }
                    }, WIRED_STOP_TIMEOUT_MS)
                }
                maybeFinish(current)
            }
        }
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        if (current.userStackMode) {
            // 用户态协议栈模式下 runner 从未启动（它的 isTerminated 永远是 false），要等的是 usbRunner。
            if (current.usbRunner?.isTerminated == false) return
        } else if (!current.runner.isTerminated) {
            return
        }
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        // 手机要求免码回连、车机上却没有它的信任记录：拔线重插、重试多少次都过不去（手机不会改发 has_pin=true）。
        // 这种情况不能进「拔线重插」那个阶段——那提示会把人引去拔插线，而真正要做的是在手机上删除这台车机重新配对。
        val authNotTrusted = (cause as? EndCause.Session)?.reason.let {
            it is EndReason.AuthFailed && it.failure === AuthFailure.NotTrusted
        }
        val softDelayMs = WiredAudioRecoveryPolicy.takeIf {
            it.shouldScheduleSoftRetry(
                softRecovering = current.softAudioRecovering,
                causeIsUserStop = cause is EndCause.UserStop,
                authNotTrusted = authNotTrusted,
                connectionWanted = connectionWanted,
                stoppedWhilePlugged = stoppedWhilePlugged,
                retriesDone = wiredAudioRecoveryStreak,
            )
        }?.nextDelayMsOrNull(wiredAudioRecoveryStreak)
        // 仅在本轮软重试确实排得出来时才豁免物理拔插闸门；3 次耗尽或用户停止则自然回退正常 ReplugGate。
        val softGateWaived = current.softAudioRecovering && softDelayMs != null
        val effectiveReplug = current.replugRequired && !softGateWaived
        val keepConnecting = connectionWanted && effectiveReplug && cause !is EndCause.UserStop && !authNotTrusted
        // 未发 carInfo 的早期瞬时失败（非音频软恢复路径）按 2/5/10s 有界退避自动重试。
        val preCarDelayMs = if (!current.softAudioRecovering) {
            WiredPreCarRetryPolicy.takeIf {
                it.shouldSchedule(
                    replugRequired = current.replugRequired,
                    causeIsUserStop = cause is EndCause.UserStop,
                    authNotTrusted = authNotTrusted,
                    connectionWanted = connectionWanted,
                    stoppedWhilePlugged = stoppedWhilePlugged,
                    retriesDone = preCarRetryCount,
                )
            }?.nextDelayMsOrNull(preCarRetryCount)
        } else null
        val softResumePort = current.config.controlPort
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = effectiveReplug && !current.replugSatisfied && !authNotTrusted
        Log.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                authNotTrusted -> "手机要求免码回连但车机没有它的配对记录，要在手机上删除这台车机再重新配对"
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，要拔线等 5 秒再插"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        // 这次连接彻底结束了：待接管的端口不再有效（手机那边也会自己退回普通状态）。
        settings.pendingControlPort = 0
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting && preCarDelayMs == null && softDelayMs == null) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting || softDelayMs != null))
        if (!keepConnecting) {
            // 有排队的退避重试时留住前台服务（防退避后重起前台服务被系统后台限制拒绝）。
            if (preCarDelayMs == null && softDelayMs == null) releaseForeground()
        } else if (!replugPending) {
            beginAttempt()
        }
        ensureGatePolling()
        when {
            softDelayMs != null -> {
                wiredAudioRecoveryStreak++
                schedulePreCarRetry(softDelayMs, resumePortForRetry = softResumePort)
            }
            preCarDelayMs != null -> {
                preCarRetryCount++
                schedulePreCarRetry(preCarDelayMs)
            }
        }
    }

    // ---------------------------------------------------------------- 拔线重插

    /**
     * 排一次有线退避重试（受管句柄，可在停止/重新插线时取消）。
     * [resumePortForRetry] > 0 时用于音频死软恢复：写回 pendingControlPort 让下一次 beginAttempt 走 resumeOnNcm 免 carInfo 接管。
     */
    private fun schedulePreCarRetry(delayMs: Long, resumePortForRetry: Int = 0) {
        cancelPreCarRetry()
        val retry = Runnable {
            preCarRetry = null
            if (attempt != null || !connectionWanted || stoppedWhilePlugged) return@Runnable
            if (resumePortForRetry > 0) {
                settings.pendingControlPort = resumePortForRetry
                Log.i(TAG, "有线音频软恢复重试（第 $wiredAudioRecoveryStreak 次）：复用控制端口 $resumePortForRetry 免 carInfo 原地重接")
            } else {
                Log.i(TAG, "有线建链早期（未发 carInfo）瞬时失败后第 $preCarRetryCount 次退避重试（延时 ${delayMs / 1000}s）")
            }
            beginAttempt()
        }
        preCarRetry = retry
        handler.postDelayed(retry, delayMs)
    }

    /** 音频 SETUP 连续无应答：发起免拔线原地软恢复（入口快速判断防高频回调重复排队，细节交给策略纯函数）。 */
    private fun onAudioChannelSuspect(current: Attempt, consecutive: Int) {
        if (!WiredAudioRecoveryPolicy.shouldStartSoftRecovery(consecutive, current.tearingDown, current.finished, connectionWanted, stoppedWhilePlugged)) return
        post {
            if (attempt !== current || !WiredAudioRecoveryPolicy.shouldStartSoftRecovery(
                    consecutive, current.tearingDown, current.finished, connectionWanted, stoppedWhilePlugged,
                )
            ) return@post
            Log.w(TAG, "有线音频连续 $consecutive 次 SETUP 无应答：发起免拔线原地软恢复（保留 USB 网卡态，不发会话 TEARDOWN）")
            current.softAudioRecovering = true
            current.causes.onFailure("音频通道连续 SETUP 无应答（发起免拔线软恢复）")
            teardown(current)
        }
    }

    /** 每 1s 检查是否收到新的可播放音频包：收到了才证明音频已真正恢复并清零软恢复连击（不能用 VideoStarted 代替）。 */
    private fun watchWiredAudioFlow(current: Attempt) {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (attempt !== current || current.tearingDown || current.finished) return
                val audioAt = current.audio.lastAudioPacketAtMillis
                if (audioAt > 0L && audioAt != lastSeenWiredAudioAt) {
                    lastSeenWiredAudioAt = audioAt
                    if (wiredAudioRecoveryStreak != 0) {
                        wiredAudioRecoveryStreak = 0
                        Log.i(TAG, "有线收到新的可播放音频包：音频软恢复成功，重试计数清零")
                    }
                }
                handler.postDelayed(this, 1_000L)
            }
        }, 1_000L)
    }

    private fun cancelPreCarRetry() {
        preCarRetry?.let { handler.removeCallbacks(it) }
        preCarRetry = null
    }

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                Log.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PRESENT_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            Log.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            Log.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int {
        // 安卓 4.3 上 ServerSocket 还没实现 Closeable，不能用 Kotlin 的 use（转换会失败），手动 finally 关。
        val probe = ServerSocket()
        try {
            probe.reuseAddress = true
            probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
            return probe.localPort
        } finally {
            try {
                probe.close()
            } catch (e: IOException) {
                // 关探测用的 socket 失败无妨。
            }
        }
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "OpenHC"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        /** HiCar 前后台切换（dataType 532）：回到投屏画面时请手机把 HiCar 切回前台。 */
        private const val HICAR_TYPE_PROJECT_ACTION = 532
        private val PROJECT_ACTION_FOREGROUND = "{\"ProjectAction\":{\"Background\":false}}".toByteArray(Charsets.UTF_8)

        /** 消息元数据（隐私授权弹窗）的 dataType，车机回 MessageDataResp 时用同一个类型与 module。 */
        private const val HICAR_TYPE_MESSAGE_METADATA = 531

        /** 临时排查开关：把会话诊断事件也写成 Info 日志（这台 Flyme 关了 D 级日志）。查完改回 false。 */
        private const val LOG_SESSION_DIAGNOSTICS = false

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
