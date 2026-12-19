package dev.pocketvm.runtime

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject

/** 探测到的事实（原始信息，不做结论）。 */
data class AccelerationFacts(
    val kvmExists: Boolean,
    val kvmReadable: Boolean,
    val kvmWritable: Boolean,
    /** 尝试以读写打开 /dev/kvm 的错误（null 表示能打开）。 */
    val openError: String?,
    /** /proc/cpuinfo 的 Features 里是否有 hypervisor（说明当前本身跑在虚拟机里）。 */
    val runningUnderHypervisor: Boolean,
    val kernelRelease: String,
)

enum class AccelerationVerdict { AVAILABLE, PRESENT_BUT_DENIED, ABSENT }

/**
 * 硬件加速能力探测（docs/roadmap.md §5：先做成只读诊断，接入决定看探测结果）。
 *
 * 只读：不开设备做 ioctl、不改任何系统设置、不尝试提权。未 Root 的普通 App
 * 即使设备节点存在，SELinux 也通常拒绝打开；把「有节点但打不开」和「根本
 * 没有节点」分开记录，接入评估才有依据。
 */
object AccelerationPolicy {

    fun verdict(facts: AccelerationFacts): AccelerationVerdict = when {
        facts.kvmExists && facts.kvmWritable && facts.openError == null -> AccelerationVerdict.AVAILABLE
        facts.kvmExists -> AccelerationVerdict.PRESENT_BUT_DENIED
        else -> AccelerationVerdict.ABSENT
    }

    fun summary(facts: AccelerationFacts): String = when (verdict(facts)) {
        AccelerationVerdict.AVAILABLE ->
            "/dev/kvm 可读写：设备具备 KVM 能力。但 PocketVM 当前执行层按 TCG 构建，接入 KVM 需要重建执行层并做兼容验证，本次不自动切换。"
        AccelerationVerdict.PRESENT_BUT_DENIED ->
            "/dev/kvm 存在但打不开（${facts.openError ?: "权限不足"}）：未 Root 的 App 受 SELinux/权限限制，" +
                "不能直接使用 KVM。继续使用 TCG 软件模拟。"
        AccelerationVerdict.ABSENT ->
            "没有 /dev/kvm：内核未启用 KVM 或设备不支持。继续使用 TCG 软件模拟。"
    }
}

class AccelerationProbe @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val cacheFile = File(context.cacheDir, "acceleration-probe-cache.txt")

    /** 当前设备身份：SoC + 系统指纹 + 内核，任一变负缓存即失效。 */
    fun identity(): ProbeIdentity = ProbeIdentity(
        soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL ?: Build.HARDWARE
        } else {
            Build.HARDWARE
        },
        buildFingerprint = Build.FINGERPRINT ?: "unknown",
        kernelRelease = runCatching { System.getProperty("os.version").orEmpty() }
            .getOrDefault(""),
    )

    /**
     * 带负缓存的探测：身份相符的「明确不可用」结论直接复用，不再开
     * 设备节点；其余情况实测并回写。返回结论与事实（缓存命中时事实
     * 为按结论重构的最小事实，openError 标注来源，不冒充实测）。
     */
    fun probeCached(): Pair<AccelerationVerdict, AccelerationFacts> {
        val id = identity()
        ProbeVerdictCache.read(cacheFile, id)?.let { cached ->
            return cached to AccelerationFacts(
                kvmExists = cached == AccelerationVerdict.PRESENT_BUT_DENIED,
                kvmReadable = false,
                kvmWritable = false,
                openError = if (cached == AccelerationVerdict.PRESENT_BUT_DENIED) {
                    "负缓存结论（身份相符，未重开设备节点）"
                } else {
                    null
                },
                runningUnderHypervisor = false,
                kernelRelease = id.kernelRelease,
            )
        }
        val facts = probe()
        val verdict = AccelerationPolicy.verdict(facts)
        ProbeVerdictCache.write(cacheFile, id, verdict)
        return verdict to facts
    }

    fun probe(): AccelerationFacts {
        val kvm = File("/dev/kvm")
        val exists = kvm.exists()
        var openError: String? = null
        if (exists) {
            openError = runCatching {
                // 只打开并立刻关闭：不读、不 ioctl、不改变设备状态。
                FileInputStream(kvm).use { }
                null
            }.exceptionOrNull()?.let { t -> t.message ?: t.javaClass.simpleName }
        }
        return AccelerationFacts(
            kvmExists = exists,
            kvmReadable = exists && kvm.canRead(),
            kvmWritable = exists && kvm.canWrite(),
            openError = openError,
            runningUnderHypervisor = cpuInfoFeatures()?.contains("hypervisor") == true,
            kernelRelease = runCatching { System.getProperty("os.version").orEmpty() }.getOrDefault(""),
        )
    }

    /** /proc/cpuinfo 的 Features 行；读不到返回 null（不编造）。 */
    private fun cpuInfoFeatures(): String? = runCatching {
        File("/proc/cpuinfo").useLines { lines ->
            lines.firstOrNull { it.startsWith("Features") }?.substringAfter(':')
        }
    }.getOrNull()
}
