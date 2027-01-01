package io.github.gcbond.openhc.dim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DimTurnMapperTest {

    @Test
    fun mapsRealUpdatePacketWithNumericNaviTurnModeAndMinuteEta() {
        // 取自 12-31 14:37 真机日志的 517 update 正文。
        val json = """
            {"type":"update","navData":{"CurrentRoadName":"","RoadName":"向右转","Distance":260,
            "NaviTurnMode":3,"ToDistance":1223,"RemainingTime":4,"DestLocation":"朝阳糁馆(临沭店)","AppName":"com.amap.hmapp"}}
        """.trimIndent()
        val t = assertNotNull(DimTurnMapper.fromJson(json))
        assertEquals(1, t.turnState)
        assertEquals(103, t.arrow) // 0x0003 = 右转 → 插件 arrow2=103
        assertEquals("向右转", t.streetName)
        assertEquals("260", t.nextDistanceMeters)
        assertEquals("1223", t.totalDistanceMeters)
        assertEquals("240", t.timeSeconds) // RemainingTime 单位是分，TurnBuilder 需要秒
        assertNull(t.sourceName)

        val parcelTurn = t.toTurn()
        assertEquals(1, parcelTurn.turnState)
        assertEquals(103, parcelTurn.arrow2)
        assertEquals("向右转", parcelTurn.streetName3)
        assertEquals("1223", parcelTurn.distance5)
        assertEquals("240", parcelTurn.timeEstimated7)
        assertNull(parcelTurn.nameOfSource8)
        assertEquals("260", parcelTurn.distanceToNextGuidance9)
    }

    @Test
    fun handlesOfficialHexStringsStringNumbersAndRemove() {
        val json = """
            {"type":"update","navData":{"CurrentRoadName":"临沭路","RoadName":"苍山路","Distance":"888",
            "NaviTurnMode":"0002","ToDistance":"83800","RemainingTime":"67","AppName":"com.huawei.hmos.maps.app"}}
        """.trimIndent()
        val t = assertNotNull(DimTurnMapper.fromJson(json))
        assertEquals(102, t.arrow) // 左转 → 102
        assertEquals("苍山路", t.streetName)
        assertEquals("888", t.nextDistanceMeters)
        assertEquals("83800", t.totalDistanceMeters)
        assertEquals("4020", t.timeSeconds)

        // 真机 remove 也带非空 navData 空对象，必须识别 type=remove 并下发 turnState=3 清屏。
        val remove = assertNotNull(DimTurnMapper.fromJson("""{"type":"remove","navData":{"CurrentRoadName":"","RoadName":"","Distance":-1}}"""))
        assertEquals(3, remove.turnState)

        // create 空占位首帧不上屏，避免先闪一条 0 米假卡片。
        assertNull(DimTurnMapper.fromJson("""{"type":"create","navData":{"CurrentRoadName":"","RoadName":"","Distance":-1,"NaviTurnMode":"","DestLocation":"某终点"}}"""))
    }

    @Test
    fun detectsNavigationStopFocusAndProvidesEndFields() {
        // 真机 503 正文：导航结束时手机先发 HICAR_STOP，随后再发 517 remove。
        assertEquals(
            true,
            DimTurnMapper.isNavigationStopFocus("""{"navFocus":"HICAR_STOP","navPackageName":"com.huawei.hmos.maps.app"}"""),
        )
        assertEquals(false, DimTurnMapper.isNavigationStopFocus("""{"navFocus":"HICAR","navPackageName":"com.amap.hmapp"}"""))
        assertEquals(false, DimTurnMapper.isNavigationStopFocus("not json"))

        val end = DimTurnMapper.endFields()
        assertEquals(3, end.turnState)
        assertEquals(101, end.arrow)
        assertEquals("0", end.totalDistanceMeters)
        assertNull(end.sourceName)
    }

    @Test
    fun mapsTurnModeHexCodesToPluginArrowIds() {
        assertEquals(109, DimTurnMapper.arrowForTurnMode("0009")) // 直行
        assertEquals(103, DimTurnMapper.arrowForTurnMode("0003")) // 右转
        assertEquals(102, DimTurnMapper.arrowForTurnMode("0002")) // 左转
        assertEquals(105, DimTurnMapper.arrowForTurnMode("0005")) // 右前方
        assertEquals(104, DimTurnMapper.arrowForTurnMode("0004")) // 左前方
        assertEquals(106, DimTurnMapper.arrowForTurnMode("0006")) // 左后方
        assertEquals(107, DimTurnMapper.arrowForTurnMode("0007")) // 右后方
        assertEquals(108, DimTurnMapper.arrowForTurnMode("0008")) // 左掉头
        assertEquals(110, DimTurnMapper.arrowForTurnMode("000A")) // 途经点
        assertEquals(111, DimTurnMapper.arrowForTurnMode("000B")) // 进环岛
        assertEquals(112, DimTurnMapper.arrowForTurnMode("000C")) // 出环岛
        assertEquals(113, DimTurnMapper.arrowForTurnMode("000D")) // 服务区
        assertEquals(114, DimTurnMapper.arrowForTurnMode("000E")) // 收费站
        assertEquals(115, DimTurnMapper.arrowForTurnMode("000F")) // 终点
        assertEquals(116, DimTurnMapper.arrowForTurnMode("0010")) // 隧道
        assertEquals(109, DimTurnMapper.arrowForTurnMode("03E7")) // 官方无效值 → 直行箭头（101 在仪表上是终点旗）
        assertEquals(109, DimTurnMapper.arrowForTurnMode(""))
        assertEquals(109, DimTurnMapper.arrowForTurnMode("0001")) // 默认/自车图标也不映射成 101 终点旗
    }

    @Test
    fun invalidTurnModeFallsBackToInstructionText() {
        // 高德实测常发 NaviTurnMode=03E7，只能靠 RoadName 文本判断路口箭头。
        assertEquals(103, DimTurnMapper.resolveArrow("03E7", "向右转"))
        assertEquals(102, DimTurnMapper.resolveArrow("03E7", "向左转"))
        assertEquals(104, DimTurnMapper.resolveArrow("03E7", "向左前方行驶"))
        assertEquals(105, DimTurnMapper.resolveArrow("03E7", "靠右行驶"))
        assertEquals(106, DimTurnMapper.resolveArrow("03E7", "左后方"))
        assertEquals(107, DimTurnMapper.resolveArrow("03E7", "右后方"))
        assertEquals(108, DimTurnMapper.resolveArrow("03E7", "前方掉头"))
        assertEquals(111, DimTurnMapper.resolveArrow("03E7", "进入环岛"))
        assertEquals(112, DimTurnMapper.resolveArrow("03E7", "驶出环岛"))
        assertEquals(115, DimTurnMapper.resolveArrow("03E7", "到达目的地"))
        assertEquals(114, DimTurnMapper.resolveArrow("03E7", "到达收费站"))
        assertEquals(116, DimTurnMapper.resolveArrow("03E7", "进入隧道"))
        assertEquals(109, DimTurnMapper.resolveArrow("03E7", "进入无名道路"))
        assertEquals(109, DimTurnMapper.resolveArrow("03E7", ""))
        // 有效转向码优先于文字。
        assertEquals(103, DimTurnMapper.resolveArrow("0003", "进入无名道路"))

        val t = assertNotNull(
            DimTurnMapper.fromJson(
                """{"type":"update","navData":{"RoadName":"进入史丹利路","Distance":625,"NaviTurnMode":"03E7","ToDistance":83800,"RemainingTime":67,"AppName":"com.amap.hmapp"}}""",
            ),
        )
        assertEquals(109, t.arrow)
        assertEquals("03E7", t.rawNaviTurnMode)
        val turn = assertNotNull(
            DimTurnMapper.fromJson(
                """{"type":"update","navData":{"RoadName":"向右转","Distance":260,"NaviTurnMode":"03E7","ToDistance":1223,"RemainingTime":4}}""",
            ),
        )
        assertEquals(103, turn.arrow)
    }
}
