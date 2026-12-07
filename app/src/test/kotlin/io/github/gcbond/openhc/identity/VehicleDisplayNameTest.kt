package io.github.gcbond.openhc.identity

import io.github.gcbond.openhc.core.common.identity.DeviceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 手机端车辆名称的优先级、清理和长度限制；不依赖安卓框架。 */
class VehicleDisplayNameTest {

    @Test
    fun customNameWinsOverBrandBluetoothAndIdentity() {
        assertEquals(
            "我的比亚迪",
            VehicleDisplayName.resolve(
                custom = "  我的比亚迪  ",
                brand = "BMW",
                bluetooth = "DiLink",
                identity = "OpenHC",
            ),
        )
    }

    @Test
    fun brandNameWinsWhenCustomNameIsEmpty() {
        assertEquals(
            "BMW",
            VehicleDisplayName.resolve(custom = "   ", brand = "BMW", bluetooth = "DiLink", identity = "OpenHC"),
        )
    }

    @Test
    fun bluetoothNameIsUsedBeforeIdentityDefault() {
        assertEquals(
            "DiLink",
            VehicleDisplayName.resolve(custom = null, brand = null, bluetooth = " DiLink ", identity = "OpenHC"),
        )
    }

    @Test
    fun blankBluetoothAndBrandFallBackToIdentity() {
        assertEquals(
            "OpenHC",
            VehicleDisplayName.resolve(custom = null, brand = " ", bluetooth = "\n", identity = "OpenHC"),
        )
    }

    @Test
    fun invalidCustomNameIsIgnored() {
        assertNull(VehicleDisplayName.normalizeCustom("a".repeat(VehicleDisplayName.MAX_LENGTH + 1)))
        assertNull(VehicleDisplayName.normalizeCustom("   "))
        assertEquals("我的车", VehicleDisplayName.normalizeCustom(" 我的车 "))
    }

    @Test
    fun displayNameIsLimitedToProtocolLength() {
        assertEquals("a".repeat(VehicleDisplayName.MAX_LENGTH), VehicleDisplayName.protocol("a".repeat(80)))
        assertEquals("OpenHC", VehicleDisplayName.protocol("  "))
    }

    @Test
    fun originalBluetoothNameRejectsBlankValues() {
        assertEquals("DiLink", VehicleDisplayName.originalBluetoothName(" DiLink "))
        assertNull(VehicleDisplayName.originalBluetoothName(null))
        assertNull(VehicleDisplayName.originalBluetoothName(" "))
    }

    @Test
    fun appliedNameWithoutOriginalDoesNotBecomeBluetoothFallback() {
        assertNull(VehicleDisplayName.bluetoothFallback("我的车", null, "我的车"))
    }

    @Test
    fun changingDisplayNameDoesNotChangeDeviceIdentity() {
        val assets = IdentityFixtures.assets(brand = "car", deviceName = "OpenHC")
        val before = DeviceId.hex(assets.host, "AA:BB:CC:DD:EE:FF")
        val renamed = VehicleDisplayName.applyToIdentity(assets, "我的比亚迪")
        val after = DeviceId.hex(renamed.host, "AA:BB:CC:DD:EE:FF")
        assertEquals(before, after)
        assertEquals("我的比亚迪", renamed.host.brand)
        assertEquals("我的比亚迪", renamed.host.deviceName)
        assertEquals(assets.nearbyKeys.rootKey.toList(), renamed.nearbyKeys.rootKey.toList())
        assertEquals(assets.authService, renamed.authService)
    }

    @Test
    fun staleAppliedBluetoothNameUsesOriginalAsFallback() {
        assertEquals(
            "DiLink",
            VehicleDisplayName.bluetoothFallback("我的车", "DiLink", "我的车"),
        )
    }

    @Test
    fun manuallyChangedBluetoothNameWinsOverStaleOriginal() {
        assertEquals(
            "新系统名",
            VehicleDisplayName.bluetoothFallback("新系统名", "DiLink", "我的车"),
        )
    }

    @Test
    fun clearActionDistinguishesRestoreKeepAndUserChangedName() {
        assertEquals(
            VehicleDisplayName.BluetoothClearAction.RESTORE_ORIGINAL,
            VehicleDisplayName.clearAction("我的车", "DiLink", "我的车"),
        )
        assertEquals(
            VehicleDisplayName.BluetoothClearAction.KEEP_APPLIED,
            VehicleDisplayName.clearAction("我的车", null, "我的车"),
        )
        assertEquals(
            VehicleDisplayName.BluetoothClearAction.KEEP_APPLIED,
            VehicleDisplayName.clearAction(null, "DiLink", "我的车"),
        )
        assertEquals(
            VehicleDisplayName.BluetoothClearAction.CLEAR_RECOVERY,
            VehicleDisplayName.clearAction("用户后来改的名", "DiLink", "我的车"),
        )
        assertEquals(
            VehicleDisplayName.BluetoothClearAction.CLEAR_RECOVERY,
            VehicleDisplayName.clearAction("DiLink", null, null),
        )
    }

    @Test
    fun originalForSaveDoesNotMistakePreviousAppliedNameForOriginal() {
        assertNull(VehicleDisplayName.originalForSave("我的车", null, "我的车"))
        assertEquals("DiLink", VehicleDisplayName.originalForSave("DiLink", "DiLink", "我的车"))
        assertEquals("新系统名", VehicleDisplayName.originalForSave("新系统名", null, "我的车"))
        assertEquals("新系统名", VehicleDisplayName.originalForSave("新系统名", "DiLink", "我的车"))
        assertEquals("DiLink", VehicleDisplayName.originalForSave(null, "DiLink", "我的车"))
    }

    @Test
    fun unavailableCurrentBluetoothStillUsesSavedOriginal() {
        assertEquals(
            "DiLink",
            VehicleDisplayName.bluetoothFallback(null, "DiLink", "我的车"),
        )
        assertNull(VehicleDisplayName.bluetoothFallback(null, null, "我的车"))
    }
}
