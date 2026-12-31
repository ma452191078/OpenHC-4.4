package io.github.gcbond.openhc.dim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
        assertEquals(6, t.arrow) // 0x0003 = 右转 → ECARX TURN_R(6)
        assertEquals("向右转", t.streetName)
        assertEquals("260", t.nextDistanceMeters)
        assertEquals("1223", t.totalDistanceMeters)
        assertEquals("240", t.timeSeconds) // RemainingTime 单位是分，TurnBuilder 需要秒
        assertEquals("高德地图", t.sourceName)
    }

    @Test
    fun handlesOfficialHexStringsStringNumbersAndRemove() {
        val json = """
            {"type":"update","navData":{"CurrentRoadName":"临沭路","RoadName":"苍山路","Distance":"888",
            "NaviTurnMode":"0002","ToDistance":"83800","RemainingTime":"67","AppName":"com.huawei.hmos.maps.app"}}
        """.trimIndent()
        val t = assertNotNull(DimTurnMapper.fromJson(json))
        assertEquals(7, t.arrow) // 左转 → 7
        assertEquals("苍山路", t.streetName)
        assertEquals("888", t.nextDistanceMeters)
        assertEquals("83800", t.totalDistanceMeters)
        assertEquals("4020", t.timeSeconds)
        assertEquals("花瓣地图", t.sourceName)

        // 真机 remove 也带非空 navData 空对象，必须识别 type=remove 并下发 turnState=3 清屏。
        val remove = assertNotNull(DimTurnMapper.fromJson("""{"type":"remove","navData":{"CurrentRoadName":"","RoadName":"","Distance":-1}}"""))
        assertEquals(3, remove.turnState)

        // create 空占位首帧不上屏，避免先闪一条 0 米假卡片。
        assertNull(DimTurnMapper.fromJson("""{"type":"create","navData":{"CurrentRoadName":"","RoadName":"","Distance":-1,"NaviTurnMode":"","DestLocation":"某终点"}}"""))
    }

    @Test
    fun mapsTurnModeHexCodesAndInvalidSentinel() {
        assertEquals(1, DimTurnMapper.arrowForTurnMode("0009")) // 直行
        assertEquals(6, DimTurnMapper.arrowForTurnMode("0003")) // 右转
        assertEquals(7, DimTurnMapper.arrowForTurnMode("0002")) // 左转
        assertEquals(8, DimTurnMapper.arrowForTurnMode("0005")) // 右前方（hex 5）
        assertEquals(9, DimTurnMapper.arrowForTurnMode("0004")) // 左前方
        assertEquals(2, DimTurnMapper.arrowForTurnMode("0008")) // 左掉头
        assertEquals(17, DimTurnMapper.arrowForTurnMode("000F")) // 终点
        assertEquals(15, DimTurnMapper.arrowForTurnMode("000B")) // 环岛
        assertEquals(11, DimTurnMapper.arrowForTurnMode("002E")) // 左斜坡_2
        assertEquals(6, DimTurnMapper.arrowForTurnMode("0036")) // 三岔口右
        assertEquals(-1, DimTurnMapper.arrowForTurnMode("03E7")) // 官方无效值隐藏箭头
        assertEquals(-1, DimTurnMapper.arrowForTurnMode(""))
    }
}
