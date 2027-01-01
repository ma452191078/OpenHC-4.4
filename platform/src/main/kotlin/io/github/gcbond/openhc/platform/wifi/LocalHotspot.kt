package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.InvocationTargetException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** 本地热点开好以后交出的实际信息，原样写进给手机的连接串。toString 不含网络名和密码。 */
class LocalHotspot(
    /** 车机在热点网段上的 IPv4（热点网关），已经能 bind。 */
    val localIp: String,
    val networkName: String,
    /** 小写、冒号分隔。 */
    val bssid: String,
    val passphrase: String,
    /** 报给手机的频率（MHz），多数时候是推测值，见 [frequencySource]。 */
    val frequencyMhz: Int,
    /** 热点网卡名，日志用。 */
    val interfaceName: String,
    val bssidSource: HotspotMacSource,
    val frequencySource: HotspotFrequencySource,
    val security: HotspotSecurity,
) {
    override fun toString() =
        "LocalHotspot($localIp，$frequencyMhz MHz，网卡 $interfaceName，BSSID ${MacText.mask(bssid)}，" +
            "加密 ${security.label}，网络名与密码不显示)"
}

/** 开热点的结果，在热点自己的工作线程上回调，不要阻塞。[LocalHotspotHandle.stop] 之后不再回调。 */
interface LocalHotspotEvents {
    /** 热点开好了，网卡上也有了地址。 */
    fun onReady(hotspot: LocalHotspot)

    /** 没开成（说明给用户和日志看，不含网络名和密码）。 */
    fun onFailed(message: String)

    /** 开好以后热点没了（被系统收回）。 */
    fun onLost(message: String)
}

/** 一次开热点。[start] 开始申请，[stop] 关掉（不等手机离开）；两者都不阻塞，可以在任意线程调用。 */
interface LocalHotspotHandle {
    fun start()

    fun stop()
}

/**
 * 车机开本地热点（无线连接时给手机准备的 WiFi 网络）：系统公开的「只供本地通信」热点（安卓 8.0 起），名称和密码由系统生成、
 * 开好后读回来，手机按普通 WiFi 加入。进程里只有一个（[get]），每次连接用 [create] 要一次，用完 [LocalHotspotHandle.stop]。
 *
 * 安卓 5.0～7.x 没有官方接口（startLocalOnlyHotspot 是安卓 8.0 才公开的）：走 WifiManager 的隐藏接口开热点——
 * 不改系统的热点配置，直接读回并复用系统当前的热点名称和口令来开，后面的流程和官方腿一样；
 * 安卓 9.0 起系统封锁隐藏接口，这条反射腿只服务 8.0 以下。
 *
 * - 申请的先后、间隔、主人中途走了怎么办，都由 [HotspotRequestMachine] 决定（规则见它的说明）：两次申请之间至少隔 3.5 秒，
 *   热点被关时不等手机离开。
 * - **先开好留着**：无线开着时调 [keepWarm]，不等连接要就申请，连接之间不关，无线停了调 [coolDown]。
 * - 申请热点的系统调用前后各记一行（含用时）；调用卡住时另一条线程定时记下它卡在哪里。
 * - 开好之后：读系统给的网络名、密码、加密方式和频段，再在网卡上找热点地址（开热点前后各拍一次网卡快照，
 *   见 [LocalHotspotRules.pickInterface]），找到才交出 [LocalHotspot]。
 * - **频率**：优先用系统回报或配置里写明的信道；读不到时在 API 19 等老系统上继续只读探测隐藏字段（apFrequency/channel）、
 *   系统属性候选（SystemProperties.get 反射）和 /sys 驱动信道节点（全部只读、catch Throwable 静默降级）。都读不到才按
 *   [LocalHotspotRules.estimateFrequency] 推测（默认 2.4 GHz 第 6 信道），不盲改协议信道为 0。
 * - **BSSID**：系统配置里一般没有；热点网卡的硬件地址在安卓 10 及以前读得到，安卓 11 起对高 targetSdk 的应用多半给不出，
 *   这时用占位值。
 * - 单射频的车机开热点时自己连着的 WiFi 会断开（系统行为）。每次申请前记下车机 WiFi 开没开（[stationWasOnBeforeHotspot]），
 *   给「退出后恢复车机 WiFi」用。
 *
 * 系统的要求：安卓 8～12 要精确位置权限、系统定位开关打开；安卓 13 起要「附近的 WiFi 设备」权限；应用要在前台。
 * 定位权限是「使用期间允许」时，只有界面在前台才算数，光有前台服务不算（2026-11-22 安卓 10 车机实测：界面在后台时
 * 系统拒绝「does not have Coarse/Fine Location permission」）。安卓 8.0 起，车机已经开着个人热点或在共享网络时开不了
 * （系统的限制）；8.0 以下的反射腿遇到车主自己开着的热点则直接复用：不动它的网络名和密码，结束后也不关（见 [requestLegacyHotspot]）。
 * 权限由调用方在开始前确认。
 */
// 权限由调用方在开始前确认（见类注释）；没有时系统拒绝申请或回失败，都按失败报。
@SuppressLint("MissingPermission")
class LocalHotspotOwner private constructor(context: Context) {
    /** 安卓 7.0 以前用界面 Context 取 WifiManager 会泄漏，统一从应用 Context 取；本对象不另外持有 Context。 */
    private val wifi: WifiManager? = (context.applicationContext ?: context).getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val thread = HandlerThread("OpenHC-Hotspot").also { it.start() }
    private val handler = Handler(thread.looper)

    /** 看申请热点的系统调用有没有卡住：卡住时工作线程动不了，只能在另一条线程上看。 */
    private val watchThread = HandlerThread("OpenHC-HotspotWatch").also { it.start() }
    private val watchHandler = Handler(watchThread.looper)

    /** 安卓 13 起尝试读系统回报的热点实际频率和 BSSID（读不到就推测）；回报在工作线程上交付。 */
    private val infoWatcher: HotspotInfoWatcher? = wifi
        ?.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU }
        ?.let { manager -> HotspotInfoWatcher(manager, { handler.post(it) }) { note(it) } }

    // ---------------------------------------------------------------- 以下只在工作线程上访问

    private val machine = HotspotRequestMachine()
    private val runs = HashMap<Int, Run>()

    /** 已经停了、还在等收尾（让会话的最后几个包先发出去）的连接：id → 收尾任务。 */
    private val draining = HashMap<Int, Runnable>()

    /** 系统给的热点：安卓 8.0 起是 LocalOnlyHotspotReservation；5.0～7.x 反射腿是读回的 WifiConfiguration。 */
    private var reservation: Any? = null

    /**
     * 现在手里的热点是车主自己在系统里开着的（反射腿复用，见 [requestLegacyHotspot]）：只借不关。
     * 结束时 [closeQuietly] 也不调 setWifiApEnabled(false)。只在工作线程上访问。
     */
    private var borrowedHotspot = false

    /** 当前 [reservation] 是否归本应用所有（本应用从无到有开的才是 true）；只按它判断能不能关、要不要写 lastOff。 */
    private var reservationOwnedByApp = false

    /**
     * 关热点代次门控（跨线程安全）：每次 [create] 新句柄、[keepWarm] 预热接管都递增代次。
     * 任何延迟关热点 / coolDown / drain 收尾任务执行前必须核对绑定的代次仍是当前代次，过期一律 no-op。
     */
    private val closeGate = HotspotCloseGate()

    /** 最近一次申请前的网卡快照：网卡名 → IPv4。 */
    private var before: Map<String, Set<String>> = emptyMap()

    /** 最近一次失败的具体原因（系统回话或调用被拒）。 */
    private var lastFailure: String? = null

    /** 先开好留着时给的日志：没有连接用着热点时，申请和系统回话写到这里。 */
    private var standbyLog: ((String) -> Unit)? = null
    private val wake = Runnable { drive { machine.onTick(now()) } }

    // ---------------------------------------------------------------- 任意线程可读

    @Volatile
    private var stationNote = false

    @Volatile
    private var busyNow = false

    private val idLock = Any()
    private var nextId = 1

    /** 从上次 [clearStationNote] 起，有过一次申请热点时车机 WiFi 是开着的（之后被热点顶掉的不算关）。 */
    val stationWasOnBeforeHotspot: Boolean get() = stationNote

    fun clearStationNote() {
        stationNote = false
    }

    /** 有连接在用（或在等）热点，或者有申请还没回话。 */
    val busy: Boolean get() = busyNow

    /**
     * 准备开一次热点：[LocalHotspotHandle.start] 才开始申请。[log] 在工作线程上调用。
     * 每次 create 产生新句柄都递增代次：旧会话还没执行的 coolDown / 延迟关热点任务从这一刻起全部作废。
     */
    fun create(events: LocalHotspotEvents, log: (String) -> Unit = {}): LocalHotspotHandle {
        val id = synchronized(idLock) { nextId++ }
        val generation = closeGate.nextGeneration()
        return Run(id, generation, events, log)
    }

    /**
     * 先把热点开好留着（无线开着时调用）：现在就申请，连接结束也不关，下一次连接直接接手，直到 [coolDown]。
     * 系统要求申请时应用在前台；在后台申请会失败，回到前台时再调一次即可（已经开着或在申请时什么都不做）。
     * [log] 在工作线程上调用。调用即代表无线会话在准备热点，递增代次并取消此前排队的关热点任务。
     */
    fun keepWarm(log: (String) -> Unit) {
        closeGate.nextGeneration()
        handler.post {
            standbyLog = log
            if (!machine.held) log("无线开着：先把热点开好留着，不等手机认证（连接之间不关）")
            drive { machine.hold(now()) }
        }
    }

    /**
     * 不用再留着热点了（无线停了）：没有连接在用才关。
     * 绑定调用时的代次（也可由调用方显式传 [generation]），过 [COOLDOWN_GRACE_MS] 真正执行前复查：
     * 期间已有新会话 create / keepWarm 推进了代次、或已有连接在使用热点时，记日志跳过（no-op），绝不关新会话的热点。
     */
    fun coolDown(generation: Long? = null) {
        val boundGeneration = generation ?: closeGate.current()
        val task = Runnable {
            val skip = closeGate.skipReason(
                boundGeneration,
                hasActiveOwner = machine.owner != null || runs.isNotEmpty(),
            )
            if (skip != null) {
                note(skip)
                return@Runnable
            }
            if (!machine.held) return@Runnable
            note("无线停了：不再留着热点")
            drive { machine.unhold(now()) }
        }
        handler.postDelayed(task, COOLDOWN_GRACE_MS)
    }

    private enum class Stage { NEW, WAITING_SYSTEM, WAITING_ADDRESS, READY, ENDED }

    private inner class Run(
        val id: Int,
        val generation: Long,
        private val events: LocalHotspotEvents,
        val log: (String) -> Unit,
    ) : LocalHotspotHandle {
        @Volatile
        private var stopped = false

        // 以下只在工作线程上访问。
        private var stage = Stage.NEW
        private var info: ReservationInfo? = null
        private var addressDeadline = 0L
        private var infoDeadline = 0L
        private var wlanFallbackAt = 0L
        private val poll = Runnable { pollAddress() }

        override fun start() {
            handler.post {
                if (stopped || stage != Stage.NEW) return@post
                // 已有更新代次的会话在占用/申请热点时，旧句柄不再抢：只让本句柄失败，绝不动当前热点。
                if (!LocalHotspotRules.isCloseGenerationCurrent(generation, closeGate.current()) &&
                    (machine.owner != null || runs.isNotEmpty())
                ) {
                    log("忽略过期代次（$generation）的热点申请：当前代次 ${closeGate.current()} 已有会话在用热点")
                    fail("已有更新的会话在使用热点")
                    return@post
                }
                // 上一次连接已 stop、还在 drain 收尾的热点直接交接给本连接，不先关掉再重开（避免误关新会话热点 + 3.5 秒冷却）。
                val drainingIds = draining.keys.toSet()
                for ((oldId, task) in draining.toList()) {
                    handler.removeCallbacks(task)
                    draining.remove(oldId)
                }
                stage = Stage.WAITING_SYSTEM
                runs[id] = this
                val previousOwner = machine.owner
                val previousRun = previousOwner?.let { runs[it] }
                // 旧代次句柄还挂着主人名额（哪怕还没进 drain）：新代次句柄直接交接，不被判 BUSY。
                val canHandOver = previousOwner != null &&
                    (previousOwner in drainingIds || (previousRun != null && previousRun.generation < generation))
                val handOver = if (previousOwner != null && canHandOver) {
                    machine.takeOver(id, previousOwner, now())
                } else {
                    null
                }
                if (handOver != null) drive { handOver } else drive { machine.start(id, now()) }
            }
        }

        /** 立即不再回调；稍等一下再关热点，让会话收尾时最后几个包（例如投屏的 TEARDOWN）先发出去。 */
        override fun stop() {
            stopped = true
            handler.post {
                if (stage == Stage.ENDED && !runs.containsKey(id)) return@post
                stage = Stage.ENDED
                handler.removeCallbacks(poll)
                runs.remove(id)
                val finishGeneration = generation
                val finish = Runnable {
                    draining.remove(id)
                    // 收尾任务执行前复查代次：已有新会话接管（代次翻新）时，只交出本连接的主人名额，绝不关热点。
                    val stale = !LocalHotspotRules.isCloseGenerationCurrent(finishGeneration, closeGate.current())
                    if (stale) {
                        log("忽略过期会话的热点关闭任务（连接 $id 收尾，任务代次 $finishGeneration，当前代次 ${closeGate.current()}），不关闭热点")
                    }
                    drive { machine.stop(id, now(), allowClose = !stale) }
                }
                draining[id] = finish
                handler.postDelayed(finish, STOP_DRAIN_MS)
            }
        }

        /** 系统开好了热点：读配置，再等网卡上出现地址。 */
        fun onSystemStarted(reservation: Any) {
            if (stopped || stage != Stage.WAITING_SYSTEM) return
            val read = readReservation(reservation)
            info = read
            log("系统开好了热点：加密 ${read.security.label}，${read.hint ?: "读不到频段"}")
            when {
                LocalHotspotRules.networkName(read.ssid) == null -> return fail("读不到热点的网络名")
                read.security == HotspotSecurity.NO_PASSPHRASE || read.passphrase.isNullOrEmpty() ->
                    return fail("系统开的热点没有口令（开放热点），这种热点手机按这套连接方式连不上")
                read.security == HotspotSecurity.WPA3_ONLY -> log("热点只开了 WPA3：手机按 WPA2 口令可能连不上，连不上时先查这个")
            }
            stage = Stage.WAITING_ADDRESS
            addressDeadline = now() + ADDRESS_WAIT_MS
            infoDeadline = now() + INFO_WAIT_MS
            wlanFallbackAt = now() + WLAN_FALLBACK_DELAY_MS
            pollAddress()
        }

        private fun pollAddress() {
            if (stopped || stage != Stage.WAITING_ADDRESS) return
            // 车机自己的 WiFi 还开着（能一边连 WiFi 一边开热点）时，「只有一个 wlan 地址就用它」的兜底推迟一会儿再用，
            // 免得热点网卡的地址还没出现就选了车机 WiFi 的地址；开热点时 WiFi 会断开的车机不用等。
            // 这台 4.4 车机申请热点前会先关掉 station WiFi。若 WiFi 没关干净，兜底不能把车机自己的 station
            // 地址当成热点地址交出去——那会让应用误以为热点已就绪，界面一直停在「等待手机连入热点」，
            // 而手机其实根本搜不到这个热点。只有本来就没打算关 WiFi 的情况才允许这个兜底。
            val forcedStationOff = stationWasOnBeforeHotspot && Build.VERSION.SDK_INT < Build.VERSION_CODES.O
            val wlanFallback = !stationEnabled() || (!forcedStationOff && now() >= wlanFallbackAt)
            val picked = LocalHotspotRules.pickInterface(before, snapshot(), stationIpv4(), wlanFallback)
            // 挂上了热点信息回调、回报还没到：再等一会儿（最多 INFO_WAIT_MS），拿到实际频率和 BSSID 再交出去。
            val waitInfo = infoWatcher?.let { it.registered && it.frequencyMhz == 0 } == true && now() < infoDeadline
            if (picked != null && !waitInfo) return ready(picked.first, picked.second)
            if (picked != null) {
                handler.postDelayed(poll, ADDRESS_POLL_MS)
                return
            }
            if (now() < addressDeadline) {
                handler.postDelayed(poll, ADDRESS_POLL_MS)
                return
            }
            // 失败时把网卡快照和车机 WiFi 状态记下：分得清"地址没出现"和"被车机自己的 WiFi 地址排除了"。
            val now = snapshot()
            log(
                "[快照] 开热点前网卡=${before.keys.sorted()}；现在网卡=${now.keys.sorted()}；" +
                    "车机 WiFi 开着=${stationEnabled()}，车机 WiFi 地址=${stationIpv4() ?: "无"}，" +
                    "车机 WiFi 频率=${stationFrequency()} MHz；新出现的地址=${now.keys.filter { it !in before.keys }.ifEmpty { listOf("无") }}",
            )
            fail("热点开好了，但 ${ADDRESS_WAIT_MS / 1000} 秒内没在网卡上找到它的地址")
        }

        private fun ready(interfaceName: String, ip: String) {
            val read = info ?: return fail("热点信息丢了")
            val name = LocalHotspotRules.networkName(read.ssid) ?: return fail("读不到热点的网络名")
            val passphrase = read.passphrase ?: return fail("读不到热点的口令")
            val (bssid, macSource) = LocalHotspotRules.pickBssid(read.bssid, hardwareAddress(interfaceName), infoWatcher?.bssid)
            val (frequency, frequencySource) = resolveFrequency(read, interfaceName)
            val hotspot = LocalHotspot(ip, name, bssid, passphrase, frequency, interfaceName, macSource, frequencySource, read.security)
            stage = Stage.READY
            log(
                "热点就绪：$hotspot；频率：${frequencySource.label}；BSSID：${macSource.label}；" +
                    "车机 WiFi 现在${if (stationEnabled()) "开着" else "关着"}（当前连接 ${stationFrequency()} MHz）",
            )
            log("手机加入 WiFi 超时排查提示：${LocalHotspotRules.JOIN_WIFI_TIMEOUT_HINT}")
            if (!stopped) events.onReady(hotspot)
        }

        fun fail(message: String) {
            if (stage == Stage.ENDED) return
            stage = Stage.ENDED
            handler.removeCallbacks(poll)
            log("热点没开成：$message")
            if (!stopped) events.onFailed(message)
        }

        fun lose(message: String) {
            if (stage != Stage.READY) return fail(message)
            stage = Stage.ENDED
            log(message)
            if (!stopped) events.onLost(message)
        }
    }

    // ---------------------------------------------------------------- 状态机的输出

    /**
     * 调状态机，按顺序做它要做的事；结束后按它的下一次时间重排定时。只在工作线程上调用（可以嵌套）。
     *
     * 别改名叫 apply：在内部类 [Run] 里写 `apply { … }` 会被编译成标准库的作用域函数，
     * 状态机要做的事（申请热点、把热点交给连接）被悄悄丢掉，什么日志都没有。
     */
    private fun drive(step: () -> List<HotspotEffect>) {
        for (effect in step()) {
            when (effect) {
                HotspotEffect.Request -> requestNow()
                HotspotEffect.Release -> releaseNow()
                is HotspotEffect.Started -> {
                    val held = reservation
                    if (held == null) {
                        lastFailure = "系统回话里没有热点"
                        drive { machine.onFailed(now()) }
                    } else {
                        runs[effect.owner]?.onSystemStarted(held)
                    }
                }
                is HotspotEffect.Failed -> runs[effect.owner]?.fail(failureText(effect.failure))
                is HotspotEffect.Lost -> runs[effect.owner]?.lose("热点被系统收回了（例如车机 WiFi 被关、开了个人热点）")
                is HotspotEffect.Deferred ->
                    runs[effect.owner]?.log("刚关掉热点 ${MIN_GAP_TEXT}内，${effect.delayMillis} 毫秒后再申请（太快重新申请系统会卡住不回话）")
                is HotspotEffect.WakeAt -> Unit
            }
        }
        busyNow = machine.busy
        handler.removeCallbacks(wake)
        machine.nextWakeAt?.let { at -> handler.postDelayed(wake, (at - now()).coerceAtLeast(0)) }
    }

    private fun failureText(failure: HotspotFailure): String = when (failure) {
        HotspotFailure.SYSTEM -> "${failure.label}：${lastFailure ?: "原因不明"}"
        HotspotFailure.NO_ANSWER -> "申请开热点后系统 ${HotspotRequestMachine.ANSWER_TIMEOUT_MILLIS / 1000} 秒没有回应"
        HotspotFailure.BUSY -> failure.label
    }

    /** 申请热点。申请前拍网卡快照（认热点网卡用）、记下车机 WiFi 开没开（恢复 WiFi 用）。 */
    private fun requestNow() {
        lastFailure = null
        borrowedHotspot = false
        // 门控：安卓 8.0 起走官方接口；4.3～7.x（minSdk 18 起）没有官方接口，走反射隐藏接口（见 [requestLegacyHotspot]）。
        val manager = wifi ?: return rejected("拿不到系统的 WiFi 服务")
        // 安卓 8.0 以下（到 5.0 为止）走反射腿：申请、开、读回都在这一条调用里同步完成。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return requestLegacyHotspot(manager)
        before = snapshot()
        infoWatcher?.reset()
        infoWatcher?.register()
        val stationOn = stationEnabled()
        if (stationOn) stationNote = true
        note("向系统申请本地热点（车机 WiFi ${if (stationOn) "开着，当前连接 ${stationFrequency()} MHz" else "关着"}）")
        // 看门狗在另一条线程上跑：写到哪个日志在这里先取好，调用返回后它不再记、也不再排下一次。
        val log = currentLog()
        val returned = AtomicBoolean(false)
        val calledAt = now()
        val caller = Thread.currentThread()
        val watchdog = object : Runnable {
            override fun run() {
                if (returned.get()) return
                log("申请热点的系统调用 ${now() - calledAt} 毫秒还没返回（线程状态 ${caller.state}），卡在：${stackText(caller)}")
                if (!returned.get()) watchHandler.postDelayed(this, CALL_WATCH_REPEAT_MS)
            }
        }
        watchHandler.postDelayed(watchdog, CALL_WATCH_FIRST_MS)
        try {
            // 系统的回话都在工作线程上（给了它这个 Handler）。
            manager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) = onSystemStarted(reservation)

                    override fun onStopped() = onSystemStopped()

                    override fun onFailed(reason: Int) = onSystemFailed(reason)
                },
                handler,
            )
            note("系统收下了申请（调用用时 ${now() - calledAt} 毫秒），等系统回话")
        } catch (e: SecurityException) {
            rejected("系统不让开热点（${e.message}）：安卓 8～12 要精确位置权限、系统定位开关要打开，安卓 13 起要「附近的 WiFi 设备」权限")
        } catch (e: IllegalStateException) {
            // 系统按进程记申请：上一次申请还没了结时再申请会被拒。
            rejected("系统说本应用上一次开热点的申请还没了结（${e.message}），稍后再试")
        } catch (e: RuntimeException) {
            rejected("开热点出错：${e.javaClass.simpleName}：${e.message}")
        } finally {
            returned.set(true)
            watchHandler.removeCallbacks(watchdog)
        }
    }

    // ---------------------------------------------------------------- 安卓 5.0～7.x 的反射腿

    /**
     * 安卓 5.0～7.x 的申请腿：5.0 没有官方开本地热点的接口（startLocalOnlyHotspot 是安卓 8.0 才公开的），只能反射
     * WifiManager 的隐藏接口；9.0 起系统封锁隐藏接口，这条腿只服务 8.0 以下。流程：用 getWifiApConfiguration()
     * 读回系统当前的热点配置（不改写，直接复用它的网络名和口令）→ setWifiApEnabled(true) 开热点 → 再读回真实生效的
     * 配置，当回话交给 [onSystemStarted]；之后读配置、等网卡地址的流程和官方腿完全一样。只在工作线程上调用。
     */
    @Suppress("DEPRECATION")
    private fun requestLegacyHotspot(manager: WifiManager) {
        // 车主自己在系统里开着热点：直接复用它，不动网络名和密码，结束后也不关（那是车主开的热点，不是我们的）。
        // 开放热点（没设密码）协议用不了、配置读不回时没法给手机连接串，都报清楚让车主选，不悄悄改掉他的热点。
        if (apEnabled(manager)) {
            before = emptyMap()
            val config = callHidden(manager, "getWifiApConfiguration", arrayOf()) as? WifiConfiguration
                ?: return rejected(
                    "车机已经开着热点，但读不回它的配置（网络名和密码拿不到），手机没法加入；" +
                        "给热点设一个 WPA2 密码再关开一次，或关掉它让我们自己开",
                )
            if (LocalHotspotRules.unquoted(config.preSharedKey).isNullOrEmpty()) {
                return rejected(
                    "车机已经开着的热点没有密码（开放热点），手机按这套连接方式进不了网；" +
                        "给热点设一个 WPA2 密码，或关掉它让我们自己开",
                )
            }
            borrowedHotspot = true
            note("车机已经开着热点：直接用它（不动网络名和密码，连接结束后也不关）")
            onSystemStarted(config)
            return
        }
        var stationOn = stationEnabled()
        if (stationOn) stationNote = true
        // 老系统上车机 WiFi 开着时开热点会静默失败（实测 ECARX CS11 安卓 4.4）：系统收下 setWifiApEnabled
        // 但 ap 网卡起不来，车机一直等手机加入却根本没有热点。申请前先关掉车机 WiFi、等它真的关下去再申请。
        // 关掉的 WiFi 由 WifiRestore 在连接结束后恢复（stationWasOnBeforeHotspot 记着）。
        // 同步等：看门狗 wake 和本方法在同一条工作线程，等待期间它排不进来，不会误报「系统没回应」。
        if (stationOn) {
            disableStationForHotspot()
            val deadline = now() + STATION_OFF_WAIT_MS
            while (stationEnabled() && now() < deadline) {
                Thread.sleep(STATION_OFF_POLL_MS)
            }
            stationOn = stationEnabled()
            note(
                if (stationOn) "请求关车机 WiFi 后等了 ${STATION_OFF_WAIT_MS / 1000} 秒还没关下去，照旧申请热点"
                else "车机 WiFi 已关掉，现在申请热点",
            )
        }
        // 快照必须在 station WiFi 关掉之后拍：之前在关之前拍，before 里带着 station 的地址，
        // pickInterface 会把它和热点地址混在一起，选错网卡（表现为界面停在「等待手机连入热点」）。
        before = snapshot()
        note(
            "用系统的隐藏接口申请热点（安卓 8.0 以下没有官方本地热点接口；车机 WiFi " +
                "${if (stationOn) "开着，当前连接 ${stationFrequency()} MHz" else "关着"}）",
        )
        val calledAt = now()
        // 直接复用系统当前的热点配置（网络名和口令）：绝不调 setWifiApConfiguration 改写车机自己的热点信息。
        val existing = callHidden(manager, "getWifiApConfiguration", arrayOf()) as? WifiConfiguration
        if (existing != null) {
            val name = LocalHotspotRules.networkName(existing.SSID)
                ?: return rejected("读不回车机热点配置里的网络名，没法复用；请先在系统设置里设好热点名称和 WPA2 密码")
            val passphrase = LocalHotspotRules.unquoted(existing.preSharedKey)
            if (passphrase.isNullOrEmpty()) {
                return rejected(
                    "车机热点没有密码（开放热点），手机按这套连接方式进不了网；给热点设一个 WPA2 密码后再试",
                )
            }
            // 去掉配置里可能带的引号，免得系统再存一次时把引号也存进去（热点名会连引号一起广播）。
            existing.SSID = name
            existing.preSharedKey = passphrase
            note("直接复用系统当前的热点配置开热点（不改网络名和密码）")
        } else {
            note("读不到系统当前的热点配置，直接让系统按它自己的配置开热点（不改配置）")
        }
        // 开热点。部分 ROM 会拦（SecurityException）或删接口（NoSuchMethod），都按申请被拒报。
        val enabled = watchingCall("开热点的隐藏调用") {
            callHidden(
                manager, "setWifiApEnabled",
                arrayOf(WifiConfiguration::class.java, Boolean::class.javaPrimitiveType!!), existing, true,
            )
        }
        if (enabled != true) return rejected("这台机器的系统不让应用开热点（安卓 8.0 以下靠系统的隐藏接口，它被拦或没有）")
        // 4.4 上的静默失败：调用返回 true、系统也进了 SoftApStartedState，但 AP 网卡根本没起来。
        // 把调用后的系统状态记进诊断，方便区分「系统没答应」和「答应了但网卡没起来」。
        note("开热点隐藏调用返回后：getWifiApState=${apState(manager) ?: "读不到"}，网卡=${snapshot().keys.sorted()}")
        // 2026-12-03 修正：0.3.3 成功版在这里会轮询 getWifiApState，ENABLED 才算开好、FAILED 立即报错；
        // 新版原来返回 true 就直接读配置往下走，状态 14（4.4 的 FAILED）被当成成功，发给手机一个
        // 根本没起来的热点，界面卡在「等待手机连入热点」。现在轮询确认真起来再继续。
        // 看门狗 wake 与本方法在同一条工作线程，等待期间排不进来，不会被误判「系统没回应」。
        val startDeadline = now() + LEGACY_START_WAIT_MS
        var confirmed = false
        while (true) {
            val stateNow = apState(manager)
            if (LocalHotspotRules.isApFailedState(stateNow)) {
                return rejected("系统开热点失败（getWifiApState=$stateNow，4.4 里这个状态就是失败）")
            }
            if (LocalHotspotRules.isApEnabledState(stateNow) || hasHotspotAddress()) {
                confirmed = true
                break
            }
            if (now() >= startDeadline) break
            Thread.sleep(LEGACY_START_POLL_MS)
        }
        note(
            "开热点状态确认：${if (confirmed) "已起来" else "没读到明确成功，按原流程继续等网卡地址"}；" +
                "getWifiApState=${apState(manager) ?: "读不到"}，网卡=${snapshot().keys.sorted()}",
        )
        // 开好了：读回真实生效的配置，后面交给和官方腿一样的流程。
        val effective = callHidden(manager, "getWifiApConfiguration", arrayOf()) as? WifiConfiguration
            ?: return rejected("热点开了，但读不回系统的热点配置（网络名和口令给不出）")
        note("隐藏接口开好了热点（用时 ${now() - calledAt} 毫秒），读回生效配置")
        onSystemStarted(effective)
    }

    /**
     * 热点是不是已经在跑。三个信号任一成立就算（2026-11-25 车机实测：只信 getWifiApState 会漏判，把正在广播的热点
     * 当成没开、改掉配置，发给手机的密码对不上）：
     * - getWifiApState / isWifiApEnabled：AOSP 用 3 或 13 表示开着，正在开是 2/12/14（4.4 的 14 就是 enabling，
     *   之前漏了这个值，车主刚打开热点、应用马上来申请时会被当成没开，于是改掉他的热点配置另开一个）；
     * - 网卡上已经出现热点网关地址，且不是车机作为终端连着的那个 WiFi 地址——不依赖 ROM 的取值编号；
     * - 处在「正在开」的过渡态时先等一小会儿（最多 [AP_SETTLE_WAIT_MS]）再判断，别在系统还没开好时抢着改配置。
     */
    private fun apEnabled(manager: WifiManager): Boolean {
        val state = apState(manager)
        val byBool = (callHidden(manager, "isWifiApEnabled", arrayOf()) as? Boolean) == true
        var byState = byBool || LocalHotspotRules.isApEnabledState(state)
        // 系统明确说热点关着（DISABLED/DISABLING）时，绝不再按网卡地址猜「已开」：
        // ECARX 车机的 T-Box 网卡 tbox0 自带 192.168.225.x 地址，之前被当成热点网关，明明 state=11
        // 却误判复用，跳过申请、手机连到假热点。地址兜底只在状态「读不到」时才可用。
        val systemSaysOff = LocalHotspotRules.isApDisabledState(state)
        var byAddress = !byState && !systemSaysOff && hasHotspotAddress()
        note(
            "系统热点状态：getWifiApState=${state ?: "读不到"}，isWifiApEnabled=$byBool，" +
                "按状态=$byState，按网卡地址=$byAddress，系统明确说关=$systemSaysOff，有地址的网卡=${snapshot().keys.sorted()}",
        )
        if (byState || byAddress) return true
        // 系统明确报失败（AOSP 4.4 是 14）：绝不能当成「正在开」再等，更不能按「已开」复用。
        // 之前把 14 放进过渡态，车机开热点失败后就卡在「等待手机连入热点」。
        if (LocalHotspotRules.isApFailedState(state)) {
            note("系统热点状态是失败（getWifiApState=$state），不当成已开，接着自己申请")
            return false
        }
        if (!LocalHotspotRules.isApTransitionState(state)) return false
        // 正在开/关热点的过渡态：等它稳定，再决定是复用还是自己开。
        val deadline = now() + AP_SETTLE_WAIT_MS
        while (now() < deadline) {
            Thread.sleep(AP_SETTLE_POLL_MS)
            val next = apState(manager)
            byState = (callHidden(manager, "isWifiApEnabled", arrayOf()) as? Boolean) == true ||
                LocalHotspotRules.isApEnabledState(next)
            byAddress = !byState && hasHotspotAddress()
            if (byState || byAddress) {
                note("系统热点稳定了：getWifiApState=$next，按状态=$byState，按网卡地址=$byAddress")
                return true
            }
            if (!LocalHotspotRules.isApTransitionState(next)) return false
        }
        // 一直没稳定：按车主的热点正在开处理，走复用；配置读不回时会明确报错，不会去改掉他的热点。
        note("热点一直处在过渡态（getWifiApState=$state），按已开着处理")
        return true
    }

    /**
     * 申请热点前关掉车机自己的 WiFi（终端模式）：老系统 WiFi 开着时开热点会静默失败。
     * 关不掉只记日志，后面照旧申请（部分 ROM 不让应用关 WiFi，不能因此卡住连接）。只在工作线程上调用。
     */
    @Suppress("DEPRECATION")
    private fun disableStationForHotspot() {
        note("车机 WiFi 开着，先关掉它再开热点（这个系统 WiFi 开着时热点起不来）")
        try {
            if (wifi?.setWifiEnabled(false) != true) {
                note("请求关车机 WiFi 没被接受，等一会儿照旧申请热点")
            }
        } catch (e: SecurityException) {
            note("没有权限关车机 WiFi（${e.message}），照旧申请热点")
        } catch (e: RuntimeException) {
            note("关车机 WiFi 出错：${e.javaClass.simpleName}，照旧申请热点")
        }
    }

    /** 读系统热点状态；4.4 起方法名有 getWifiApState，个别 ROM 是 getWifiApEnabledState。 */
    private fun apState(manager: WifiManager): Int? {
        (callHidden(manager, "getWifiApState", arrayOf()) as? Int)?.let { return it }
        return callHidden(manager, "getWifiApEnabledState", arrayOf()) as? Int
    }

    /** wlan/ap 类网卡上已经有一个地址，而且不是车机作为终端连着的 WiFi 地址（那就是热点网关）。 */
    private fun hasHotspotAddress(): Boolean {
        val station = stationIpv4()
        for ((name, addresses) in snapshot()) {
            if (LocalHotspotRules.rankOf(name) == null) continue
            if (addresses.any { it != station }) return true
        }
        return false
    }

    /**
     * 反射调 WifiManager 的隐藏方法（5.0 开热点用的接口不在公开 API 里）。失败记一行日志、返回 null，调用方按各自的
     * 失败路径处理：找不到方法多半是 ROM 删了接口，抛异常多半是系统拦截（SecurityException 等）。只在工作线程上调用。
     */
    private fun callHidden(manager: WifiManager, name: String, types: Array<Class<*>>, vararg args: Any?): Any? = try {
        manager.javaClass.getMethod(name, *types).invoke(manager, *args)
    } catch (e: InvocationTargetException) {
        // 方法本体抛出来的（例如部分 ROM 在这里拦 SecurityException）：把里面那层原因记下来。
        note("反射调 $name 失败：${e.targetException?.javaClass?.simpleName}：${e.targetException?.message}")
        null
    } catch (e: Exception) {
        // 找不到方法、访问不了（ROM 删了接口；9.0 起的隐藏接口封锁也落在这里，这条腿只服务 8.0 以下）。
        // 不用 ReflectiveOperationException（安卓 4.4 起才有），4.3 上捕获它会类找不到。
        note("反射调 $name 失败：${e.javaClass.simpleName}：${e.message}")
        null
    } catch (t: Throwable) {
        // NoSuchMethodError / LinkageError 等 Error 也绝不往关热点路径外抛。
        note("反射调 $name 出错：${t.javaClass.simpleName}")
        null
    }

    /** 反射腿的系统调用也套看门狗（同官方腿）：调用卡住时另一条线程定时记下它卡在哪里。 */
    private fun <T> watchingCall(what: String, call: () -> T): T {
        // 看门狗在另一条线程上跑：写到哪个日志在这里先取好，调用返回后它不再记、也不再排下一次。
        val log = currentLog()
        val returned = AtomicBoolean(false)
        val calledAt = now()
        val caller = Thread.currentThread()
        val watchdog = object : Runnable {
            override fun run() {
                if (returned.get()) return
                log("$what ${now() - calledAt} 毫秒还没返回（线程状态 ${caller.state}），卡在：${stackText(caller)}")
                if (!returned.get()) watchHandler.postDelayed(this, CALL_WATCH_REPEAT_MS)
            }
        }
        watchHandler.postDelayed(watchdog, CALL_WATCH_FIRST_MS)
        return try {
            call()
        } finally {
            returned.set(true)
            watchHandler.removeCallbacks(watchdog)
        }
    }

    /** 线程现在的调用栈（只取最上面几层），诊断用。 */
    private fun stackText(thread: Thread): String = try {
        thread.stackTrace.take(STACK_FRAMES).joinToString(" ← ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    } catch (e: SecurityException) {
        "读不到调用栈"
    }

    /** 申请和系统回话写到谁的日志里：有连接在用热点写它的，没有写先开好留着时给的。只在工作线程上调用。 */
    private fun note(message: String) = currentLog()(message)

    /** 见 [note]。只在工作线程上调用。 */
    private fun currentLog(): (String) -> Unit = machine.owner?.let { runs[it]?.log } ?: standbyLog ?: {}

    private fun rejected(message: String) {
        lastFailure = message
        drive { machine.onRequestRejected(now()) }
    }

    /** 系统回话：热点开好了（[held] 是系统给的热点）。 */
    private fun onSystemStarted(held: Any?) {
        note(
            when {
                borrowedHotspot -> "用车主开着的热点（不关，手机直接加入）"
                machine.owner == null && machine.held -> "系统回话：热点开好了，留着等手机"
                else -> "系统回话：热点开好了"
            },
        )
        if (held == null) {
            lastFailure = "系统回话里没有热点"
            drive { machine.onFailed(now()) }
            return
        }
        // 8.0 起系统按进程记 Reservation 句柄：万一手里还有旧的句柄先释放旧句柄（只 close 旧 token，不写 lastOff）。
        // 8.0 以下手里只是 WifiConfiguration 快照，同一块系统 AP 的配置对象不相等（!==）但指向同一个热点，
        // 若对旧快照调 setWifiApEnabled(false) 会把刚开好的热点整个关掉，绝不能关。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val old = reservation
            if (old is WifiManager.LocalOnlyHotspotReservation && old !== held) {
                try {
                    old.close()
                } catch (t: Throwable) {
                    // 释放旧句柄失败忽略，新句柄照常交付。
                }
            }
        }
        reservation = held
        reservationOwnedByApp = !borrowedHotspot
        drive { machine.onStarted(now()) }
    }

    /** 系统回话：热点被收回了。系统已经收回，手里的这个不用再关（也不写 lastOff，不是本应用关的）。 */
    private fun onSystemStopped() {
        note("系统回话：热点被收回了")
        reservation = null
        reservationOwnedByApp = false
        drive { machine.onStopped(now()) }
    }

    private fun onSystemFailed(reason: Int) {
        lastFailure = reasonText(reason)
        note("系统回话：没开成（$lastFailure）")
        drive { machine.onFailed(now()) }
    }

    private fun releaseNow() {
        infoWatcher?.unregister()
        val held = reservation
        if (held == null) {
            machine.onReleaseResult(now(), closedByApp = false)
            return
        }
        val ownedByApp = reservationOwnedByApp
        reservation = null
        reservationOwnedByApp = false
        // lastOff 只在本应用真正关 AP 成功（closeQuietly 回 true）时写入；车主热点只借不关返回 false。
        val closedByApp = closeQuietly(held, ownedByApp)
        machine.onReleaseResult(now(), closedByApp)
    }

    /** 返回本应用是否真的把这个热点关掉了：车主热点（ownedByApp=false）绝不关、返回 false。 */
    private fun closeQuietly(held: Any, ownedByApp: Boolean): Boolean {
        // 车主自己开着的热点只借不关：关掉等于替车主关了他的个人热点。
        if (!ownedByApp) {
            note("热点是车主自己开的，不关")
            return false
        }
        // 安卓 8.0 起系统给的是 LocalOnlyHotspotReservation；5.0～7.x 反射腿给的是读回的 WifiConfiguration，用隐藏接口关。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val manager = wifi ?: return false
            // 关之前先确认热点还在运行：若已被别人/系统关掉（或正在关），再发 setWifiApEnabled(false) 即使回 true
            // 也不代表「本应用关掉了热点」，跳过关闭且不刷新 lastOff，避免无谓的 3.5 秒冷却。
            if (!legacyApRunningForClose(manager)) {
                note("热点已经不在运行，不重复关闭也不记关闭冷却")
                return false
            }
            return closeLegacyHotspot(held)
        }
        val reservationObj = held as? WifiManager.LocalOnlyHotspotReservation ?: return false
        return try {
            reservationObj.close()
            true
        } catch (t: Throwable) {
            // 关不掉也无妨：系统在本进程退出时会收回；没关成功就不写 lastOff。
            false
        }
    }

    /**
     * 关 5.0～7.x 反射腿开的热点：反射 setWifiApEnabled(false)。关不掉最多是热点还开着（车机上像开了个人热点），
     * 不该让关热点的路径抛出去——异常一律在 [callHidden] 里吞掉记日志。
     *
     * 说明：按本次要求，关闭保持上游原版逻辑（传读回的 WifiConfiguration），不加入「传 null + 延迟补关」的
     * 关闭修复；打开侧的修复（关 WiFi 后申请、状态确认、tbox 误判排除等）不受影响。
     *
     * @return 只有隐藏接口明确回 true（关 AP 成功）才返回 true，用于 lastOff 写入判断。
     */
    @Suppress("DEPRECATION")
    private fun closeLegacyHotspot(held: Any): Boolean {
        val manager = wifi ?: return false
        // 关热点时系统不看这个参数：传读回的配置，读不回时传 null 也一样。
        val config = held as? WifiConfiguration
        val off = callHidden(
            manager, "setWifiApEnabled",
            arrayOf(WifiConfiguration::class.java, Boolean::class.javaPrimitiveType!!), config, false,
        )
        if (off == true) {
            note("反射关掉了热点")
            return true
        }
        note("热点没关掉（隐藏接口没回话或被拦），车机上的热点可能还开着")
        return false
    }

    /** 关热点前的轻量运行状态判断（不 sleep、不等过渡态）：优先 getWifiApState，判不了再问 isWifiApEnabled。 */
    private fun legacyApRunningForClose(manager: WifiManager): Boolean {
        val state = apState(manager)
        if (LocalHotspotRules.isApDisabledState(state) || LocalHotspotRules.isApFailedState(state) ||
            LocalHotspotRules.isApEnabledState(state)
        ) {
            return LocalHotspotRules.isHotspotRunningForClose(state, null)
        }
        val byBool = callHidden(manager, "isWifiApEnabled", arrayOf()) as? Boolean
        return LocalHotspotRules.isHotspotRunningForClose(state, byBool)
    }

    // ---------------------------------------------------------------- 读系统给的热点

    private class ReservationInfo(
        val ssid: String?,
        val passphrase: String?,
        val bssid: String?,
        val security: HotspotSecurity,
        val hint: HotspotBandHint?,
        val apBand: Int? = null,
        val apChannel: Int? = null,
        val apFrequency: Int? = null,
        val channelField: Int? = null,
    )

    @Suppress("DEPRECATION")
    private fun legacyFields(config: WifiConfiguration): List<Int?> = listOf(
        intField(config, "apBand"),
        intField(config, "apChannel"),
        intField(config, "apFrequency"),
        intField(config, "channel"),
    )

    @Suppress("DEPRECATION")
    private fun readReservation(held: Any): ReservationInfo {
        // 安卓 8.0 起系统给的是 LocalOnlyHotspotReservation；5.0～7.x 反射腿给的是读回的 WifiConfiguration。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return readLegacyReservation(held)
        val unknown = ReservationInfo(null, null, null, HotspotSecurity.UNKNOWN, null)
        val reservation = held as? WifiManager.LocalOnlyHotspotReservation ?: return unknown
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = reservation.softApConfiguration
            @Suppress("DEPRECATION")
            val ssid = config.ssid
            return ReservationInfo(
                ssid = ssid,
                passphrase = config.passphrase,
                bssid = config.bssid?.toString(),
                security = LocalHotspotRules.securityOf(config.securityType),
                // 频段、信道没有公开的取值接口，从系统给的文字描述里读（读不出再只读探测属性/节点）。
                hint = LocalHotspotRules.bandHintFromDescription(config.toString()),
            )
        }
        @Suppress("DEPRECATION")
        val config = reservation.wifiConfiguration
            ?: return ReservationInfo(null, null, null, HotspotSecurity.UNKNOWN, null)
        val passphrase = config.preSharedKey
        val fields = legacyFields(config)
        return ReservationInfo(
            ssid = config.SSID,
            passphrase = passphrase,
            bssid = config.BSSID,
            security = if (passphrase.isNullOrEmpty()) HotspotSecurity.NO_PASSPHRASE else HotspotSecurity.OK,
            hint = LocalHotspotRules.bandHintFromLegacy(fields[0], fields[1]),
            apBand = fields[0],
            apChannel = fields[1],
            apFrequency = fields[2],
            channelField = fields[3],
        )
    }

    /**
     * 5.0～7.x（含 API 19）反射腿开的热点：[held] 是从系统读回的 WifiConfiguration，网络名和口令就在公开字段里
     * （wpa_supplicant 的存法带一对引号，读时去掉）。BSSID 一般没有；频段、信道、频率隐藏字段全部只读反射尝试，
     * 字段不存在、被拦或值非法都在解析层安全忽略，绝不抛 NoSuchFieldError / NoSuchMethodError。
     */
    @Suppress("DEPRECATION")
    private fun readLegacyReservation(held: Any): ReservationInfo {
        val config = held as? WifiConfiguration
            ?: return ReservationInfo(null, null, null, HotspotSecurity.UNKNOWN, null)
        val passphrase = LocalHotspotRules.unquoted(config.preSharedKey)
        var fields = legacyFields(config)
        if (LocalHotspotRules.frequencyFromConfigFields(fields[0], fields[1], fields[2], fields[3]) == null) {
            // 手里的配置快照字段读不到时，再只读反射一次系统实时 getWifiApConfiguration() 试字段（不改任何配置）。
            val live = readLiveApConfiguration()
            if (live != null) {
                val liveFields = legacyFields(live)
                fields = listOf(
                    fields[0] ?: liveFields[0],
                    fields[1] ?: liveFields[1],
                    fields[2] ?: liveFields[2],
                    fields[3] ?: liveFields[3],
                )
            }
        }
        return ReservationInfo(
            ssid = LocalHotspotRules.unquoted(config.SSID),
            passphrase = passphrase,
            bssid = config.BSSID,
            security = if (passphrase.isNullOrEmpty()) HotspotSecurity.NO_PASSPHRASE else HotspotSecurity.OK,
            hint = LocalHotspotRules.bandHintFromLegacy(fields[0], fields[1]),
            apBand = fields[0],
            apChannel = fields[1],
            apFrequency = fields[2],
            channelField = fields[3],
        )
    }

    /** API 19 等老系统只读反射 WifiManager.getWifiApConfiguration：捕获一切异常/链接错误返回 null，绝不改写热点配置。 */
    @Suppress("DEPRECATION")
    private fun readLiveApConfiguration(): WifiConfiguration? {
        val manager = wifi ?: return null
        return try {
            manager.javaClass.getMethod("getWifiApConfiguration").invoke(manager) as? WifiConfiguration
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 报给手机的频率（含来源）：
     * 1. 系统回报的实际频率（安卓 13+ 回调）；
     * 2. WifiConfiguration 隐藏字段（apBand/apChannel、apFrequency、channel）里有有效信道/频率；
     * 3. 系统属性候选（SystemProperties.get 反射，只读）；
     * 4. /sys 无线驱动信道节点（只读小文件，权限/不存在失败静默忽略）；
     * 5. 都读不到才退回 [LocalHotspotRules.estimateFrequency] 推测（不盲改协议信道字段为 0）。
     */
    private fun resolveFrequency(read: ReservationInfo, interfaceName: String): Pair<Int, HotspotFrequencySource> {
        val reported = infoWatcher?.frequencyMhz ?: 0
        if (LocalHotspotRules.isWifiChannelFrequency(reported)) {
            return reported to HotspotFrequencySource.REPORTED
        }
        val fromConfig = LocalHotspotRules.frequencyFromConfigFields(read.apBand, read.apChannel, read.apFrequency, read.channelField)
        if (fromConfig != null) {
            note("热点信道读取命中：${fromConfig.detail} → ${fromConfig.frequencyMhz} MHz")
            return fromConfig.frequencyMhz to fromConfig.source
        }
        for (key in LocalHotspotRules.HOTSPOT_CHANNEL_PROPERTY_KEYS) {
            val raw = readSystemProperty(key) ?: continue
            val reading = LocalHotspotRules.frequencyFromProperty(key, raw) ?: continue
            note("热点信道读取命中：${reading.detail} → ${reading.frequencyMhz} MHz")
            return reading.frequencyMhz to reading.source
        }
        for (path in LocalHotspotRules.driverChannelPaths(interfaceName)) {
            val text = readSmallTextFile(path) ?: continue
            val reading = LocalHotspotRules.frequencyFromDriverText(path, text) ?: continue
            note("热点信道读取命中：${reading.detail} → ${reading.frequencyMhz} MHz")
            return reading.frequencyMhz to reading.source
        }
        val fallback = LocalHotspotRules.estimateFrequency(read.hint, reported)
        note("热点信道只读探测未拿到真实信道，暂按推测频率 ${fallback.first} MHz（${fallback.second.label}）")
        return fallback
    }

    /** 只读系统属性：反射 SystemProperties.get(String, String)，catch Throwable 保证任何 ROM 都不抛；不开 getprop 子进程。 */
    private fun readSystemProperty(key: String): String? = try {
        val method = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String)?.takeIf { it.isNotBlank() }
    } catch (t: Throwable) {
        null
    }

    /** 只读 /sys 小文本节点（限读前 64 字节）；权限不足、节点不存在、SELinux 拦截等一律静默返回 null。 */
    private fun readSmallTextFile(path: String): String? {
        return try {
            val file = File(path)
            if (!file.isFile || !file.canRead()) return null
            val input = FileInputStream(file)
            try {
                val buffer = ByteArray(64)
                var total = 0
                while (total < buffer.size) {
                    val n = input.read(buffer, total, buffer.size - total)
                    if (n <= 0) break
                    total += n
                }
                String(buffer, 0, total, Charsets.UTF_8)
            } finally {
                try {
                    input.close()
                } catch (t: Throwable) {
                    // 关闭失败忽略。
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun intField(target: Any, name: String): Int? {
        return try {
            var type: Class<*>? = target.javaClass
            var found: java.lang.reflect.Field? = null
            while (type != null && found == null) {
                val current = type
                found = try {
                    current.getField(name)
                } catch (t: Throwable) {
                    try {
                        current.getDeclaredField(name)
                    } catch (t2: Throwable) {
                        null
                    }
                }
                type = current.superclass
            }
            val field = found ?: return null
            try {
                field.isAccessible = true
            } catch (t: Throwable) {
                // 不能改可访问性时按原样读，失败由外层 catch Throwable 兜底。
            }
            field.getInt(target)
        } catch (t: Throwable) {
            // NoSuchFieldException / IllegalAccessException / SecurityException / NoSuchFieldError 等一律安全降级。
            null
        }
    }

    private fun reasonText(reason: Int): String = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) "原因 $reason" else when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "没有可用的信道"
        WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC ->
            "系统内部错误（刚关掉热点又马上申请、或安卓 8～12 系统定位开关没开时常见）"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "当前状态开不了：车机可能开着个人热点或在共享网络，或者本应用不在前台"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "系统策略不允许开热点"
        else -> "原因 $reason"
    }

    // ---------------------------------------------------------------- 工具

    private fun stationEnabled(): Boolean = try {
        wifi?.isWifiEnabled == true
    } catch (e: RuntimeException) {
        false
    }

    /** 车机作为终端正连着的 WiFi 的频率（日志用），没连为 0。 */
    @Suppress("DEPRECATION")
    private fun stationFrequency(): Int {
        // WifiInfo.getFrequency 是安卓 5.0 起的接口（4.4 的 WifiInfo 里根本没有这个方法），
        // 低版本直接调会 NoSuchMethodError（Error，catch 不住），必须先判版本。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return 0
        return try {
            val info = wifi?.connectionInfo
            if (info == null || info.networkId == -1) 0 else info.frequency.coerceAtLeast(0)
        } catch (e: RuntimeException) {
            0
        }
    }

    /**
     * 车机作为终端正连着的 WiFi 上的 IPv4，没连为 null。选热点网卡时排除它：能一边连 WiFi 一边开热点的车机上，
     * 它可能被误当成热点地址。
     */
    @Suppress("DEPRECATION")
    private fun stationIpv4(): String? = try {
        val ip = wifi?.connectionInfo?.ipAddress ?: 0
        if (ip == 0) null else "${ip and 0xFF}.${ip ushr 8 and 0xFF}.${ip ushr 16 and 0xFF}.${ip ushr 24 and 0xFF}"
    } catch (e: RuntimeException) {
        null
    }

    /** 开着的网卡和上面的 IPv4（不含回环、链路本地）。 */
    private fun snapshot(): Map<String, Set<String>> {
        val out = HashMap<String, Set<String>>()
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return out
            for (nif in Collections.list(all)) {
                val up = try {
                    nif.isUp && !nif.isLoopback
                } catch (e: SocketException) {
                    false
                }
                if (!up) continue
                val addresses = Collections.list(nif.inetAddresses)
                    .filter { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
                    .mapNotNull { it.hostAddress }
                    .toSet()
                if (addresses.isNotEmpty()) out[nif.name] = addresses
            }
        } catch (e: SocketException) {
            // 读不到就当没有，找不到地址时会报出来。
        } catch (e: RuntimeException) {
            // 同上。
        }
        return out
    }

    /** 安卓 11 起以高 targetSdk 运行时一般返回 null（系统不给普通应用网卡 MAC），由 [LocalHotspotRules.pickBssid] 退到占位值。 */
    private fun hardwareAddress(name: String): ByteArray? = try {
        NetworkInterface.getByName(name)?.hardwareAddress
    } catch (e: SocketException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun now() = SystemClock.elapsedRealtime()

    companion object {
        /** 热点开好后等网卡上出现地址的上限（部分车机实测要 4 秒多，留足余量）。 */
        const val ADDRESS_WAIT_MS = 8_000L
        const val ADDRESS_POLL_MS = 100L

        /** 挂上了热点信息回调时，系统开好热点后等它回报实际频率和 BSSID 的上限（到点按推测）。 */
        const val INFO_WAIT_MS = 1_500L

        /** 车机 WiFi 还开着时，「只有一个 wlan 地址就用它」的兜底在系统开好热点这么久以后才用（车主实测过 1.5 秒够）。 */
        const val WLAN_FALLBACK_DELAY_MS = 1_500L

        /** 停掉后过这么久才关热点：让会话收尾时最后几个包先发出去。 */
        const val STOP_DRAIN_MS = 200L

        /** coolDown 的宽限期：无线刚停就留这么久让紧跟着的新会话 keepWarm/create 接管，过期代次的任务会被直接丢弃。 */
        const val COOLDOWN_GRACE_MS = 600L

        private const val MIN_GAP_TEXT = "3.5 秒"

        /** 申请热点的系统调用多久没返回就记下它卡在哪里，之后每隔多久再记一次。 */
        private const val CALL_WATCH_FIRST_MS = 3_000L
        private const val CALL_WATCH_REPEAT_MS = 5_000L
        private const val STACK_FRAMES = 12

        /** 反射腿申请后轮询确认热点真起来的间隔与最长等待（对齐 0.3.3 成功版的 10 秒）。 */
        private const val LEGACY_START_POLL_MS = 250L
        private const val LEGACY_START_WAIT_MS = 10_000L

        /** 检测到热点处于「正在开/正在关」的过渡态时，最多等这么久再下结论，每 [AP_SETTLE_POLL_MS] 看一次。 */
        private const val AP_SETTLE_WAIT_MS = 2_500L
        private const val AP_SETTLE_POLL_MS = 250L

        /**
         * 反射腿申请热点前，若车机 WiFi 开着就先关掉它：老系统 WiFi 开着时开热点会静默失败。
         * 最多等 [STATION_OFF_WAIT_MS] 让它关下去（每 [STATION_OFF_POLL_MS] 看一次），等不到也照旧申请。
         * 特意短于状态机的 10 秒应答超时，配合「看门狗与申请在同一工作线程」，等待期间不会被判超时。
         */
        private const val STATION_OFF_WAIT_MS = 6_000L
        private const val STATION_OFF_POLL_MS = 250L

        @Volatile
        private var instance: LocalHotspotOwner? = null

        /** 进程里唯一的一个（系统按进程记热点申请）。 */
        fun get(context: Context): LocalHotspotOwner =
            instance ?: synchronized(this) { instance ?: LocalHotspotOwner(context).also { instance = it } }

        /** 本进程用过热点才有；没用过返回 null（不为此建工作线程）。 */
        fun existing(): LocalHotspotOwner? = instance
    }
}
