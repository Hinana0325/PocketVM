package dev.pocketvm.runtime.avf

import dev.pocketvm.core.model.VmConfig
import java.io.File

/**
 * AVF 客户机的启动规划（纯逻辑，可单测）。
 *
 * 与 QEMU 的 argv 不同，AVF 的「参数」是 VirtualMachineManager 的配置对象：
 * 内核/initrd 路径、内存、CPU 拓扑、串口设备和内核命令行。这里只产出
 * 可序列化的规格，实际反射构造在 [AvfReflect] 与 [AvfLaunchRunner] 里。
 */
data class AvfPlan(
    /** AVF 内部的 VM 名（pocketvm-<id>，只含字母数字和 -_，避免非法字符）。 */
    val vmName: String,
    val kernelPath: String,
    val initrdPath: String?,
    /** 可写 rootfs 盘（raw 镜像）；没有导入时为 null。 */
    val rootDiskPath: String?,
    val memoryBytes: Long,
    val cpuCores: Int,
    val network: Boolean,
    val cmdline: String,
    /** 需要声明一个无头 2D GPU：部分 Pixel 的 virtmgr 会据此选带 net 的 crosvm（而非 crosvm_minimal）。 */
    val headlessGpu: Boolean,
    /** 自定义内核只能走非保护型 VM。 */
    val protectedVm: Boolean = false,
)

sealed interface AvfPlanResult {
    data class Ready(val plan: AvfPlan) : AvfPlanResult
    data class Rejected(val message: String, val hint: String? = null) : AvfPlanResult
}

object AvfPlanner {

    /** 用户额外命令行长度上限，防止误粘贴超长文本。 */
    const val MAX_EXTRA_CMDLINE = 1024

    fun vmNameFor(vmId: String): String {
        val safe = vmId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40).ifEmpty { "vm" }
        return "pocketvm-$safe"
    }

    /** 对 crosvm/AVF 安全的 Linux 内核命令行基底：串口走 hvc0，保留早期输出。 */
    fun baseCmdline(): String =
        "console=hvc0 earlycon keep_bootcon ignore_loglevel mitigations=off arm64.nompam"

    fun buildCmdline(config: VmConfig): String = buildString {
        append(baseCmdline())
        if (config.cpuCores > 1) append(" nr_cpus=${config.cpuCores.coerceAtMost(16)}")
        val extra = config.avfCmdline.trim()
        if (extra.isNotEmpty()) {
            append(' ')
            append(extra.take(MAX_EXTRA_CMDLINE))
        }
    }

    fun plan(
        config: VmConfig,
        kernel: File?,
        initrd: File?,
        rootDisk: File?,
    ): AvfPlanResult {
        if (kernel == null || !kernel.isFile || kernel.length() == 0L) {
            return AvfPlanResult.Rejected(
                "还没有导入 Linux 内核（ARM64 Image 或 vmlinuz）。",
                "在编辑页「AVF 启动资源」点「导入内核」，选择 Linux arm64 发行版的内核文件。",
            )
        }
        val memoryMb = config.memoryMb.coerceAtLeast(256)
        val cores = config.cpuCores.coerceIn(1, 16)
        return AvfPlanResult.Ready(
            AvfPlan(
                vmName = vmNameFor(config.id),
                kernelPath = kernel.absolutePath,
                initrdPath = initrd?.takeIf { it.isFile && it.length() > 0 }?.absolutePath,
                rootDiskPath = rootDisk?.takeIf { it.isFile && it.length() > 0 }?.absolutePath,
                memoryBytes = memoryMb.toLong() * 1024L * 1024L,
                cpuCores = cores,
                network = config.avfNetwork,
                cmdline = buildCmdline(config),
                headlessGpu = config.avfNetwork,
            ),
        )
    }
}