package io.github.gcbond.openhc.dim

import com.ecarx.dim_interaction.bussiness.bean.Turn
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 把 HiCar 517 导航元数据 JSON 映射成 ECARX 仪表盘 `Turn` 字段。
 *
 * 单位约定（官方字段表 + DiServer TurnBuilder 实测源码核对）：
 * - 517 的 `Distance`、`ToDistance` 单位是米；`RemainingTime` 单位是**分**（0 表示无效值）。
 * - DiServer 的 `distance5`（距终点距离）与 `distanceToNextGuidance9`（距下一动作距离）接收**米数字符串**；
 *   `timeEstimated7` 接收**秒数字符串**，服务端自动格式化单位。
 * - `NaviTurnMode` 是十六进制字符串（如 `"0003"` 右转、`"002E"`），`03E7` 为无效值。
 */
internal object DimTurnMapper {
    data class TurnFields(
        val turnState: Int,
        val arrow: Int,
        val streetName: String,
        val totalDistanceMeters: String,
        val timeSeconds: String,
        val sourceName: String,
        val nextDistanceMeters: String,
    ) {
        fun toTurn(): Turn = Turn(turnState, arrow, streetName, totalDistanceMeters, timeSeconds, sourceName, nextDistanceMeters)
    }

    fun fromJson(json: String): TurnFields? {
        val root = try {
            JsonCodec.parse(json.trimEnd('\u0000').trim(), "517 导航元数据") as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val type = root.str("type")
        if (type.equals("remove", ignoreCase = true)) {
            return TurnFields(Turn.STATE_END, 19, "", "0", "0", "HiCar", "0")
        }
        val nav = root["navData"] as? JsonObject ?: return null
        val roadName = nav.str("RoadName")
        val currentRoad = nav.str("CurrentRoadName")
        val distance = nav.intOr("Distance", -1)
        // create 首帧常只有终点名、转向/距离还是空占位，等第一条有效 update 再上屏。
        if (type.equals("create", ignoreCase = true) && distance < 0 && roadName.isBlank()) return null

        val remainingMin = nav.intOr("RemainingTime", -1)
        val toDistance = nav.intOr("ToDistance", -1)
        val street = roadName.ifBlank { currentRoad }
        return TurnFields(
            turnState = Turn.STATE_ONGOING_GUIDANCE,
            arrow = arrowForTurnMode(nav.str("NaviTurnMode")),
            streetName = street,
            totalDistanceMeters = (if (toDistance >= 0) toDistance else 0).toString(),
            timeSeconds = (if (remainingMin > 0) remainingMin.toLong() * 60L else 0L).toString(),
            sourceName = sourceNameOf(nav.str("AppName")),
            nextDistanceMeters = (if (distance >= 0) distance else 0).toString(),
        )
    }

    /** ECARX Turn 的 arrow2 图标常量：1 直行、2 左掉头、3 右掉头、4/5 急右/左、6 右、7 左、8/9 右/左前、10/11 靠右/左、15 环岛、16 收费、17 终点、19 途经、25 服务区、26 隧道、29 出环岛。 */
    fun arrowForTurnMode(raw: String): Int {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        val code = clean.toIntOrNull(16) ?: return ARROW_HIDE
        return when (code) {
            0x0001, 0x0009, 0x0014, 0x002B -> 1
            0x0002 -> 7
            0x0003 -> 6
            0x0004 -> 9
            0x0005 -> 8
            0x0006 -> 5
            0x0007 -> 4
            0x0008 -> 2
            0x0013 -> 3
            0x000A -> 19
            0x000B, 0x0011 -> 15
            0x000C, 0x0012 -> 29
            0x000D -> 25
            0x000E -> 16
            0x000F -> 17
            0x0010 -> 26
            0x0015 -> 10
            0x0016 -> 11
            0x0017, 0x0018, 0x0019, 0x001A, 0x001F, 0x0020, 0x0021, 0x0022 -> 11
            0x001B, 0x001C, 0x001D, 0x001E, 0x0023, 0x0024, 0x0025, 0x0026 -> 10
            in 0x002C..0x002F -> 11
            in 0x0030..0x0033 -> 10
            in 0x0034..0x0048 -> when ((code - 0x0034) % 3) {
                0 -> 7
                1 -> 1
                else -> 6
            }
            else -> ARROW_HIDE // 含官方无效值 0x03E7
        }
    }

    private const val ARROW_HIDE = -1

    private fun sourceNameOf(appName: String): String {
        val lower = appName.lowercase()
        return when {
            "maps" in lower && ("hmos" in lower || "huawei" in lower) -> "花瓣地图"
            "amap" in lower -> "高德地图"
            "baidu" in lower -> "百度地图"
            appName.isNotBlank() -> appName
            else -> "HiCar"
        }
    }

    private fun JsonObject.str(key: String): String =
        ((this[key] as? JsonPrimitive)?.content ?: "").trim().let { if (it == "null") "" else it }

    private fun JsonObject.intOr(key: String, default: Int): Int = str(key).toIntOrNull() ?: default
}
