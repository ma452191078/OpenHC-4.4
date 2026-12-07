package io.github.gcbond.openhc

import android.content.Context
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.identity.IdentityJson
import io.github.gcbond.openhc.identity.IdentityResolution
import io.github.gcbond.openhc.identity.StoredText
import io.github.gcbond.openhc.identity.VehicleDisplayName
import io.github.gcbond.openhc.settings.BrandPreferences
import io.github.gcbond.openhc.settings.VehicleNamePreferences
import io.github.gcbond.openhc.connection.VehicleBluetoothName
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 读车机的连接参数：安装包里的 `openhc-identity.json`（不进仓库，构建时打进安装包，见 app/build.gradle.kts）。
 * 缺少或不能用（例如有人把文件改坏了）时报出来，见 [IdentityResolution]。
 */
object IdentityLoader {

    sealed interface Result {
        class Loaded(val assets: IdentityAssets) : Result
        object Missing : Result

        /** [reason] 不含密钥内容。 */
        class Invalid(val reason: String) : Result
    }

    fun load(context: Context): Result = applyVehicleName(context, IdentityResolution.resolve(readBundled(context)))

    /**
     * 手机端车辆名按「手动备注 → 品牌名 → 车机蓝牙名 → 身份默认名」解析。
     * 显示名同时覆盖 deviceName、btName 和认证握手的 CAR_BRAND；车型编号、设备 ID 与品牌图标不受影响。
     */
    private fun applyVehicleName(context: Context, result: Result): Result {
        val loaded = result as? Result.Loaded ?: return result
        val appContext = context.applicationContext
        val identityName = loaded.assets.host.deviceName
        val names = VehicleNamePreferences(appContext)
        val bluetoothName = VehicleDisplayName.bluetoothFallback(
            current = VehicleBluetoothName.read(appContext),
            original = names.bluetoothOriginalName,
            applied = names.bluetoothAppliedName,
        )
        val deviceName = VehicleDisplayName.resolve(
            custom = names.customName,
            brand = BrandPreferences(appContext).brand?.deviceName,
            bluetooth = bluetoothName,
            identity = identityName,
        )
        return Result.Loaded(VehicleDisplayName.applyToIdentity(loaded.assets, deviceName))
    }

    private fun readBundled(context: Context): StoredText = try {
        context.assets.open(IdentityAssets.ASSET_FILE_NAME).use { StoredText.Present(IdentityJson.decodeUtf8(IdentityJson.readLimited(it))) }
    } catch (e: FileNotFoundException) {
        StoredText.Absent
    } catch (e: IOException) {
        StoredText.Unreadable(e.message ?: e.javaClass.simpleName)
    }
}
