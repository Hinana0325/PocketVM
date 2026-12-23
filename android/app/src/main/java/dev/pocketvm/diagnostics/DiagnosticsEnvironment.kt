package dev.pocketvm.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import dev.pocketvm.runtime.AppExitRecord
import dev.pocketvm.runtime.BatteryOptimization
import dev.pocketvm.runtime.ChildProcessLimit
import dev.pocketvm.runtime.CpuTopology
import dev.pocketvm.runtime.DeviceInfo
import dev.pocketvm.runtime.MemoryPressure
import dev.pocketvm.runtime.NetworkFacts
import dev.pocketvm.runtime.NetworkInfo
import dev.pocketvm.runtime.ThermalPolicy
import dev.pocketvm.storage.VmStorageLayout
import java.util.Date

/**
 * 诊断包里的环境快照（借 iDroid v0.12 的思想：诊断包要能让第三方对齐
 * 「当时那台机器」的物理与系统状态，而不是只有 App 自己的日志）。
 *
 * 以前 device.txt 只有机型/内存/页大小，读包的人要复现问题还得反推：
 * 当时温控档位、有没有被电池优化冻住（H4）、vCPU 绑在哪几颗核上、
 * 执行层是不是同一版。这些恰好是「同样的参数在另一台机器上不崩」的原因。
 *
 * 事实采集（[collect]）走系统服务，渲染（[EnvironmentFacts.render]）是纯函数，
 * 可用假数据单测；键值格式沿用 device.txt 的 `key=value`，外部工具照旧能 grep。
 */
data class EnvironmentFacts(
    val generatedAt: String = "",
    val appPackage: String = "",
    val appVersion: String = "unknown",
    val appVersionCode: Long = 0,
    val androidRelease: String = "",
    val sdkInt: Int = 0,
    val manufacturer: String = "",
    val model: String = "",
    val device: String = "",
    val product: String = "",
    val fingerprint: String = "",
    val soc: String = "",
    val abi: String = "",
    val supportedAbis: String = "",
    val pageSizeKb: Long = 0,
    val nativeLibraryDir: String = "",
    val totalMemMb: Long = 0,
    val availMemMb: Long = 0,
    val lowMemory: Boolean = false,
    /** 内存压力分级（绝对下限三档，不用百分比）；含该档处置口径，仅诊断不自动处置。 */
    val memoryPressure: String = "unknown",
    /** App 自己的 Java 堆上限（Android 17 的 App 内存上限是另一回事，读不到就如实缺省）。 */
    val memoryClassMb: Int = 0,
    val largeMemoryClassMb: Int = 0,
    val cpuCores: Int = 0,
    val bigCores: List<Int> = emptyList(),
    val littleCores: List<Int> = emptyList(),
    /** PowerManager.THERMAL_STATUS_*；读不到为 null。 */
    val thermalStatus: Int? = null,
    /** 是否已在电池优化白名单里（H4 冻结的唯一 App 侧缓解）；读不到为 null。 */
    val batteryWhitelisted: Boolean? = null,
    val storageRoot: String = "",
    val storageFreeMb: Long = 0,
    /** APK 的源码修订号（构建时从 .git 读；读不到写 unknown，方便对齐「哪一次提交编的」）。 */
    val sourceRevision: String = "unknown",
    /** 子进程上限（Android 12+）的真实状态与标志位原值。 */
    val childProcessLimit: String = "unknown",
    /** 默认网络的现场：传输类型、IPv4、默认网关、DNS、私有 DNS、VPN。 */
    val network: NetworkFacts? = null,
    /** 本进程上次异常退出（Android 17 内存上限 / LMK / 崩溃）的系统记录；none/unknown。 */
    val lastAppExit: String = "unknown",
    /** 执行层一行摘要（版本 + 路径），由调用方给，缺省时写明「未采集」。 */
    val executorLine: String? = null,
    /** AVF 能力一行摘要，同上。 */
    val avfLine: String? = null,
) {

    /** 渲染成 device.txt 正文；分组固定、键名稳定，方便外部 diff 两份诊断包。 */
    fun render(): String = buildString {
        appendLine("PocketVM diagnostics · environment")
        appendLine("time=$generatedAt")
        appendLine("# app")
        appendLine("app=$appPackage version=$appVersion (${appVersionCode})")
        appendLine("# device")
        appendLine("model=$manufacturer $model")
        appendLine("device=$device product=$product")
        appendLine("android=$androidRelease sdk=$sdkInt")
        appendLine("fingerprint=$fingerprint")
        appendLine("soc=$soc")
        appendLine("abis=$supportedAbis")
        appendLine("abi=$abi")
        appendLine("pageSizeKb=$pageSizeKb")
        appendLine("nativeLibraryDir=$nativeLibraryDir")
        appendLine("# memory")
        appendLine("totalMemMb=$totalMemMb")
        appendLine("availMemMb=$availMemMb")
        appendLine("lowMemory=$lowMemory")
        appendLine("memoryPressure=$memoryPressure")
        appendLine("javaHeapMb=$memoryClassMb largeJavaHeapMb=$largeMemoryClassMb")
        appendLine("# cpu 拓扑（vCPU 绑核依据：性能核跑 vCPU，温控降档切能效核）")
        appendLine("cpuCores=$cpuCores")
        appendLine("performanceCores=${bigCores.joinToString(",")}")
        appendLine("efficiencyCores=${littleCores.joinToString(",")}")
        appendLine("# thermal 与电池（H4 冻结相关的现场）")
        appendLine("thermalStatus=${thermalStatus?.let { "$it (${ThermalPolicy.label(it)})" } ?: "unknown"}")
        appendLine(
            "batteryWhitelisted=" + when (batteryWhitelisted) {
                true -> "true (已加入电池无限制，不会被冻结)"
                false -> "false (未加入白名单，可能被系统冻结，见 H4)"
                null -> "unknown"
            },
        )
        appendLine("# storage")
        appendLine("storageRoot=$storageRoot")
        appendLine("storageFreeMb=$storageFreeMb")
        appendLine("# 宿主限制与网络（137 归因、更新检查/转发失败的第一手事实）")
        appendLine("sourceRevision=$sourceRevision")
        appendLine("childProcessLimit=$childProcessLimit")
        appendLine("network=" + (network?.let { "${it.transport} ipv4=${it.ipv4 ?: "unknown"} " +
            "gateway=${it.gateway ?: "unknown"}" } ?: "unknown"))
        appendLine("dns=" + (network?.dns?.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "unknown"))
        appendLine("privateDns=" + (network?.privateDns ?: "unknown"))
        appendLine("vpn=" + when (network?.vpn) {
            true -> "true"
            false -> "false"
            null -> "unknown"
        })
        // 采集覆盖范围也要如实写：没采的东西不能让人以为「包里没有就是没问题」。
        appendLine("logcat=未采集（App 无 READ_LOGS 权限；以 AgentFeed 与运行日志为准）")
        // App 自己被杀（Android 17 内存上限 / LMK / 崩溃）只有系统记着，必须随包带走。
        appendLine("lastAppExit=$lastAppExit")
        appendLine("# 执行层 / 平台")
        appendLine("executor=${executorLine ?: "未采集（调用方未提供）"}")
        appendLine("avf=${avfLine ?: "未采集（调用方未提供）"}")
    }
}

object DiagnosticsEnvironment {

    /** 采集真实状态并渲染。任何一项读不到都写成 unknown，绝不猜值。 */
    fun collect(
        context: Context,
        layout: VmStorageLayout,
        executorLine: String? = null,
        avfLine: String? = null,
    ): String = facts(context, layout, executorLine, avfLine).render()

    internal fun facts(
        context: Context,
        layout: VmStorageLayout,
        executorLine: String? = null,
        avfLine: String? = null,
    ): EnvironmentFacts {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(mem) }
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val topology = runCatching { CpuTopology.read() }.getOrNull()
        val pkg = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0)
        }.getOrNull()
        return EnvironmentFacts(
            generatedAt = Date().toString(),
            appPackage = app.packageName,
            appVersion = pkg?.versionName ?: "unknown",
            appVersionCode = pkg?.let { versionCodeOf(it) } ?: 0,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            device = Build.DEVICE,
            product = Build.PRODUCT,
            fingerprint = Build.FINGERPRINT,
            soc = runCatching { DeviceInfo.socLabel() }.getOrDefault("unknown"),
            abi = runCatching { DeviceInfo.abi() }.getOrDefault("unknown"),
            supportedAbis = Build.SUPPORTED_ABIS.joinToString(","),
            pageSizeKb = runCatching { DeviceInfo.pageSizeKb() }.getOrDefault(0L),
            nativeLibraryDir = app.applicationInfo.nativeLibraryDir,
            totalMemMb = mem.totalMem / (1024 * 1024),
            availMemMb = mem.availMem / (1024 * 1024),
            lowMemory = mem.lowMemory,
            // 读不到总内存说明 getMemoryInfo 失败，此时 availMem 是 0，直接算会
            // 得出「400 多 MB 可用」这种假结论，宁可写 unknown。
            memoryPressure = if (mem.totalMem > 0) {
                runCatching { MemoryPressure.advice(mem.availMem / (1024 * 1024)) }
                    .getOrDefault("unknown")
            } else {
                "unknown"
            },
            memoryClassMb = am?.memoryClass ?: 0,
            largeMemoryClassMb = am?.largeMemoryClass ?: 0,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            bigCores = topology?.bigCores ?: emptyList(),
            littleCores = topology?.littleCores ?: emptyList(),
            thermalStatus = runCatching { power?.currentThermalStatus }.getOrNull(),
            batteryWhitelisted = if (power == null) {
                null
            } else {
                runCatching { BatteryOptimization.isWhitelisted(app) }.getOrNull()
            },
            storageRoot = layout.root.absolutePath,
            storageFreeMb = runCatching { layout.freeSpaceBytes() / (1024 * 1024) }
                .getOrDefault(0L),
            sourceRevision = dev.pocketvm.BuildConfig.GIT_SHA,
            childProcessLimit = runCatching {
                ChildProcessLimit.summary(ChildProcessLimit.readFacts(app))
            }.getOrDefault("unknown"),
            network = runCatching { NetworkInfo.snapshot(app) }.getOrNull(),
            lastAppExit = runCatching { AppExitRecord.summaryLine(app) }.getOrDefault("unknown"),
            executorLine = executorLine,
            avfLine = avfLine,
        )
    }

    /** minSdk 30 上直接用 longVersionCode；低版本回退已被 AGP 拦在编译期，无分支。 */
    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        info.longVersionCode
}
