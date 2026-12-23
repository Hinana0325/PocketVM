package dev.pocketvm.runtime.avf

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 真机只读探测：AVF feature、VirtualMachineManager 是否可用、两个开发态
 * 权限、以及设备能力位（是否支持非保护型 VM）。不启动任何虚拟机。
 */
object AvfProbe {

    fun check(context: Context): AvfCapabilities.Readiness {
        val app = context.applicationContext
        val pkg = app.packageName
        val feature = runCatching {
            app.packageManager.hasSystemFeature(AvfCapabilities.FEATURE)
        }.getOrDefault(false)
        val managerPresent = AvfReflect.managerClassPresent()
        val manager = if (managerPresent) AvfReflect.manager(app) else null
        val canManage = granted(app, AvfCapabilities.PERM_MANAGE)
        val canCustom = granted(app, AvfCapabilities.PERM_CUSTOM)
        val capabilities = if (manager != null) {
            AvfReflect.capabilities(manager)
        } else {
            0
        }
        return AvfCapabilities.Readiness(
            sdkInt = Build.VERSION.SDK_INT,
            feature = feature,
            managerPresent = managerPresent,
            managerAvailable = manager != null,
            canManage = canManage,
            canCustom = canCustom,
            capabilities = capabilities,
            packageName = pkg,
        )
    }

    private fun granted(context: Context, permission: String): Boolean = runCatching {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}