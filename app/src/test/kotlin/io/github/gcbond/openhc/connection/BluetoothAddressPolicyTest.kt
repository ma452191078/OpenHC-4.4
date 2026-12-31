package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.nearby.NearbySession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** 车机蓝牙地址的来源顺序与格式整理。地址都是合成值。 */
class BluetoothAddressPolicyTest {

    private val property = "0A:1B:2C:3D:4E:5F"
    private val manual = "02:12:34:56:78:9A"

    @Test
    fun wirelessPrefersSystemPropertyThenManual() {
        assertEquals(
            BluetoothChoice(property, BluetoothSource.SYSTEM_PROPERTY),
            BluetoothAddressPolicy.chooseForWireless(property, manual),
        )
        assertEquals(BluetoothChoice(manual, BluetoothSource.MANUAL), BluetoothAddressPolicy.chooseForWireless(null, manual))
        assertEquals(
            BluetoothChoice(manual, BluetoothSource.MANUAL),
            BluetoothAddressPolicy.chooseForWireless("02:00:00:00:00:00", manual),
            "系统属性是占位值时退到手填的",
        )
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.chooseForWireless(null, ""))
    }

    @Test
    fun wirelessSkipsFabricatedSystemAddressWhenManualLooksReal() {
        // 系统属性是本地管理地址（编出来的），手填的是出厂地址：无线用手填的。
        assertEquals(
            BluetoothChoice("A8:1B:2C:3D:4E:5F", BluetoothSource.MANUAL),
            BluetoothAddressPolicy.chooseForWireless("22:12:34:56:78:9A", "A8:1B:2C:3D:4E:5F"),
        )
        // 系统读到真实地址时仍以系统为准。
        assertEquals(
            BluetoothChoice("A8:1B:2C:3D:4E:5F", BluetoothSource.SYSTEM_PROPERTY),
            BluetoothAddressPolicy.chooseForWireless("A8:1B:2C:3D:4E:5F", "38:12:34:56:78:9A"),
        )
    }

    @Test
    fun preferRealPicksFirstNonLocallyAdministeredAddress() {
        assertEquals(
            "A4:1B:2C:3D:4E:5F",
            BluetoothAddressPolicy.preferReal(listOf("22:12:34:56:78:9A", "22:1B:2C:3D:4E:5F", "A4:1B:2C:3D:4E:5F")),
        )
        assertEquals(
            "A4:1B:2C:3D:4E:5F",
            BluetoothAddressPolicy.preferReal(listOf("A4:1B:2C:3D:4E:5F", "38:12:34:56:78:9A")),
        )
        assertEquals(
            "22:12:34:56:78:9A",
            BluetoothAddressPolicy.preferReal(listOf(null, "22:12:34:56:78:9A", "invalid")),
            "都是本地管理地址时取第一个合法地址",
        )
        assertNull(BluetoothAddressPolicy.preferReal(listOf(null, "", "02:00:00:00:00:00", "garbage")))
    }

    @Test
    fun locallyAdministeredBitIsDetected() {
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("02:12:34:56:78:9A"))
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("06:11:22:33:44:55"))
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("0A:1B:2C:3D:4E:5F"), "0x0A 的本地管理位为 1")
        assertEquals(false, BluetoothAddressPolicy.isLocallyAdministered("00:1B:2C:3D:4E:5F"))
        assertEquals(false, BluetoothAddressPolicy.isLocallyAdministered("A8:1B:2C:3D:4E:5F"))
    }

    @Test
    fun manualWins() {
        assertEquals(BluetoothChoice(manual, BluetoothSource.MANUAL), BluetoothAddressPolicy.choose(property, manual))
    }

    @Test
    fun systemPropertyIsUsedWhenManualIsMissingOrUnusable() {
        val expected = BluetoothChoice(property, BluetoothSource.SYSTEM_PROPERTY)
        for (bad in listOf(null, "", "   ", "garbage", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")) {
            assertEquals(expected, BluetoothAddressPolicy.choose(property, bad), "手填值：$bad")
        }
    }

    @Test
    fun manualIsUsedWhenThePropertyIsMissingOrUnusable() {
        val expected = BluetoothChoice(manual, BluetoothSource.MANUAL)
        for (bad in listOf(null, "", "   ", "garbage", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")) {
            assertEquals(expected, BluetoothAddressPolicy.choose(bad, manual), "属性值：$bad")
        }
    }

    @Test
    fun unavailableWhenNeitherIsUsable() {
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.choose(null, null))
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.choose("", "12:34"))
    }

    @Test
    fun normalizesCommonSpellings() {
        assertEquals(property, BluetoothAddressPolicy.normalize("0a:1b:2c:3d:4e:5f"))
        assertEquals(property, BluetoothAddressPolicy.normalize("0A-1B-2C-3D-4E-5F"))
        assertEquals(property, BluetoothAddressPolicy.normalize("0a1b2c3d4e5f"))
        assertEquals(property, BluetoothAddressPolicy.normalize("  0A:1B:2C:3D:4E:5F\n"))
    }

    @Test
    fun rejectsMalformedAndPlaceholderAddresses() {
        for (bad in listOf(
            "0A:1B:2C:3D:4E", "0A:1B:2C:3D:4E:5G", "0A:1B-2C:3D:4E:5F", "0A1B2C3D4E5", "0A:1B:2C:3D:4E:5F:60",
            "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "02:00:00:00:00:00",
        )) {
            assertNull(BluetoothAddressPolicy.normalize(bad), bad)
        }
    }

    @Test
    fun unavailableAddressDerivesTheSameDeviceIdAsThePlaceholder() {
        // 取不到地址时传 null：设备 ID 按退化规则算，与显式写 02:00:00:00:00:00 相同；换了地址就是另一台车。
        val host = HostIdentity("000000", "00", "合成品牌", "合成车机")
        assertEquals(NearbySession.deviceId(host, "02:00:00:00:00:00"), NearbySession.deviceId(host, null))
        assertNotEquals(NearbySession.deviceId(host, null), NearbySession.deviceId(host, property))
    }
}
