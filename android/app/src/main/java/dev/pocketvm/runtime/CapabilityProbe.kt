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
     * 电池白名单（H4 系统冻结）：只作警告项，不硬拦——不在白名单也能启动，
     * 但 MIUI/HyperOS 的 cgroup freezer 会在几十秒后把 App 与 QEMU 一起冻住，
     * 表现为「画面突然不动、几十秒后自己恢复」。状态必须现场读，不能靠用户自述。
     */
    fun batteryItem(whitelisted: Boolean?): ProbeItem = when (whitelisted) {
        true -> ProbeItem(
            "battery", "电池白名单", ProbeSeverity.WARNING, ProbeStatus.PASS,
            "已设为「无限制」，不会被系统冻结",
        )
        false -> ProbeItem(
            "battery", "电池白名单", ProbeSeverity.WARNING, ProbeStatus.FAIL,
            "未设为「电池无限制」，长时间运行可能被系统冻结（日志会突然缺采样、随后自愈）",
            "诊断页「去设置电池无限制」按钮，或系统设置里把 PocketVM 的电池策略设为「无限制」",
        )
        null -> ProbeItem(
            "battery", "电池白名单", ProbeSeverity.WARNING, ProbeStatus.UNKNOWN,
            "读不到电池优化状态",
        )
    }

    /**
     * 内核页大小：只做告知（警告级、永不拦启动）。16 KB 页设备要求所有打包 .so 的
     * PT_LOAD 按 0x4000 对齐——这件事由构建门禁 `verifyElfPageAlign` /
     * `verifyPackagedElfPageAlign` 拦截，运行时在这里把设备页大小摆出来，方便对照诊断包。
     */
    fun pageSizeItem(pageSizeKb: Long): ProbeItem {
        val label = "页大小"
        return when (pageSizeKb) {
            4L -> ProbeItem(
                "pageSize", label, ProbeSeverity.WARNING, ProbeStatus.PASS,
                "4 KB 页设备；对按 16 KB 对齐的原生库向后兼容",
            )
            16L -> ProbeItem(
                "pageSize", label, ProbeSeverity.WARNING, ProbeStatus.PASS,
                "16 KB 页设备；内置原生库已按 16 KB 对齐（打包门禁校验）",
            )
            in 1L..15L -> ProbeItem(
                "pageSize", label, ProbeSeverity.WARNING, ProbeStatus.PASS,
                "${pageSizeKb} KB 页设备",
            )
            else -> ProbeItem(
                "pageSize", label, ProbeSeverity.WARNING, ProbeStatus.UNKNOWN,
                "${pageSizeKb} KB 页设备，超出 4/16 KB 验证范围（可能无法加载 16 KB 对齐的原生库）",
            )
        }
    }

    /**
     * 把环境探测（执行层是否真能跑）与各 VM 的内存申请拼成一份报告：
     * 执行层是必填（真测失败才拦），内存逐 VM 是警告（不硬拦、提示降级）。
     * [pageSizeKb] 传 null 表示尚未检测到（不显示该项），与「读不到页大小」区分。
     */
    fun environmentReport(
        deviceMemoryMb: Long,
        executorReady: Boolean?,
        executorDetail: String,
        vms: List<Pair<String, Int>> = emptyList(),
        avf: dev.pocketvm.runtime.avf.AvfCapabilities.Readiness? = null,
        batteryWhitelisted: Boolean? = null,
        pageSizeKb: Long? = null,
    ): ProbeReport {
        val items = mutableListOf<ProbeItem>()
        items += executorItem(executorReady, executorDetail)
        if (pageSizeKb != null) items += pageSizeItem(pageSizeKb)
        if (avf != null) items += avfItem(avf)
        // 调用方没提供这项事实（纯逻辑测试、或拿不到 PowerManager）时不上屏，
        // 与「已检查但未知」区分开；需要显式「未知」时直接调 [batteryItem]。
        if (batteryWhitelisted != null) items += batteryItem(batteryWhitelisted)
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
