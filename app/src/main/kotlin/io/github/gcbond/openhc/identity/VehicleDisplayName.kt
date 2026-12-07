package io.github.gcbond.openhc.identity

import io.github.gcbond.openhc.core.common.identity.IdentityAssets

/**
 * 手机端车辆显示名的统一规则。
 *
 * 备注用于区分同一型号的多台车；品牌名兼容「设置 → 品牌」原有的名称覆盖；
 * 蓝牙名是系统里可读到的本机名；身份文件兜底，保证任何情况下都能生成合法二维码和设备信息。
 */
internal object VehicleDisplayName {
    /** 与车企定制信息的车型宣传名长度建议保持一致。 */
    const val MAX_LENGTH = 30

    fun normalizeCustom(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH } ?: return null
        return clean(trimmed).takeIf { it.isNotEmpty() }
    }

    fun resolve(custom: String?, brand: String?, bluetooth: String?, identity: String): String {
        val selected = normalizeCustom(custom)
            ?: brand?.trim()?.takeIf { it.isNotEmpty() }
            ?: bluetooth?.trim()?.takeIf { it.isNotEmpty() }
            ?: identity.trim().takeIf { it.isNotEmpty() }
            ?: "OpenHC"
        return protocol(selected)
    }

    /** 名称只用于显示；换行等控制字符会破坏二维码查询串和 JSON 展示，统一替换为空格。 */
    fun protocol(name: String): String = clean(name).take(MAX_LENGTH).ifEmpty { "OpenHC" }

    private fun clean(name: String): String = name.trim()
        .map { if (it.isISOControl()) ' ' else it }
        .joinToString("")
        .trim()

    /** 保存备注前读到的系统蓝牙名；读不到时为 null，不能用本应用即将写入的名字代替。 */
    fun originalBluetoothName(name: String?): String? =
        name?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 清除备注后，如果系统蓝牙名仍是本应用上次设置的名字（说明恢复失败或还没恢复），
     * 自动名称继续使用最早记录的原名；原名未知时返回 null，避免把本应用写的备注当成系统名。
     * 用户之后手动改过系统蓝牙名则尊重系统的新名字。
     */
    fun bluetoothFallback(current: String?, original: String?, applied: String?): String? {
        val currentName = current?.trim()?.takeIf { it.isNotEmpty() }
        val appliedName = applied?.trim()?.takeIf { it.isNotEmpty() }
        val originalName = originalBluetoothName(original)
        if (currentName == null) return if (appliedName != null) originalName else null
        if (appliedName != null && currentName == appliedName) return originalName
        return currentName
    }

    enum class BluetoothClearAction {
        /** 没有本应用写入的名字，或用户已在系统里改名：清除恢复记录。 */
        CLEAR_RECOVERY,

        /** 当前系统名仍是本应用写入的名字，且知道原名：尝试恢复。 */
        RESTORE_ORIGINAL,

        /** 当前系统名可能仍是本应用写入的名字，但原名未知：保留标记，避免把备注当自动名。 */
        KEEP_APPLIED,
    }

    fun originalForSave(current: String?, previousOriginal: String?, previousApplied: String?): String? {
        val currentName = originalBluetoothName(current)
        val appliedName = previousApplied?.trim()?.takeIf { it.isNotEmpty() }
        if (appliedName != null && currentName != null && currentName != appliedName) {
            // 备注期间用户或系统改过蓝牙名：以这个新名字作为之后清除备注的恢复原点。
            return currentName
        }
        // 当前名仍是本应用上次写入的名字时，不能把它当成系统原始名。
        return previousOriginal ?: currentName?.takeUnless { it == appliedName }
    }

    fun clearAction(current: String?, original: String?, applied: String?): BluetoothClearAction {
        val appliedName = applied?.trim()?.takeIf { it.isNotEmpty() }
        if (appliedName == null) return BluetoothClearAction.CLEAR_RECOVERY
        val currentName = current?.trim()?.takeIf { it.isNotEmpty() }
        if (currentName != null && currentName != appliedName) return BluetoothClearAction.CLEAR_RECOVERY
        if (currentName == null || originalBluetoothName(original) == null) return BluetoothClearAction.KEEP_APPLIED
        return BluetoothClearAction.RESTORE_ORIGINAL
    }

    /** 只替换显示名称；车型编号、子型号、密钥和认证服务等身份参数保持不变。 */
    fun applyToIdentity(assets: IdentityAssets, displayName: String): IdentityAssets {
        if (assets.host.deviceName == displayName && assets.host.brand == displayName) return assets
        return IdentityAssets(
            host = assets.host.copy(brand = displayName, deviceName = displayName),
            nearbyKeys = assets.nearbyKeys,
            authService = assets.authService,
            authEnvelopeVersion = assets.authEnvelopeVersion,
        )
    }
}
