package io.github.gcbond.openhc.audio

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.gcbond.openhc.core.dmsdp.audio.AudioBus
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.legacyStreamType
import io.github.gcbond.openhc.settings.AudioPreferences
import java.io.Closeable
import java.util.EnumMap

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `OpenHC-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路用 [AudioArrivalStats] 统计收包速率、包间隔抖动和放空次数，区分「上游没发包/丢包」与「车机消费慢」；
 *   正常周期摘要每 [PERIODIC_STATS_INTERVAL_MS]ms 一条并带上延迟拆分，放空等异常按 [ABNORMAL_LOG_INTERVAL_MS]ms 限流告警。
 */
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 [WIRELESS_CUSHION_MILLIS]（[AudioTuning.withCushion]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
    /** 音频通道疑似已坏（[AudioEvent.SetupUnanswered] 的连续计数）：实现方决定要不要结束连接重连。 */
    private val onChannelSuspect: (Int) -> Unit = {},
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()

    /**
     * 播视频时的音乐参数：**中等厚度**，兼顾音画同步和不断音。
     *
     * 不能直接用默认那套：默认起播 80ms、音轨 40ms，是给「纯听音乐、延迟越低越好」准备的。
     * 无线链路抖动比这大，缓冲薄到 80ms 会频繁欠载、重新起播，听起来声音抢在画面前面，
     * 而且欠载重建会占着低延迟输出路径，和视频解码抢 CPU，画面跟着卡。
     *
     * 也不能用纯音乐的厚缓冲（无线还要再多垫 [WIRELESS_CUSHION_MILLIS]）：总延迟接近一秒，
     * 就是音画不同步。这里取中间值，并且**不申请低延迟输出**，让系统用普通缓冲，抗抖动更稳。
     */
    private val videoTuning: AudioTuning = prefs.playbackTuning().let {
        AudioTuning(
            startMillis = 250,
            targetMillis = 350,
            maxMillis = 800,
            trackMillis = 150,
            startWindowMillis = 0,
            trimHoldMillis = 600_000,
            extraDelayMillis = it.extraDelayMillis,
            lowLatency = false,
            mediaStream = it.mediaStream,
            navigationStream = it.navigationStream,
        )
    }

    /** 视频这会儿在不在出帧（[onVideoActive]）：只影响之后新建的音乐播放器。 */
    @Volatile
    private var videoActive = false

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、SSRC、通道）。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private val unsupportedSessions = HashSet<String>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)
    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    // ---------------- 导航播报时的媒体增益补偿（开关开启时） ----------------
    // 手机播报导航时，手机系统自己会把音乐 App 压低（标准焦点做法），HiCar 抓走发来的音乐数据已经是压低后的
    // （实测鸿蒙压到 20%）。开关开启时我们不申请导航焦点，车机系统不压音轨，并在手机要导航焦点的窗口内
    // 按实测幅度比值把媒体数据增益回去（[AudioPlayer.setCompensation]，带限幅）。开关关闭时不添加增益。
    // 只在 [lock] 里读写。

    /** 手机在要导航焦点（增益补偿开关开）：这期间手机的媒体数据是被压低的。 */
    private var navWindowOpen = false
    private var navWindowAt = 0L

    /** 手机已放弃导航焦点（数据可能还在队列里压着一段压低的，等幅度真恢复才收窗）。 */
    private var navAbandoned = false
    private var navAbandonedAt = 0L

    /** 窗口外的媒体幅度滚动基线（线性，1.0 = 满幅）；窗口开启时冻结成补偿的参照。 */
    private var mediaBaselineEma = 0f

    /** 这次窗口的基线（开窗时媒体还没被压低的幅度）。 */
    private var navWindowBaseline = 0f

    /** 当前补偿增益（1 = 不补）。 */
    private var mediaCompensation = 1f

    // ---------------- 分通道音量与压低来源监控（只在 [lock] 里读写） ----------------
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val duckMonitor = AudioDuckMonitor()
    private var sessionMultiBus: Boolean? = null
    private var sessionSawNavigationStream = false
    private var lastChannelMonitorAt = 0L
    private val lastSystemStreamVolumes = HashMap<Int, Int>()

    /** 压低观察明细降频：判据不变时每 [PERIODIC_STATS_INTERVAL_MS]ms 一条，判据切换时立即记（只在 [lock] 里读写）。 */
    private var lastDuckObservedLogAt = 0L
    private var lastDuckObservedEvidence: AudioDuckMonitor.Evidence? = null

    /** PCM 头抽样日志限流：起播前几条全留，之后每 [PERIODIC_STATS_INTERVAL_MS]ms 一条（只在 [lock] 里读写）。 */
    private var pcmHeaderBurstLogged = 0
    private var lastPcmHeaderNoteAt = 0L
    private var suppressedPcmHeaderNotes = 0

    /** RTP 序号跳变告警限流（只在 [lock] 里读写）。 */
    private var lastRtpGapNoteAt = 0L
    private var suppressedRtpGapNotes = 0

    /** 最近一次收到控制连接上的声音（[AudioStreamInfo.CONTROL_SESSION_ID] 开头的会话）的时刻。 */
    private var lastControlAudioAt = 0L

    /** 最近一次收到任意可播放音频包的时刻：视频断流看门狗用它判断手机是否还在出声。 */
    @Volatile
    var lastAudioPacketAtMillis = 0L
        private set

    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        lateinit var player: AudioPlayer
        var packets = 0L

        /** 这一路的到达与放空归因统计（与其它路分开，避免导航音路掩盖音乐路或反之）。只在 [lock] 里读写。 */
        val arrivalStats = AudioArrivalStats()
        var transportLabel = ""
        var lastDetailedStatsAt = 0L
        var lastAbnormalLogAt = 0L
        var suppressedStarvations = 0
        var idleSkipsAtLastLog = 0L

        /** 打过告警、还没配过恢复日志的放空为 true：只给告警过的放空配一条恢复 INFO。 */
        var starvedWarnedOpen = false
        var lastDropLogAt = 0L
        var suppressedDrops = 0
        var lastFailedLogAt = 0L
        var suppressedFailures = 0

        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            // 幅度统计约每 100ms 一条，交给补偿和压低来源监控，不走通用日志防刷屏。
            if (event is AudioPlayer.Event.Rms) {
                onAudioRms(this, event)
                return
            }
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (closed) return
                when (event) {
                    is AudioPlayer.Event.Starved -> {
                        arrivalStats.onStarvation(now)
                        // 清空这一秒摘要窗口计数，告警统一在这里按限流输出，避免同一时刻再冒一条窗口摘要。
                        arrivalStats.pollSummary(now)
                        if (lastAbnormalLogAt == 0L || now - lastAbnormalLogAt >= ABNORMAL_LOG_INTERVAL_MS) {
                            val idleDelta = (player.emptySkips - idleSkipsAtLastLog).coerceAtLeast(0L)
                            Log.w(
                                TAG,
                                "[$attemptId] ${label()}播放器：$event；${arrivalStats.snapshot(now).summaryText()}；" +
                                    "窗口内空转跳过 $idleDelta 次，累计空转跳过 ${player.emptySkips} 次" +
                                    omittedLogSuffix(suppressedStarvations, "次放空"),
                            )
                            lastAbnormalLogAt = now
                            suppressedStarvations = 0
                            idleSkipsAtLastLog = player.emptySkips
                            starvedWarnedOpen = true
                        } else {
                            suppressedStarvations++
                        }
                    }
                    is AudioPlayer.Event.Resumed -> {
                        if (starvedWarnedOpen) {
                            starvedWarnedOpen = false
                            Log.i(TAG, "[$attemptId] ${label()}播放器：$event")
                        }
                    }
                    is AudioPlayer.Event.Dropped -> {
                        if (lastDropLogAt == 0L || now - lastDropLogAt >= ABNORMAL_LOG_INTERVAL_MS) {
                            Log.w(TAG, "[$attemptId] ${label()}播放器：$event" + omittedLogSuffix(suppressedDrops, "次丢帧报告"))
                            lastDropLogAt = now
                            suppressedDrops = 0
                        } else {
                            suppressedDrops++
                        }
                    }
                    is AudioPlayer.Event.Failed -> {
                        if (event.fatal || lastFailedLogAt == 0L || now - lastFailedLogAt >= ABNORMAL_LOG_INTERVAL_MS) {
                            Log.w(
                                TAG,
                                "[$attemptId] ${label()}播放器：$event" + omittedLogSuffix(suppressedFailures, "条非致命错误"),
                            )
                            lastFailedLogAt = now
                            suppressedFailures = 0
                        } else {
                            suppressedFailures++
                        }
                    }
                    else -> {
                        Log.i(TAG, "[$attemptId] ${label()}播放器：$event")
                        if (event is AudioPlayer.Event.TrackReady) {
                            logChannelMonitorLocked("音轨就绪（${label()}）", force = true)
                        }
                    }
                }
            }
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> sound(true)
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) sound(false)
                else -> Unit
            }
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                if (usage == AudioUsage.NAVIGATION) {
                    logDuckEventsLocked(duckMonitor.onNavSounding(on, now))
                }
                logChannelMonitorLocked("播放器出声状态：${label()} ${if (on) "开始" else "停止"}", force = usage == AudioUsage.NAVIGATION)
            }
            val controller = focusController() ?: return
            // 增益补偿模式：导航一路不申请焦点，避免车机重复压低音乐，由数据增益补偿。
            if (on && usage == AudioUsage.NAVIGATION && prefs.navDuckMedia) return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            sound(false)
            player.close()
        }

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        logAudioEventThrottled(event)
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val phase = when (event.phase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) focusController()?.callStateChanged(phase)
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active, voiceIsSeparate())
            is AudioEvent.SpeakerDeclared -> synchronized(lock) {
                sessionMultiBus = event.plan.multiBus
                logChannelMonitorLocked("扬声器能力声明（多总线分流 ${if (event.plan.multiBus) "开" else "关"}）", force = true)
            }
            is AudioEvent.StreamRouted -> {
                if (event.unknownUsage) Log.w(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
                synchronized(lock) {
                    if (event.route == AudioRoute.NAVIGATION) sessionSawNavigationStream = true
                    logChannelMonitorLocked("手机分路结果：$event", force = event.route == AudioRoute.NAVIGATION)
                }
            }
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.SetupUnanswered -> onChannelSuspect(event.consecutive)
            is AudioEvent.TransportFallback -> onTransportFallback(event)
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    override fun onAudioPacket(packet: AudioPacket) {
        val stale = ArrayList<Stream>(0)
        try {
            deliver(packet, stale)
        } finally {
            for (stream in stale) stream.finish()
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；要关掉的旧播放器放进 [stale]，由调用方出锁之后关。 */
    private fun deliver(packet: AudioPacket, stale: MutableList<Stream>) {
        synchronized(lock) {
            if (closed) return
            if (!packet.playable) {
                muted++
                if (muted == 1L) Log.w(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return
            }
            val stream = streamFor(packet, stale) ?: return
            val now = SystemClock.elapsedRealtime()
            if (packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)) lastControlAudioAt = now
            lastAudioPacketAtMillis = now
            stream.transportLabel = packet.stream.transport.label
            val target = stream.player
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            stream.packets++
            stream.arrivalStats.onPacket(now, expectedPacketIntervalMs(packet))
            if (now - stream.lastDetailedStatsAt >= PERIODIC_STATS_INTERVAL_MS) {
                // 每 30 秒一条合并摘要（到达归因 + 延迟拆分合在一起），不再每 500 包单独刷统计。
                stream.lastDetailedStatsAt = now
                stream.arrivalStats.pollSummary(now)
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                Log.i(
                    TAG,
                    "[$attemptId] ${stream.label()}播放摘要（${stream.transportLabel}）：${stream.arrivalStats.snapshot(now).summaryText()}；" +
                        "累计送进 ${stream.packets} 包（静音 $muted）；${target.latency ?: "延迟还没测到"}；" +
                        "起播压回丢 ${target.startTrimmedMillis}ms，削峰丢 ${target.trimmedMillis}ms（${target.trimmedChunks} 块），" +
                        "突发超限丢 ${target.droppedMillis}ms，累计放空 ${target.starvations} 次$underruns，" +
                        "空转跳过累计 ${target.emptySkips} 次",
                )
            } else {
                // 非异常的每秒摘要只更新统计不打日志（满足降频）；窗口内出现放空时按异常限流补一条归因摘要。
                val summary = stream.arrivalStats.pollSummary(now)
                if (summary != null && summary.starvations > 0 &&
                    (stream.lastAbnormalLogAt == 0L || now - stream.lastAbnormalLogAt >= ABNORMAL_LOG_INTERVAL_MS)
                ) {
                    val idleDelta = (target.emptySkips - stream.idleSkipsAtLastLog).coerceAtLeast(0L)
                    Log.w(
                        TAG,
                        "[$attemptId] ${stream.label()}异常窗口摘要：${summary.summaryText()}；窗口内空转跳过 $idleDelta 次" +
                            omittedLogSuffix(stream.suppressedStarvations, "次放空"),
                    )
                    stream.lastAbnormalLogAt = now
                    stream.suppressedStarvations = 0
                    stream.idleSkipsAtLastLog = target.emptySkips
                }
            }
        }
    }

    /**
     * 视频开始/停止出帧时由视频侧调用。
     *
     * 只影响**之后新建**的音乐播放器：已经在播的播放器换缓冲要重建音轨，会断一下声音，比不同步更难受。
     * 实际使用中投屏时视频流一直在，第一个音乐播放器建出来就是对的。
     */
    fun onVideoActive(active: Boolean) {
        if (videoActive == active) return
        videoActive = active
        Log.i(TAG, "[$attemptId] 视频${if (active) "开始出帧，音乐改用薄缓冲（保证音画同步）" else "停止出帧，音乐恢复厚缓冲"}")
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            logDuckEventsLocked(duckMonitor.close(SystemClock.elapsedRealtime()))
            streams.values.toList().also { streams.clear() }
        }
        for (stream in all) stream.finish()
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(app, FocusListener()).also { focus = it }
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            synchronized(lock) {
                val old = volumes[usage] ?: 1f
                volumes[usage] = volume
                for (stream in streams.values) if (stream.usage == usage) stream.player.setVolume(volume)
                if (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION) {
                    Log.i(TAG, "[$attemptId] [音频监控] 车机本地调整${usage.label}音轨音量：%.2f → %.2f".format(old, volume))
                    logChannelMonitorLocked("车机本地音量策略变化", force = true)
                }
            }
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            val message = when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> CarAudioFocus.GAINED
                AudioFocusPolicy.PhoneChange.LOST -> CarAudioFocus.LOST
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> CarAudioFocus.LOST_TRANSIENT
                AudioFocusPolicy.PhoneChange.DUCK -> CarAudioFocus.DUCK
            }
            if (synchronized(lock) { closed }) return
            tellPhone(message)
        }

        override fun onLog(message: String) {
            Log.i(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }
    }

    /**
     * 手机有没有把语音助手（提示与语音）单独分流成一路。
     *
     * 分流时回答在独立的一路上，压低媒体那一路（音乐）才能听清；不分流时提示音、音乐、回答全混在媒体一路，
     * 压低媒体等于把回答自己也压到 30%——实测鸿蒙 NEXT 和 4.2 都不分流，表现就是「助手回答声音很小、
     * 但点击的提示音正常」。所以只有看到真的建出过「提示与语音」的播放器，才算分流。
     */
    private fun voiceIsSeparate(): Boolean = synchronized(lock) {
        streams.values.any { it.usage == AudioUsage.ASSISTANT }
    }

    // ---------------- 共存补偿 ----------------

    /**
     * 播放器幅度统计（约每 100ms 一条）：先喂给压低来源监控和分通道周期监控；媒体一路再按开关决定是否做增益补偿。
     * 补偿用的幅度是乘增益**之前**的原始数据，因此开关开着也能判断手机有没有在数据里压低音乐。
     */
    private fun onAudioRms(stream: Stream, event: AudioPlayer.Event.Rms) {
        synchronized(lock) {
            if (closed) return
            val now = SystemClock.elapsedRealtime()
            logDuckEventsLocked(duckMonitor.onTick(now))
            if (stream.usage == AudioUsage.MEDIA) {
                logDuckEventsLocked(
                    duckMonitor.onMediaRms(now, event.amplitude, stream.player.volume, stream.player.compensationGain),
                )
            }
            logChannelMonitorLocked("周期监控", force = false)
            if (stream.usage != AudioUsage.MEDIA) return
            if (!prefs.navDuckMedia) {
                if (navWindowOpen || mediaCompensation != 1f) closeNavWindowLocked()
                val idleAmp = event.amplitude
                mediaBaselineEma = if (mediaBaselineEma == 0f) idleAmp else mediaBaselineEma * 0.7f + idleAmp * 0.3f
                return
            }
            val amp = event.amplitude
            if (!navWindowOpen) {
                mediaBaselineEma = if (mediaBaselineEma == 0f) amp else mediaBaselineEma * 0.7f + amp * 0.3f
                return
            }
            // 超时兜底：手机丢了「放弃焦点」消息时窗口最多再多留 [NAV_CLOSE_MILLIS]，平时最长 [NAV_WINDOW_MAX_MILLIS]。
            val deadline = if (navAbandoned) navAbandonedAt + NAV_CLOSE_MILLIS else navWindowAt + NAV_WINDOW_MAX_MILLIS
            if (now > deadline) {
                Log.i(TAG, "[$attemptId] 共存补偿：窗口超时关闭")
                closeNavWindowLocked()
                return
            }
            val baseline = navWindowBaseline
            if (baseline < BASELINE_NOISE_FLOOR) return
            val ratio = (baseline / amp.coerceAtLeast(1e-6f)).coerceIn(1f, COMPENSATION_MAX)
            val next = when {
                amp >= baseline * RECOVER_RATIO -> 1f
                amp >= baseline * DUCK_RATIO -> ratio
                ratio > mediaCompensation -> (mediaCompensation + ATTACK_STEP).coerceAtMost(ratio)
                else -> ratio
            }
            if (kotlin.math.abs(next - mediaCompensation) > 0.3f) {
                Log.i(
                    TAG,
                    "[$attemptId] 共存补偿：媒体幅度 %.1fdBFS（基线 %.1fdBFS），增益 %.2f → %.2f".format(
                        20 * kotlin.math.log10(amp.coerceAtLeast(1e-6f).toDouble()),
                        20 * kotlin.math.log10(baseline.toDouble()),
                        mediaCompensation,
                        next,
                    ),
                )
            }
            mediaCompensation = next
            applyCompensationLocked()
            // 手机已放弃导航焦点、数据也恢复了：收窗，基线恢复滚动更新。
            if (navAbandoned && amp >= baseline * RECOVER_RATIO) closeNavWindowLocked()
        }
    }

    /** 开补偿窗口：手机要导航焦点（共存模式）。基线取开窗前滚动的媒体幅度。 */
    private fun openNavWindowLocked() {
        navWindowOpen = true
        navWindowAt = SystemClock.elapsedRealtime()
        navAbandoned = false
        navWindowBaseline = if (mediaBaselineEma > BASELINE_NOISE_FLOOR) mediaBaselineEma else 0f
        mediaCompensation = 1f
        applyCompensationLocked()
        if (navWindowBaseline >= BASELINE_NOISE_FLOOR) {
            Log.i(TAG, "[$attemptId] 共存补偿：开窗（媒体基线 %.1fdBFS）".format(20 * kotlin.math.log10(navWindowBaseline.toDouble())))
        }
    }

    /** 关补偿窗口：数据已恢复（或超时兜底）。恢复原样。 */
    private fun closeNavWindowLocked() {
        navWindowOpen = false
        navAbandoned = false
        navWindowBaseline = 0f
        mediaCompensation = 1f
        applyCompensationLocked()
    }

    private fun applyCompensationLocked() {
        for (stream in streams.values) {
            if (stream.usage == AudioUsage.MEDIA) stream.player.setCompensation(mediaCompensation)
        }
    }

    // ---------------- 诊断监控日志（标签 OpenHC-Audio，带 [音频监控] 前缀，会进导出日志） ----------------

    /** 非周期生命周期事件原样打 INFO；拆包里的周期 PCM 头抽样、高频 RTP 跳变提示按规则降频。 */
    private fun logAudioEventThrottled(event: AudioEvent) {
        if (event !is AudioEvent.Note) {
            Log.i(TAG, "[$attemptId] $event")
            return
        }
        val msg = event.message
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            when {
                msg.startsWith("PCM 头（") -> {
                    if (pcmHeaderBurstLogged < PCM_HEADER_BURST_COUNT) {
                        pcmHeaderBurstLogged++
                        lastPcmHeaderNoteAt = now
                        Log.i(TAG, "[$attemptId] $event")
                    } else if (now - lastPcmHeaderNoteAt >= PERIODIC_STATS_INTERVAL_MS) {
                        Log.i(
                            TAG,
                            "[$attemptId] $event" + omittedLogSuffix(suppressedPcmHeaderNotes, "条 PCM 头抽样"),
                        )
                        lastPcmHeaderNoteAt = now
                        suppressedPcmHeaderNotes = 0
                    } else {
                        suppressedPcmHeaderNotes++
                    }
                }
                msg.contains("RTP 序号跳变") -> {
                    if (lastRtpGapNoteAt == 0L || now - lastRtpGapNoteAt >= ABNORMAL_LOG_INTERVAL_MS) {
                        Log.w(
                            TAG,
                            "[$attemptId] $event" + omittedLogSuffix(suppressedRtpGapNotes, "次序号跳变提示"),
                        )
                        lastRtpGapNoteAt = now
                        suppressedRtpGapNotes = 0
                    } else {
                        suppressedRtpGapNotes++
                    }
                }
                else -> Log.i(TAG, "[$attemptId] $event")
            }
        }
    }

    private fun omittedLogSuffix(count: Int, what: String): String =
        if (count > 0) "（另有 $count ${what}因限流未逐条打印）" else ""

    private fun expectedPacketIntervalMs(packet: AudioPacket): Double = AudioArrivalStats.expectedIntervalMillis(
        isAac = packet.codec == AudioCodec.AAC,
        sampleRate = packet.stream.sampleRate,
        bitsPerSample = packet.stream.bitsPerSample,
        channels = packet.stream.channels,
        lengthBytes = packet.length,
    )

    private fun logDuckEventsLocked(events: List<AudioDuckMonitor.Event>) {
        for (event in events) {
            when (event) {
                is AudioDuckMonitor.Event.Started -> {
                    lastDuckObservedLogAt = 0L
                    lastDuckObservedEvidence = null
                    Log.i(
                        TAG,
                        "[$attemptId] [音频监控][压低来源] 开始观察导航时段：${event.reason}；" +
                            "播报前媒体基线 ${dbfs(event.baseline)} dBFS（同时记录手机焦点、车机音轨音量、系统流音量）",
                    )
                }
                is AudioDuckMonitor.Event.Observed -> {
                    val s = event.sample
                    val evidenceChanged = s.evidence != lastDuckObservedEvidence
                    val due = lastDuckObservedLogAt == 0L || s.nowMillis - lastDuckObservedLogAt >= PERIODIC_STATS_INTERVAL_MS
                    if (!evidenceChanged && !due) continue
                    lastDuckObservedEvidence = s.evidence
                    lastDuckObservedLogAt = s.nowMillis
                    val ratioText = s.ratio?.let { "（基线的 %.0f%%）".format(it * 100) } ?: ""
                    val verdict = when (s.evidence) {
                        AudioDuckMonitor.Evidence.PHONE_DATA_REDUCED ->
                            "判据：原始音乐 PCM 明显变小且车机音轨音量未降 → 支持「手机端压低/调低了发来的音乐」"
                        AudioDuckMonitor.Evidence.LOCAL_VOLUME_CHANGED ->
                            "判据：车机本地媒体音轨音量被调低 → 存在车机侧音量压低"
                        AudioDuckMonitor.Evidence.PHONE_DATA_NORMAL ->
                            "观察：播报中音乐 PCM 保持在基线附近且车机音轨音量未降 → 未见手机压低音乐数据"
                        AudioDuckMonitor.Evidence.BASELINE_UNCLEAR ->
                            "观察：播报前媒体基线过低（音乐未播或太轻），暂不能定量判定"
                        AudioDuckMonitor.Evidence.WARMUP -> "观察中（累计确认样本）"
                    }
                    Log.i(
                        TAG,
                        "[$attemptId] [音频监控][压低来源] 原始PCM ${dbfs(s.amplitude)}dBFS$ratioText，" +
                            "车机音轨音量 ${"%.2f".format(s.trackVolume)}，补偿增益 ${"%.2f".format(s.compensation)}" +
                            "（增益前数据），手机要焦点=${s.phoneFocusWants}，导航流在响=${s.navSounding}，$verdict",
                    )
                }
                is AudioDuckMonitor.Event.Ended -> {
                    lastDuckObservedLogAt = 0L
                    lastDuckObservedEvidence = null
                    val ratioText = event.minRatio?.let { "%.0f%%".format(it * 100) } ?: "未知"
                    val conclusion = when {
                        event.sawPhoneDataReduced && event.sawLocalVolumeChange ->
                            "手机数据压低与车机本地音量调低都出现过"
                        event.sawPhoneDataReduced -> "倾向手机端压低：音乐 PCM 数据本身变小"
                        event.sawLocalVolumeChange -> "车机本地调低过媒体音轨音量"
                        else -> "未捕获到手机压低或本地音轨音量调低；若实车听感仍变小，优先查车机系统混音/焦点层压低"
                    }
                    Log.i(
                        TAG,
                        "[$attemptId] [音频监控][压低来源] 本轮观察结束：持续 ${event.durationMillis}ms，" +
                            "最低媒体幅度 $ratioText（${dbfs(event.minAmplitude)}dBFS），" +
                            "车机音轨音量范围 %.2f~%.2f，结论：$conclusion".format(
                                event.minTrackVolume, event.maxTrackVolume,
                            ),
                    )
                }
            }
        }
    }

    private fun logChannelMonitorLocked(reason: String, force: Boolean) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastChannelMonitorAt < CHANNEL_MONITOR_INTERVAL_MS) return
        lastChannelMonitorAt = now

        val mediaRefStream = referenceStream(AudioUsage.MEDIA)
        val navRefStream = referenceStream(AudioUsage.NAVIGATION)
        val streamIds = LinkedHashSet<Int>()
        streamIds += mediaRefStream
        streamIds += navRefStream
        for (stream in streams.values) streamIds += effectiveStreamOf(stream)

        val volumesText = StringBuilder()
        val changes = ArrayList<String>()
        for (s in streamIds) {
            val volume = readSystemVolume(s)
            val max = readSystemMaxVolume(s)
            if (volumesText.isNotEmpty()) volumesText.append("，")
            volumesText.append("流").append(s).append('=').append(volume ?: "?").append('/').append(max ?: "?")
            if (volume != null) {
                val old = lastSystemStreamVolumes[s]
                if (old != null && old != volume) changes += "流 $s：$old → $volume"
                lastSystemStreamVolumes[s] = volume
            }
        }
        val changeText = if (changes.isEmpty()) "" else {
            "；【注意：系统流音量发生变化（${changes.joinToString("，")}），若未按车机音量键则说明系统/焦点在调音量】"
        }
        val sameStream = mediaRefStream == navRefStream
        val streamConclusion = if (sameStream) {
            "媒体与导航参考流同为 $mediaRefStream${if (mediaRefStream == AudioManager.STREAM_MUSIC) "（STREAM_MUSIC）" else ""}，" +
                "系统音量档不能单独只调其一；但应用内两路 AudioTrack 音量可分别设置"
        } else {
            "媒体参考流 $mediaRefStream、导航参考流 $navRefStream 不同，具备走不同系统音量档的条件"
        }
        val dataConclusion = if (sessionSawNavigationStream || streams.values.any { it.usage == AudioUsage.NAVIGATION }) {
            "已收到独立导航音频路"
        } else {
            "暂未收到独立导航音频路（手机未分流时导航混在媒体 PCM 里，无法只靠车机分开调）"
        }
        val apiNote = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "（安卓8+按 AudioAttributes 路由，流号仅供参考）" else ""
        Log.i(
            TAG,
            "[$attemptId] [音频监控][分通道] $reason：$streamConclusion；$dataConclusion；" +
                "多总线声明=${sessionMultiBus?.toString() ?: "未收到 SpeakerDeclared"}；系统流音量$apiNote：$volumesText$changeText",
        )
        if (streams.isNotEmpty()) {
            val players = streams.values.joinToString("；") { s ->
                val trackStream = effectiveStreamOf(s)
                "${s.label()}→${s.usage.label}，流 $trackStream，音轨音量 %.2f，补偿 %.2f，包数 ${s.packets}".format(
                    s.player.volume, s.player.compensationGain,
                )
            }
            Log.i(TAG, "[$attemptId] [音频监控][分通道] 当前音轨：$players")
        }
    }

    private fun effectiveStreamOf(stream: Stream): Int =
        stream.player.trackStreamType ?: referenceStream(stream.usage, stream.player.tuning)

    private fun referenceStream(usage: AudioUsage, audioTuning: AudioTuning = tuning): Int {
        val configured = audioTuning.streamFor(usage)
        return if (configured != AudioStreamChoice.AUTO) configured else usage.legacyStreamType()
    }

    private fun readSystemVolume(stream: Int): Int? = try {
        audioManager?.getStreamVolume(stream)
    } catch (e: RuntimeException) {
        null
    }

    private fun readSystemMaxVolume(stream: Int): Int? = try {
        audioManager?.getStreamMaxVolume(stream)
    } catch (e: RuntimeException) {
        null
    }

    private fun dbfs(amplitude: Float): String = "%.1f".format(20 * kotlin.math.log10(amplitude.coerceAtLeast(1e-6f).toDouble()))

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val navFocusSignal = message.route == AudioRoute.NAVIGATION || message.focusType == 3
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            val events = when (message.action) {
                PhoneAudioFocus.Action.REQUEST -> duckMonitor.onFocusRequest(
                    navFocusSignal,
                    now,
                    "手机要焦点（type ${message.type}，用途 ${message.usage}，焦点类型 ${message.focusType}，分流 ${message.split}）",
                )
                PhoneAudioFocus.Action.ABANDON ->
                    duckMonitor.onFocusAbandon(navFocusSignal || !message.split, false, now)
                PhoneAudioFocus.Action.ABANDON_ALL -> duckMonitor.onFocusAbandon(false, true, now)
                PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> emptyList()
            }
            logDuckEventsLocked(events)
            if (message.type in 11..13 || message.action == PhoneAudioFocus.Action.OTHER) {
                Log.i(TAG, "[$attemptId] [音频监控] 手机发来音量相关或未解释的音频消息（当前代码不据此调车机音量）：$message")
            }
            logChannelMonitorLocked("手机音频焦点消息（${message.action.label}）", force = navFocusSignal)
        }
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        val controller = focusController() ?: return
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST ->
                if (usage == AudioUsage.NAVIGATION && prefs.navDuckMedia) {
                    // 增益补偿模式：不为导航申请焦点（申请会让车机再压低媒体那一路）；
                    // 手机系统压低了它自己的音乐，开补偿窗口把媒体数据增益回去。
                    Log.i(TAG, "[$attemptId] 手机要导航焦点：增益补偿已开启，不申请导航焦点并开启音乐增益")
                    synchronized(lock) { openNavWindowLocked() }
                } else {
                    controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
                }
            PhoneAudioFocus.Action.ABANDON -> {
                // 手机放弃了导航焦点：只标记，不立刻收窗——队列里可能还压着一段压低的数据，
                // 等实测幅度真恢复（onMediaRms）才收，消除播报结尾的坑。
                if (usage == AudioUsage.NAVIGATION && prefs.navDuckMedia) synchronized(lock) {
                    navAbandoned = true
                    navAbandonedAt = SystemClock.elapsedRealtime()
                }
                if (message.split || usage != AudioUsage.MEDIA || route == null || route == AudioRoute.MEDIA) {
                    controller.phoneAbandoned(usage)
                }
            }
            PhoneAudioFocus.Action.ABANDON_ALL -> {
                synchronized(lock) {
                    if (navWindowOpen) {
                        navAbandoned = true
                        navAbandonedAt = SystemClock.elapsedRealtime()
                    }
                }
                controller.phoneAbandonedAll()
            }
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        Log.i(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /**
     * 手机不认 TCP 方式的数据会话：这次连接已改用 UDP。认得出手机时持久记下编号，
     * 下次连接 [io.github.gcbond.openhc.core.session.AudioSettings.udpPhones] 带上、直接用 UDP，
     * 省掉每轮重连重试 TCP 的白等（实测一台半死的手机连续 6 轮、每轮十几秒）。
     */
    private fun onTransportFallback(event: AudioEvent.TransportFallback) {
        val phone = event.phone ?: return
        prefs.recordUdpPhone(phone.key)
        Log.i(TAG, "[$attemptId] 记下 ${phone.name ?: phone.key} 要用 UDP（${event.reason}），下次连接的数据会话直接用 UDP")
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     * 编码变了的旧播放器从表里拿掉、放进 [stale]（持有 [lock] 时不关它）。
     */
    private fun streamFor(packet: AudioPacket, stale: MutableList<Stream>): Stream? {
        val info = packet.stream
        val key = StreamKey(info.dataSessionId, packet.lane, packet.route)
        streams[key]?.let { existing ->
            if (existing.player.format.encoding == encodingOf(packet.codec)) return existing
            streams.remove(key)
            stale += existing
        }
        if (info.dataSessionId in unsupportedSessions) return null
        val encoding = encodingOf(packet.codec)
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val usage = usageOf(packet.route)
        val stream = Stream(key, usage)
        stream.lastDetailedStatsAt = SystemClock.elapsedRealtime()
        stream.transportLabel = packet.stream.transport.label
        // 播视频时音乐用专门的中等厚度参数（[videoTuning]）：默认那套太薄会欠载抢拍，
        // 纯音乐那套太厚又差一秒。纯听音乐时照旧，无线再多垫一点。
        val videoThin = videoActive && usage == AudioUsage.MEDIA
        val cushioned = wireless && !videoThin && (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION)
        val chosen = when {
            videoThin -> videoTuning
            cushioned -> tuning.withCushion(WIRELESS_CUSHION_MILLIS)
            else -> tuning
        }
        stream.player = AudioPlayer(format, stream, chosen, usage)
        volumes[usage]?.let { stream.player.setVolume(it) }
        if (usage == AudioUsage.MEDIA) {
            stream.player.setCompensation(if (prefs.navDuckMedia) mediaCompensation else 1f)
        }
        streams[key] = stream
        Log.i(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning}",
        )
        return stream
    }

    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        unsupportedSessions += stream.dataSessionId
        Log.w(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = streams.values.filter { it.key.dataSessionId == dataSessionId }
            for (stream in gone) streams.remove(stream.key)
            gone
        }
        for (stream in stopped) {
            stream.finish()
            Log.i(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Audio"

        /** 正常周期统计/监控日志的最小间隔（30 秒摘要；不再按包数每 500 包打一条）。 */
        private const val PERIODIC_STATS_INTERVAL_MS = 30_000L

        /** 异常日志（缓冲放空、丢帧、非致命错误、RTP 跳变）限流间隔：既保留异常证据，又防异常时刷屏。 */
        private const val ABNORMAL_LOG_INTERVAL_MS = 8_000L

        /** 起播 PCM 头原样保留条数（核对字节序与去头规则），之后的每 500 包抽样按 30 秒降频。 */
        private const val PCM_HEADER_BURST_COUNT = 3

        /** 无线时音乐和导航多攒的毫秒数：车机扫描 WiFi 时投屏信道一次停 0.1～0.3 秒，留点余量。 */
        const val WIRELESS_CUSHION_MILLIS = 300

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        /** 分通道状态周期日志最小间隔（30 秒；force=true 的关键事件不受限）。 */
        private const val CHANNEL_MONITOR_INTERVAL_MS = PERIODIC_STATS_INTERVAL_MS

        /** 共存补偿：实测手机把音乐压到 20%（约 -14dB），增益最多补到 5.5 倍留点余量。 */
        private const val COMPENSATION_MAX = 5.5f

        /** 共存补偿：媒体幅度掉到基线这个比例以下才算被压低（低于它才升增益）。 */
        private const val DUCK_RATIO = 0.7f

        /** 共存补偿：幅度回到基线这个比例以上就算压低结束，增益立即降回 1（防过冲）。 */
        private const val RECOVER_RATIO = 0.85f

        /** 共存补偿：基线低于这个幅度（约 -44dBFS，音乐几乎没声）不补，免得把底噪放大。 */
        private const val BASELINE_NOISE_FLOOR = 0.006f

        /** 共存补偿：压低中增益每窗最多升这么多（100ms 一窗，约两窗从 1 到 5）。 */
        private const val ATTACK_STEP = 4f

        /** 共存补偿：手机放弃导航焦点后最多再等这么久收尾（数据恢复即提前收）。 */
        private const val NAV_CLOSE_MILLIS = 3_000L

        /** 共存补偿：手机丢了「放弃焦点」消息时窗口最多留这么久。 */
        private const val NAV_WINDOW_MAX_MILLIS = 30_000L

        fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}
