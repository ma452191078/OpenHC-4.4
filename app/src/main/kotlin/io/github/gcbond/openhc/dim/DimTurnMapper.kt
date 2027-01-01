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
        val sourceName: String? = null,
        val nextDistanceMeters: String,
        val rawNaviTurnMode: String = "",
    ) {
        /** 只用无参构造 + 同名 setter，兼容车机系统 classpath 里的同名 Turn。 */
        fun toTurn(): Turn {
            val turn = Turn()
            turn.turnState = turnState
            turn.arrow2 = arrow
            turn.streetName3 = streetName
            turn.distance5 = totalDistanceMeters
            turn.timeEstimated7 = timeSeconds
            turn.nameOfSource8 = sourceName
            turn.distanceToNextGuidance9 = nextDistanceMeters
            return turn
        }
    }

    fun fromJson(json: String): TurnFields? {
        val root = try {
            JsonCodec.parse(json.trimEnd('\u0000').trim(), "517 导航元数据") as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val type = root.str("type")
        if (type.equals("remove", ignoreCase = true)) {
            return endFields()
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
        val turnMode = nav.str("NaviTurnMode")
        return TurnFields(
            turnState = Turn.STATE_ONGOING_GUIDANCE,
            arrow = resolveArrow(turnMode, street),
            streetName = street,
            totalDistanceMeters = (if (toDistance >= 0) toDistance else 0).toString(),
            timeSeconds = (if (remainingMin > 0) remainingMin.toLong() * 60L else 0L).toString(),
            nextDistanceMeters = (if (distance >= 0) distance else 0).toString(),
            rawNaviTurnMode = turnMode,
        )
    }

    /**
     * HiCar 十六进制 `NaviTurnMode` → CS11 仪表盘模板 3 的 `arrow2` 图标资源编号。
     * 与实测可用的高德仪表插件（XSFNaviService）保持一致：默认图标 101、左 102、右 103、左前/靠左 104、
     * 右前/靠右 105、左后 106、右后 107、掉头 108、直行 109、途经点 110、进/出环岛 111/112（二型 117/118）、
     * 服务区 113、收费站 114、终点 115、隧道 116、掉头二 119、顺行 120。无效值用默认图标 101（不隐藏槽位）。
     */
    /** 撤掉仪表盘导航卡片用的结束字段（turnState=3，服务端立即 dropNavigationScreen）。 */
    fun endFields(): TurnFields = TurnFields(Turn.STATE_END, ARROW_DEFAULT, "", "0", "0", null, "0")

    /** 503 导航焦点报文是否为导航结束：`{"navFocus":"HICAR_STOP","navPackageName":"..."}`。 */
    fun isNavigationStopFocus(json: String): Boolean {
        val root = try {
            JsonCodec.parse(json.trimEnd('\u0000').trim(), "503 导航焦点") as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return false
        return root.str("navFocus").equals("HICAR_STOP", ignoreCase = true)
    }

    /**
     * 实际投放用的箭头：先按 `NaviTurnMode` 十六进制码映射（高德实测不支持该字段、固定发 `03E7`，
     * 会自然落到文字推断）；码为空/无效或未收录时，改从导航提示文字（如「向右转」「左前方行驶」
     * 「进入无名道路」）推断；仍判断不出就显示直行箭头。
     * 注意不要回落到 101：车机仪表上 101 显示为格子旗（终点）图标，正常导航中会一直显示成终点。
     */
    fun resolveArrow(turnMode: String, instruction: String): Int =
        arrowFromMode(turnMode) ?: arrowFromInstruction(instruction)

    /** 兼容旧调用/测试：只按转向码映射，无效或未收录给直行箭头（不再是 101 终点旗）。 */
    fun arrowForTurnMode(raw: String): Int = arrowFromMode(raw) ?: ARROW_STRAIGHT

    private fun arrowFromMode(raw: String): Int? {
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        val code = clean.toIntOrNull(16) ?: return null
        return when (code) {
            0x0002 -> 102
            0x0003 -> 103
            0x0004 -> 104
            0x0005 -> 105
            0x0006 -> 106
            0x0007 -> 107
            0x0008 -> 108
            0x0009 -> 109
            0x000A -> 110
            0x000B -> 111
            0x000C -> 112
            0x000D -> 113
            0x000E -> 114
            0x000F -> 115
            0x0010 -> 116
            0x0011 -> 117
            0x0012 -> 118
            0x0013 -> 119
            0x0014, 0x002B -> 120
            0x0015 -> 105
            0x0016 -> 104
            0x0017, 0x0018, 0x0019, 0x001A, 0x001F, 0x0020, 0x0021, 0x0022 -> 104
            0x001B, 0x001C, 0x001D, 0x001E, 0x0023, 0x0024, 0x0025, 0x0026 -> 105
            in 0x002C..0x002F -> 104
            in 0x0030..0x0033 -> 105
            in 0x0034..0x0048 -> when ((code - 0x0034) % 3) {
                0 -> 102
                1 -> 109
                else -> 103
            }
            // 0x0001（默认/自车）和 0x03E7（无效）不映射成 101（仪表上是终点旗），交给提示文字判断。
            else -> null
        }
    }

    /** 转向码无效时从导航提示文字推断箭头（高德 HiCar 实测常只给文字提示、转向码固定 03E7）。 */
    private fun arrowFromInstruction(text: String): Int {
        val s = text.trim()
        if (s.isEmpty()) return ARROW_STRAIGHT
        when {
            s.contains("掉头") -> return 108
            s.contains("左后") -> return 106
            s.contains("右后") -> return 107
            s.contains("左前") || s.contains("靠左") || s.contains("偏左") -> return 104
            s.contains("右前") || s.contains("靠右") || s.contains("偏右") -> return 105
            s.contains("左转") || s.contains("左拐") -> return 102
            s.contains("右转") || s.contains("右拐") -> return 103
            s.contains("环岛") || s.contains("绕行") ->
                return if (s.contains("驶出") || s.contains("出口")) 112 else 111
            s.contains("收费站") -> return 114
            s.contains("服务区") -> return 113
            s.contains("隧道") -> return 116
            s.contains("到达目的地") || s.contains("到达终点") || s.contains("终点") -> return 115
            s.contains("途经") || s.contains("途径") -> return 110
            s.contains("直行") -> return 109
        }
        // 「进入XX路」「沿XX行驶」等继续行驶类提示用直行箭头，不走 101 终点旗。
        return ARROW_STRAIGHT
    }

    private const val ARROW_DEFAULT = 101
    private const val ARROW_STRAIGHT = 109

    private fun JsonObject.str(key: String): String =
        ((this[key] as? JsonPrimitive)?.content ?: "").trim().let { if (it == "null") "" else it }

    private fun JsonObject.intOr(key: String, default: Int): Int = str(key).toIntOrNull() ?: default
}
