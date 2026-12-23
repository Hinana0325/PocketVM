package dev.pocketvm.runtime

/**
 * 能力探针保真（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * 每项检查输出状态 + 中文原因 + 修复入口，分必填/警告：必填不过拦启动
 * 并说明原因，警告不硬拦、只提示将降级运行。探针必须按启动方式真测
 * （真 exec、真连 socket），不许查文件存在充数——调用方负责真测，
 * 这里只做分级与文案的纯逻辑。
 */
enum class ProbeSeverity { REQUIRED, WARNING }

enum class ProbeStatus { PASS, FAIL, UNKNOWN }

data class ProbeItem(
    val id: String,
    val label: String,
    val severity: ProbeSeverity,
    val status: ProbeStatus,
    val reason: String,
    /** 修复入口文案（如「去设置开电池无限制」），无修复路径时为空。 */
    val fixHint: String = "",
)

data class ProbeReport(val items: List<ProbeItem>) {

    /** 必填项明确失败才拦；UNKNOWN 不当失败（无结论不落永久结论）。 */
    val blocked: Boolean
        get() = items.any { it.severity == ProbeSeverity.REQUIRED && it.status == ProbeStatus.FAIL }

    val warnings: List<ProbeItem>
        get() = items.filter { it.severity == ProbeSeverity.WARNING && it.status == ProbeStatus.FAIL }

    /** 给用户看的一行结论，中文。 */
    fun summary(): String = when {
        blocked -> "无法启动：" + items.first {
            it.severity == ProbeSeverity.REQUIRED && it.status == ProbeStatus.FAIL
        }.let { "${it.label}（${it.reason}）" + if (it.fixHint.isNotEmpty()) "。${it.fixHint}" else "" }
        warnings.isNotEmpty() -> "可以启动，但有 ${warnings.size} 项降级：" +
            warnings.joinToString("；") { "${it.label}（${it.reason}）" }
        else -> "环境检查通过。"
    }
}

object CapabilityProbe {

    /** 内存准入分档：建议不硬拦（阈值保守，真机曲线未测，标注实验性）。 */
    fun memoryItem(deviceMemoryMb: Long, requestedMemoryMb: Int): ProbeItem {
        val label = "内存"
        return when {
            deviceMemoryMb <= 0 -> ProbeItem(
                "memory", label, ProbeSeverity.WARNING, ProbeStatus.UNKNOWN,
                "读不到设备总内存，无法预判", "",
            )
            requestedMemoryMb + SessionBudget.RESERVE_MB <= deviceMemoryMb -> ProbeItem(
                "memory", label, ProbeSeverity.WARNING, ProbeStatus.PASS,
                "设备 ${deviceMemoryMb} MB，申请 ${requestedMemoryMb} MB", "",
            )
            else -> ProbeItem(
                "memory", label, ProbeSeverity.WARNING, ProbeStatus.FAIL,
                "申请 ${requestedMemoryMb} MB 超过设备 ${deviceMemoryMb} MB 的保守预算，" +
                    "可能被系统杀进程（实验性，未真机标定）",
                "调低虚拟机内存或先停掉其它虚拟机",
            )
        }
    }

    /** 执行层真测结果分级：exec 不起来是必填失败，给修复路径。 */
    fun executorItem(execOk: Boolean?, detail: String): ProbeItem = when (execOk) {
        true -> ProbeItem("executor", "执行层", ProbeSeverity.REQUIRED, ProbeStatus.PASS, detail)
        false -> ProbeItem(
            "executor", "执行层", ProbeSeverity.REQUIRED, ProbeStatus.FAIL, detail,
            "重装应用或换一台 arm64 设备；若刚更新系统，先重启手机再试",
        )
        null -> ProbeItem("executor", "执行层", ProbeSeverity.REQUIRED, ProbeStatus.UNKNOWN, detail)
    }

    /**
     * AVF 是可选执行层：只能作为警告项。设备具备 AVF 但缺开发态权限时明确
     * 提示授权命令；设备没有 AVF 特征/仅保护型时只标「未知」不制造噪音。
     */
    fun avfItem(readiness: dev.pocketvm.runtime.avf.AvfCapabilities.Readiness): ProbeItem {
        val label = "AVF 加速"
        val blocker = readiness.blocker
        return when {
            blocker == null -> ProbeItem(
                "avf", label, ProbeSeverity.WARNING, ProbeStatus.PASS,
                "可用（${dev.pocketvm.runtime.avf.AvfCapabilities.decode(readiness.capabilities)}）",
                "",
            )
            readiness.feature && readiness.managerPresent && readiness.managerAvailable &&
                (!readiness.canManage || !readiness.canCustom) -> ProbeItem(
                "avf", label, ProbeSeverity.WARNING, ProbeStatus.FAIL,
                blocker.message, blocker.hint,
            )
            else -> ProbeItem(
                "avf", label, ProbeSeverity.WARNING, ProbeStatus.UNKNOWN,
                blocker.message, "",
            )
        }
    }

    fun report(items: List<ProbeItem>): ProbeReport = ProbeReport(items)

    /**
     * 把环境探测（执行层是否真能跑）与各 VM 的内存申请拼成一份报告：
     * 执行层是必填（真测失败才拦），内存逐 VM 是警告（不硬拦、提示降级）。
     */
    fun environmentReport(
        deviceMemoryMb: Long,
        executorReady: Boolean?,
        executorDetail: String,
        vms: List<Pair<String, Int>> = emptyList(),
        avf: dev.pocketvm.runtime.avf.AvfCapabilities.Readiness? = null,
    ): ProbeReport {
        val items = mutableListOf<ProbeItem>()
        items += executorItem(executorReady, executorDetail)
        if (avf != null) items += avfItem(avf)
        if (vms.isEmpty()) {
            items += memoryItem(deviceMemoryMb, 0)
        } else {
            vms.forEach { (name, memoryMb) ->
                items += memoryItem(deviceMemoryMb, memoryMb).copy(
                    id = "memory:$name",
                    label = "内存 · $name",
                )
            }
        }
        return report(items)
    }
}
