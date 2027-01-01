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
 * 导航元数据（dataType 517）同样在这里转成仪表盘导航卡片：导航结束以 517 `remove` 和 503
 * `navFocus=HICAR_STOP` 为准，收到任一信号就撤掉卡片；另外长时间收不到 517 更新或连接结束时也会撤卡，
 * 避免仪表盘一直停在最后一次的导航状态。
 */
class HiCarMediaWatcher(private val dim: DimMediaClient) {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var title = ""
    private var artist = ""
    private var album = ""
    private var durationMs = 0L
    private var positionMs = 0L
    @Volatile
    private var playing = false

    /** 仪表盘上当前是否显示着本应用投的导航卡片。 */
    @Volatile
    private var navigationActive = false

    private var heartbeatScheduled = false

    private val navigationTimeout = Runnable {
        endNavigation("超过 ${NAVIGATION_IDLE_TIMEOUT_MS / 1000} 秒没有收到导航更新")
    }

    /** 定时把正在显示的媒体/导航卡片重发一遍，补回车机因模式切换或其它音源抢占丢掉的卡片。 */
    private val heartbeat = Runnable {
        heartbeatScheduled = false
        val nav = navigationActive
        val media = playing && title.isNotBlank()
        if (!nav && !media) return@Runnable
        dim.refreshDisplayed(media = media, navigation = nav)
        scheduleHeartbeat()
    }

    /** 手机回报的元数据能力（514 应答）。 */
    fun onCapability(json: String) {
        val text = json.trimEnd('\u0000')
        val ability = runCatching { JSONObject(text).optJSONObject("ResponseAAData") }.getOrNull() ?: return
        // 新会话能力就绪：上一次连接遗留的导航状态在这里复位。
        handler.removeCallbacks(navigationTimeout)
        navigationActive = false
        stopHeartbeat()
        Log.i(
            TAG,
            "HiCar 元数据能力：媒体=${ability.optBoolean("MEDIA")}，通话=${ability.optBoolean("CALL")}，" +
                "导航=${ability.optBoolean("NAVIGATION")}，原文=${text.take(300)}",
        )
    }

    /** 一条 515 正文：完整曲目信息 `MediaData` 或每秒一次的进度 `ElapsedTime`（单位都是秒）。 */
    fun onMetadata(json: String) {
        val text = json.trimEnd('\u0000')
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        val media = obj.optJSONObject("MediaData")
        if (media != null) {
            media.optString("Name").trim().takeIf { it.isNotEmpty() }?.let { title = it }
            artist = media.optString("Artist").trim()
            album = media.optString("AlbumName").trim()
            media.optInt("TotalTime", 0).coerceAtLeast(0).let { durationMs = it * 1000L }
            media.optInt("ElapsedTime", 0).coerceAtLeast(0).let { positionMs = it * 1000L }
            if (media.has("Status")) {
                // android.media.session.PlaybackState：3 播放、4/5 快进快退、6 缓冲，其余按暂停/停止。
                playing = media.optInt("Status") in 3..5 || media.optInt("Status") == 6
            }
            Log.i(TAG, "HiCar 曲目：$title - $artist（$album），时长 ${durationMs}ms，播放=$playing")
            push()
            return
        }
        val elapsed = obj.optInt("ElapsedTime", -1)
        if (elapsed >= 0) {
            positionMs = elapsed * 1000L
            if (title.isNotBlank()) dim.updateProgress(positionMs)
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
                Log.i(TAG, "HiCar 导航报文无可投放内容（原文=${text.take(300)}）")
                return
            }
            if (fields.turnState == Turn.STATE_END) {
                endNavigation("手机通知导航结束（517 remove）")
                return
            }
            // 高德导航中会偶发 transient 的 503 HICAR_STOP + 517 remove，几十毫秒后继续推 update，
            // 手机仍在持续推导航更新就说明导航没结束，照常重新上屏。
            navigationActive = true
            armNavigationTimeout()
            scheduleHeartbeat()
            Log.i(
                TAG,
                "HiCar 导航投放仪表：箭头=${fields.arrow}｜转向码=${fields.rawNaviTurnMode.ifEmpty { "空" }}｜" +
                    "路名=${fields.streetName}｜" +
                    "下一动作=${fields.nextDistanceMeters}m｜全程=${fields.totalDistanceMeters}m｜" +
                    "剩余=${fields.timeSeconds}s",
            )
            dim.updateNavigation(fields.toTurn())
        } catch (t: Throwable) {
            // 跑在 OpenHC-Wireless 协议线程上，Error 也不能漏出去把进程搞崩。
            Log.w(TAG, "处理 517 导航投屏异常：${t.javaClass.name} ${t.message}")
        }
    }

    /** 一条 503 导航焦点正文：`navFocus=HICAR_STOP` 表示手机端导航已结束，撤掉仪表盘导航卡片。 */
    fun onNavigationFocus(json: String) {
        val text = json.trimEnd('\u0000')
        if (DimTurnMapper.isNavigationStopFocus(text)) {
            Log.i(TAG, "HiCar 导航焦点结束（503 HICAR_STOP，原文=${text.take(200)}）")
            endNavigation("手机导航焦点结束（503 HICAR_STOP）")
        } else {
            Log.i(TAG, "HiCar 导航焦点（原文=${text.take(200)}）")
        }
    }

    /** 连接结束/断开：仪表盘导航卡片不能留在最后一次的状态，清掉并复位。 */
    fun onConnectionEnded() {
        handler.removeCallbacks(navigationTimeout)
        stopHeartbeat()
        if (navigationActive) {
            navigationActive = false
            Log.i(TAG, "连接结束：清除仪表盘导航卡片")
            dim.updateNavigation(DimTurnMapper.endFields().toTurn())
        }
        dim.resetSessionCache()
    }

    private fun armNavigationTimeout() {
        handler.removeCallbacks(navigationTimeout)
        handler.postDelayed(navigationTimeout, NAVIGATION_IDLE_TIMEOUT_MS)
    }

    private fun endNavigation(reason: String) {
        handler.removeCallbacks(navigationTimeout)
        if (!navigationActive) return
        navigationActive = false
        Log.i(TAG, "HiCar 导航结束：清除仪表盘导航卡片（$reason）")
        dim.updateNavigation(DimTurnMapper.endFields().toTurn())
    }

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

        /** 导航中手机每秒推一条 517；这么久没收到就认为导航已经结束，撤卡兜底。 */
        const val NAVIGATION_IDLE_TIMEOUT_MS = 15_000L

        /** 正在播放媒体或导航中时，定时重发仪表卡片，补回被车机清掉/顶掉的内容。 */
        const val HEARTBEAT_INTERVAL_MS = 3_000L
    }
}
