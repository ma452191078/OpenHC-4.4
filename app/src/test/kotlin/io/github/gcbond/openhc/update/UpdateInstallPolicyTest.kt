package io.github.gcbond.openhc.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 投屏避让安装与「立即安装」前置判断的纯逻辑。 */
class UpdateInstallPolicyTest {

    private val release = ReleaseInfo(
        version = "0.1.5",
        tag = "v0.1.5",
        notes = "",
        apkUrl = "https://example.invalid/openhc-android4.4-0.1.5.apk",
        sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        sizeBytes = 1024L,
    )

    @Test
    fun projectionDefersAutoInstallOnlyWhenActive() {
        assertTrue(UpdateInstallPolicy.shouldDeferInstall(true))
        assertFalse(UpdateInstallPolicy.shouldDeferInstall(false))
    }

    @Test
    fun readyToInstallAllowsInstallNow() {
        val state = UpdateUiState(phase = UpdatePhase.READY_TO_INSTALL, release = release)
        assertTrue(UpdateInstallPolicy.canInstallNow(state))
        assertFalse(UpdateInstallPolicy.isBusy(state.phase))
    }

    @Test
    fun installNowRequiresReleaseAndNotBusy() {
        assertFalse(UpdateInstallPolicy.canInstallNow(UpdateUiState(phase = UpdatePhase.READY_TO_INSTALL)))
        assertFalse(UpdateInstallPolicy.canInstallNow(UpdateUiState(phase = UpdatePhase.DOWNLOADING, release = release)))
        assertFalse(UpdateInstallPolicy.canInstallNow(UpdateUiState(phase = UpdatePhase.VERIFYING, release = release)))
        assertTrue(UpdateInstallPolicy.canInstallNow(UpdateUiState(phase = UpdatePhase.AVAILABLE, release = release)))
        assertTrue(UpdateInstallPolicy.canInstallNow(UpdateUiState(phase = UpdatePhase.FAILED, release = release)))
    }

    @Test
    fun targetAssetNameMatchesReleaseConvention() {
        assertEquals("READY_TO_INSTALL", UpdatePhase.READY_TO_INSTALL.name)
        assertEquals("openhc-android4.4-0.1.5.apk", UpdateVersions.assetName(release.version))
    }
}
