package io.github.gcbond.openhc.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiGuidancePolicyTest {
    @Test
    fun pairingTimeoutMatchesBluetoothPairingDeadlineFailure() {
        assertTrue(UiGuidancePolicy.isPairingTimeout("失败（蓝牙：配对就绪 120 秒内没有手机连上）"))
        assertFalse(UiGuidancePolicy.isPairingTimeout("配对就绪（通道 2）"))
        assertFalse(UiGuidancePolicy.isPairingTimeout(null))
    }

    @Test
    fun wifiJoinTimeoutMatchesJoinAndNetworkSetupFailures() {
        assertTrue(UiGuidancePolicy.isWifiJoinTimeout("失败：手机没在时限内连上车机 WiFi 上的端口"))
        assertTrue(UiGuidancePolicy.isWifiJoinTimeout("手机加入 WiFi失败（手机没在时限内连上）"))
        assertTrue(UiGuidancePolicy.isWifiJoinTimeout("WiFi 组网失败（建网超时）"))
        assertFalse(UiGuidancePolicy.isWifiJoinTimeout("认证超时"))
    }
}
