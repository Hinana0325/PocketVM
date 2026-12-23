package dev.pocketvm.runtime.avf

/**
 * AVF（Android Virtualization Framework）能力判定，纯逻辑可单测。
 *
 * 自定义 Linux 内核只能以**非保护型虚拟机**启动（保护型 pVM 的 payload 必须
 * 由 pvmfw 验证签名）；本 App 以普通第三方 APK 身份走 AVF 还需要两个开发态
 * 权限，通过 adb pm grant 或 Shizuku 一次性授予（卸载重装后需重授）。
 */
object AvfCapabilities {

    const val FEATURE = "android.software.virtualization_framework"
    const val PERM_MANAGE = "android.permission.MANAGE_VIRTUAL_MACHINE"
    const val PERM_CUSTOM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"

    /** VirtualMachineManager.getCapabilities() 的位定义（AOSP VirtualMachineManager）。 */
    const val CAPABILITY_PROTECTED_VM = 1
    const val CAPABILITY_NON_PROTECTED_VM = 2

    data class Blocker(val message: String, val hint: String)

    data class Readiness(
        val sdkInt: Int = 0,
        val feature: Boolean = false,
        val managerPresent: Boolean = false,
        val managerAvailable: Boolean = false,
        val canManage: Boolean = false,
        val canCustom: Boolean = false,
        val capabilities: Int = 0,
        val packageName: String = "dev.pocketvm",
    ) {
        /** 不能启动 AVF 客户机的原因；null 表示可以进入配置构建。 */
        val blocker: Blocker? get() = blockerFor(this)

        /** 是否支持非保护型 VM：能力位读不到（0）时按未知处理，允许尝试。 */
        val nonProtectedSupported: Boolean
            get() = capabilities == 0 ||
                (capabilities and CAPABILITY_NON_PROTECTED_VM) != 0

        val ready: Boolean get() = blocker == null

        val summary: String
            get() = blocker?.let { "不可用：${it.message}" }
                ?: "可用（${AvfCapabilities.decode(capabilities)}）"
    }

    fun decode(capabilities: Int): String {
        if (capabilities == 0) return "能力未知"
        val parts = mutableListOf<String>()
        if (capabilities and CAPABILITY_PROTECTED_VM != 0) parts += "保护型"
        if (capabilities and CAPABILITY_NON_PROTECTED_VM != 0) parts += "非保护型"
        return if (parts.isEmpty()) "0x${capabilities.toString(16)}" else parts.joinToString("+")
    }

    fun grantHint(packageName: String): String =
        "在电脑上执行：adb shell pm grant $packageName $PERM_MANAGE\n" +
            "adb shell pm grant $packageName $PERM_CUSTOM\n" +
            "（没有电脑可用 Shizuku 的 rish 执行同样两条命令；卸载重装后需重新授权）"

    fun blockerFor(r: Readiness): Blocker? {
        if (r.sdkInt in 1..33) {
            return Blocker(
                "AVF 自定义客户机需要 Android 14 及以上（当前 API ${r.sdkInt}）",
                "升级系统，或改用 QEMU（UEFI）平台。",
            )
        }
        if (!r.feature) {
            return Blocker(
                "这台设备没有声明 AVF（$FEATURE），通常意味着没有启用 pKVM",
                "AVF 仅在有 pKVM 的设备上可用（多数 Pixel 6 及之后机型、部分 Android 15+ 新芯片设备）；这台设备请用 QEMU 平台。",
            )
        }
        if (!r.managerPresent || !r.managerAvailable) {
            return Blocker(
                "系统里没有可用的 VirtualMachineManager（AVF 服务被厂商裁剪或系统版本过旧）",
                "确认系统已启用 AVF；若设备确实支持 AVF 仍报此项，请提交诊断包。",
            )
        }
        if (!r.canManage || !r.canCustom) {
            return Blocker(
                "缺少 AVF 开发态权限（MANAGE_VIRTUAL_MACHINE / USE_CUSTOM_VIRTUAL_MACHINE）",
                grantHint(r.packageName),
            )
        }
        if (!r.nonProtectedSupported) {
            return Blocker(
                "设备只支持受保护虚拟机（protected VM），自定义 Linux 内核无法启动",
                "受保护虚拟机要求 pvmfw 验签的 payload；请改用 QEMU（UEFI）平台。",
            )
        }
        return null
    }
}