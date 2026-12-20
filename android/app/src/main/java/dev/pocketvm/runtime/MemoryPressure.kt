package dev.pocketvm.runtime

/**
 * 内存压力分级处置（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * 绝对下限不用百分比（8 GB 设备上百分比先失效）；VM 级三档处置，
 * 不能杀 guest 内进程：档 1 停非必需服务并提示，档 2 暂停后台 VM
 * 保前台，核心（前台 VM）永不处置。交互中（传输/快照）的 VM 豁免，
 * 每 VM 冷却防抖，只处置超出触发量的部分。
 *
 * 阈值是保守默认值，未真机标定 TCG 曲线——标注实验性，数字不抄上游。
 */
enum class PressureLevel { NORMAL, ELEVATED, SEVERE, CRITICAL }

data class PressureVm(
    val vmId: String,
    val memoryMb: Int,
    val foreground: Boolean,
    /** 交互中（文件传输/快照/安装进行中）豁免处置。 */
    val interacting: Boolean = false,
    val lastActionEpochMs: Long = 0L,
)

enum class PressureAction { NONE, STOP_NONESSENTIAL, PAUSE_BACKGROUND }

data class PressureDecision(val vmId: String, val action: PressureAction, val reason: String)

object MemoryPressure {

    /** 宿主保留绝对下限（MB）：可用内存低于此进入分级处置。实验性默认值。 */
    const val FLOOR_ELEVATED_MB = 1536L
    const val FLOOR_SEVERE_MB = 1024L
    const val FLOOR_CRITICAL_MB = 640L

    /** 每 VM 处置冷却，避免采样抖动反复暂停/恢复。 */
    const val COOLDOWN_MS = 20_000L

    fun level(availableMb: Long): PressureLevel = when {
        availableMb < 0 -> PressureLevel.NORMAL // 采样不完整不跳变
        availableMb < FLOOR_CRITICAL_MB -> PressureLevel.CRITICAL
        availableMb < FLOOR_SEVERE_MB -> PressureLevel.SEVERE
        availableMb < FLOOR_ELEVATED_MB -> PressureLevel.ELEVATED
        else -> PressureLevel.NORMAL
    }

    /**
     * 按等级给出处置清单。只处置超出量：从最大的后台 VM 开始暂停，
     * 累计释放达到缺口即停，不多杀。冷却内与交互中的跳过。
     */
    fun decide(
        availableMb: Long,
        vms: List<PressureVm>,
        nowEpochMs: Long,
    ): List<PressureDecision> {
        val level = level(availableMb)
        if (level == PressureLevel.NORMAL) return emptyList()
        val decisions = mutableListOf<PressureDecision>()
        if (level == PressureLevel.ELEVATED) {
            decisions += PressureDecision(
                "", PressureAction.STOP_NONESSENTIAL,
                "可用内存 ${availableMb} MB，低于 ${FLOOR_ELEVATED_MB} MB 下限：先停非必需服务",
            )
            return decisions
        }
        val floor = if (level == PressureLevel.CRITICAL) FLOOR_CRITICAL_MB else FLOOR_SEVERE_MB
        var deficit = floor - availableMb
        val candidates = vms
            .filter { !it.foreground && !it.interacting }
            .filter { nowEpochMs - it.lastActionEpochMs >= COOLDOWN_MS }
            .sortedByDescending { it.memoryMb }
        for (vm in candidates) {
            if (deficit <= 0) break
            decisions += PressureDecision(
                vm.vmId, PressureAction.PAUSE_BACKGROUND,
                "可用内存 ${availableMb} MB，暂停后台虚拟机保前台（实验性阈值，未真机标定）",
            )
            deficit -= vm.memoryMb
        }
        return decisions
    }
}
