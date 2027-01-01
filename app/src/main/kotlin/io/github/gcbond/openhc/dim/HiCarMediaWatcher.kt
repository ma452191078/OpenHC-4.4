package io.github.gcbond.openhc.dim

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ecarx.dim_interaction.bussiness.bean.Turn
import org.json.JSONObject

/**
 * 把 HiCar 手机推送的音频元数据（dataType 515）转到仪表盘。
 *
 * 协议：车机发 514 查询能力，手机回 514 能力列表（`ResponseAAData`）；之后音频状态变化时手机推 515
 * `MediaData`（歌名/歌手/专辑/时长/播放状态），并每秒推一条 515 `ElapsedTime` 作为进度。
 * 515 的确认由协议层自动回，本类只负责取字段和推送。
 *
 * 导航元数据（dataType 517）同样在这里转成仪表盘导航卡片。清卡去抖规则（[NavClearDebouncer]）：
 * - 收到 517 `remove` 或 503 `navFocus=HICAR_STOP` 不立刻清卡，延迟 [NAV_CLEAR_DEBOUNCE_MS]ms 再清；
 *   窗口内收到有效非 remove 的 517 更新则取消清卡、直接更新上屏，消除「清卡后 10ms 又重推」的闪烁。
 * - 15 秒无更新兜底清卡、连接结束清理、能力就绪复位仍立即执行（并取消任何未到点的延迟清卡），
 *   旧连接的 400ms 任务绝不会留到下一连接误清新卡片。
 * - JSON 在回调线程解析，卡片状态、`Handler` 任务与仪表推送统一收敛到主线程串行执行。
 */
class HiCarMediaWatcher(private val dim: DimMediaClient) {

    private val handler = Handler(Looper.getMainLooper())
    private val debouncer = NavClearDebouncer()

    // 以下媒体字段与心跳标记只在主线程读写。
    private var title = ""
    private var artist = ""
    private var album = ""
    private var durationMs = 0L
    private var positionMs = 0L
    private var playing = false
    private var heartbeatScheduled = false

    /** 当前已投递到主线程 Handler、还没触发或取消的延迟清卡任务（只在主线程读写）。 */
    private var pendingClearRunnable: Runnable? = null

    /** 延迟清卡代次令牌：每次取消/重排都递增，迟到的旧任务发现令牌不等就直接丢弃（只在主线程读写）。 */
    private var clearTaskGeneration = 0L

    private val navigationTimeout = Runnable {
        applyNavActions(
            debouncer.onIdleTimeout(),
            "超过 ${NAVIGATION_IDLE_TIMEOUT_MS / 1000} 秒没有收到导航更新",
        )
    }

    /** 定时把正在显示的媒体/导航卡片重发一遍，补回车机因模式切换或其它音源抢占丢掉的卡片（只在主线程跑）。 */
    private val heartbeat = Runnable {
        heartbeatScheduled = false
        val nav = debouncer.navigationActive
        val media = playing && title.isNotBlank()
        if (!nav && !media) return@Runnable
        dim.refreshDisplayed(media = media, navigation = nav)
        scheduleHeartbeat()
    }

    /** 手机回报的元数据能力（514 应答）。 */
    fun onCapability(json: String) {
        val text = json.trimEnd('\u0000')
        val ability = runCatching { JSONObject(text).optJSONObject("ResponseAAData") }.getOrNull() ?: return
        val mediaAble = ability.optBoolean("MEDIA")
        val callAble = ability.optBoolean("CALL")
        val navAble = ability.optBoolean("NAVIGATION")
        onMain {
            // 新会话能力就绪：取消上一次连接遗留的延迟清卡/超时任务并复位导航状态；若旧卡还在显示立即清掉。
            handler.removeCallbacks(navigationTimeout)
            applyNavActions(
                debouncer.onCapability(),
                "元数据能力就绪",
                clearLog = "元数据能力就绪：清除并复位仪表盘导航卡片",
            )
            stopHeartbeat()
            Log.i(
                TAG,
                "HiCar 元数据能力：媒体=$mediaAble，通话=$callAble，" +
                    "导航=$navAble，原文=${text.take(300)}",
            )
        }
    }

    /** 一条 515 正文：完整曲目信息 `MediaData` 或每秒一次的进度 `ElapsedTime`（单位都是秒）。 */
    fun onMetadata(json: String) {
        val text = json.trimEnd('\u0000')
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        val media = obj.optJSONObject("MediaData")
        if (media != null) {
            val newTitle = media.optString("Name").trim().takeIf { it.isNotEmpty() }
            val newArtist = media.optString("Artist").trim()
            val newAlbum = media.optString("AlbumName").trim()
            val newDurationMs = media.optInt("TotalTime", 0).coerceAtLeast(0) * 1000L
            val newPositionMs = media.optInt("ElapsedTime", 0).coerceAtLeast(0) * 1000L
            // android.media.session.PlaybackState：3 播放、4/5 快进快退、6 缓冲，其余按暂停/停止。
            val newPlaying = if (media.has("Status")) {
                media.optInt("Status") in 3..5 || media.optInt("Status") == 6
            } else {
                null
            }
            onMain {
                if (newTitle != null) title = newTitle
                artist = newArtist
                album = newAlbum
                durationMs = newDurationMs
                positionMs = newPositionMs
                if (newPlaying != null) playing = newPlaying
                Log.i(TAG, "HiCar 曲目：$title - $artist（$album），时长 ${durationMs}ms，播放=$playing")
                push()
            }
            return
        }
        val elapsed = obj.optInt("ElapsedTime", -1)
        if (elapsed >= 0) {
            onMain {
                positionMs = elapsed * 1000L
                if (title.isNotBlank()) dim.updateProgress(positionMs)
            }
        }
    }

    private fun scheduleHeartbeat() {
        if (heartbeatScheduled) return
        heartbeatScheduled = true
        handler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        handler.removeCallbacks(heartbeat)
        heartbeatScheduled = false
    }

    /** 一条 517 正文：`type` = create/update/remove，`navData` 里是转向、道路、剩余距离等。 */
    fun onNavigation(json: String) {
        try {
            val text = json.trimEnd('\u0000')
            val fields = DimTurnMapper.fromJson(json)
            if (fields == null) {
                // 空占位 create 不算有效更新：不能取消已排队的去抖清卡，否则空报文会把卡片一直吊在仪表上。
                Log.i(TAG, "HiCar 导航报文无可投放内容（原文=${text.take(300)}）")
                return
            }
            if (fields.turnState == Turn.STATE_END) {
                onMain { applyNavActions(debouncer.onRemove(), "手机通知导航结束（517 remove）") }
                return
            }
            // 高德导航中会偶发 transient 的 503 HICAR_STOP + 517 remove，几百毫秒内继续推 update 就不清卡直接更新。
            val turn = fields.toTurn()
            val logLine = "HiCar 导航投放仪表：箭头=${fields.arrow}｜转向码=${fields.rawNaviTurnMode.ifEmpty { "空" }}｜" +
                "路名=${fields.streetName}｜" +
                "下一动作=${fields.nextDistanceMeters}m｜全程=${fields.totalDistanceMeters}m｜" +
                "剩余=${fields.timeSeconds}s"
            onMain {
                applyNavActions(debouncer.onUpdate(), "新导航更新")
                armNavigationTimeout()
                scheduleHeartbeat()
                Log.i(TAG, logLine)
                dim.updateNavigation(turn)
            }
        } catch (t: Throwable) {
            // 跑在 OpenHC-Wireless 协议线程上，Error 也不能漏出去把进程搞崩。
            Log.w(TAG, "处理 517 导航投屏异常：${t.javaClass.name} ${t.message}")
        }
    }

    /** 一条 503 导航焦点正文：`navFocus=HICAR_STOP` 表示手机端导航结束；和 517 remove 一样走去抖清卡。 */
    fun onNavigationFocus(json: String) {
        val text = json.trimEnd('\u0000')
        if (DimTurnMapper.isNavigationStopFocus(text)) {
            Log.i(TAG, "HiCar 导航焦点结束（503 HICAR_STOP，原文=${text.take(200)}）")
            onMain { applyNavActions(debouncer.onRemove(), "手机导航焦点结束（503 HICAR_STOP）") }
        } else {
            Log.i(TAG, "HiCar 导航焦点（原文=${text.take(200)}）")
        }
    }

    /** 连接结束/断开：取消未到点的延迟清卡与超时任务，立即清掉导航卡片并复位会话缓存。 */
    fun onConnectionEnded() {
        onMain {
            handler.removeCallbacks(navigationTimeout)
            stopHeartbeat()
            applyNavActions(
                debouncer.onConnectionEnded(),
                "连接结束",
                clearLog = "连接结束：清除仪表盘导航卡片",
            )
            dim.resetSessionCache()
        }
    }

    private fun onMain(block: () -> Unit) {
        val task = Runnable {
            try {
                block()
            } catch (t: Throwable) {
                Log.w(TAG, "执行仪表状态任务异常：${t.javaClass.name} ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else handler.post(task)
    }

    /** 只在主线程调用。 */
    private fun applyNavActions(
        actions: List<NavClearDebouncer.Action>,
        reason: String,
        clearLog: String = "HiCar 导航结束：清除仪表盘导航卡片（$reason）",
    ) {
        for (action in actions) {
            when (action) {
                NavClearDebouncer.Action.SCHEDULE_CLEAR -> schedulePendingClearTask(reason)
                NavClearDebouncer.Action.CANCEL_CLEAR -> {
                    val hadTask = pendingClearRunnable != null
                    cancelPendingClearTask()
                    if (hadTask) Log.i(TAG, "HiCar 导航清卡去抖：窗口内状态恢复，取消延迟清卡任务")
                }
                NavClearDebouncer.Action.CLEAR_NOW -> {
                    cancelPendingClearTask()
                    handler.removeCallbacks(navigationTimeout)
                    Log.i(TAG, clearLog)
                    dim.updateNavigation(DimTurnMapper.endFields().toTurn())
                }
            }
        }
    }

    /** 只在主线程调用。 */
    private fun schedulePendingClearTask(reason: String) {
        cancelPendingClearTask()
        val generation = clearTaskGeneration
        val task = Runnable {
            // 已在主线程：代次不一致说明任务已被取消或被更新的任务替代，绝不再碰当前状态。
            if (generation != clearTaskGeneration) return@Runnable
            pendingClearRunnable = null
            applyNavActions(debouncer.onDelayedClear(), reason)
        }
        pendingClearRunnable = task
        handler.postDelayed(task, NAV_CLEAR_DEBOUNCE_MS)
        Log.i(TAG, "HiCar 收到导航结束信号（$reason），延迟 ${NAV_CLEAR_DEBOUNCE_MS}ms 去抖后再清卡")
    }

    /** 只在主线程调用。 */
    private fun cancelPendingClearTask() {
        clearTaskGeneration++
        pendingClearRunnable?.let { handler.removeCallbacks(it) }
        pendingClearRunnable = null
    }

    /** 只在主线程调用。 */
    private fun armNavigationTimeout() {
        handler.removeCallbacks(navigationTimeout)
        handler.postDelayed(navigationTimeout, NAVIGATION_IDLE_TIMEOUT_MS)
    }

    /** 只在主线程调用。 */
    private fun push() {
        if (title.isBlank()) return
        if (playing) scheduleHeartbeat()
        dim.update(
            DimMediaInfo(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                positionMs = positionMs,
                playing = playing,
                coverPath = null,
                // HiCar 走手机在线音源：类型 6（仪表上显示「在线」）。
                mediaType = DimMediaInfo.MEDIA_TYPE_ONLINE,
            ),
        )
    }

    private companion object {
        const val TAG = "OpenHC-HiCarMedia"

        /** 导航清卡去抖窗口：取 300~500ms 建议区间的中点 400ms。 */
        const val NAV_CLEAR_DEBOUNCE_MS = NavClearDebouncer.DEBOUNCE_DELAY_MS

        /** 导航中手机每秒推一条 517；这么久没收到就认为导航已经结束，撤卡兜底。 */
        const val NAVIGATION_IDLE_TIMEOUT_MS = 15_000L

        /** 正在播放媒体或导航中时，定时重发仪表卡片，补回被车机清掉/顶掉的内容。 */
        const val HEARTBEAT_INTERVAL_MS = 3_000L
    }
}
