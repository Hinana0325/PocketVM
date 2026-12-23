package dev.pocketvm.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager

/**
 * exit=137（SIGKILL）的归因：从「一句笼统的内存压力」升级成**带证据的分支**。
 *
 * 借 iDroid 的思路（只借思想）：宿主杀进程不留自述，能靠的只有同时刻的旁证——
 * 当时可用内存、是否 lowMemory、温控档位、子进程上限状态与当时的子进程数。
 * 每一条都只影响「疑似原因」，措辞必须承认是推断，不许写成定论。
 *
 * 纯逻辑（[suspect]/[hint]）可单测；[collect] 负责现场取真值，读不到一律 null。
 */
enum class KillSuspect(val label: String) {
    PHANTOM_CHILD_LIMIT("子进程上限"),
    MEMORY_PRESSURE("内存压力"),
    THERMAL_OR_POWER("温控或省电策略"),
    UNKNOWN("证据不足"),
}

data class KillEvidence(
    /** ActivityManager.MemoryInfo.lowMemory；读不到为 null。 */
    val lowMemory: Boolean? = null,
    val availMemMb: Long = 0,
    val totalMemMb: Long = 0,
    /** PowerManager.THERMAL_STATUS_*；读不到为 null。 */
    val thermalStatus: Int? = null,
    val childLimit: ChildProcessLimitState? = null,
    /** 退出时 App 的子进程数（QEMU 已消失，所以这是剩下的同伴数，保守取小）。 */
    val childProcessCount: Int? = null,
    val batteryWhitelisted: Boolean? = null,
)

object ExitEvidence {

    /** `128 + SIGKILL(9)`。 */
    const val SIGKILL_EXIT = 137

    /** 可用内存占比低于这个值就算「内存吃紧」（实验性阈值，未真机标定）。 */
    const val AVAIL_PERCENT_FLOOR = 8L

    /** 温控 SEVERE 及以上（PowerManager.THERMAL_STATUS_SEVERE）。 */
    const val THERMAL_SEVERE = 3

    /** 不是 137 就不在这里下结论，交回 [FailureHints] 的文本规则。 */
    fun suspect(exitCode: Int?, evidence: KillEvidence): KillSuspect? {
        if (exitCode != SIGKILL_EXIT) return null
        val children = evidence.childProcessCount
        if (evidence.childLimit == ChildProcessLimitState.MONITOR_ON &&
            children != null &&
            children in ChildProcessLimit.SURVIVOR_FLOOR..ChildProcessLimit.LIMIT
        ) {
            return KillSuspect.PHANTOM_CHILD_LIMIT
        }
        if (evidence.lowMemory == true || availRatioBelowFloor(evidence)) {
            return KillSuspect.MEMORY_PRESSURE
        }
        val thermal = evidence.thermalStatus
        if (thermal != null && thermal >= THERMAL_SEVERE) return KillSuspect.THERMAL_OR_POWER
        return KillSuspect.UNKNOWN
    }

    /** 中文归因 + 可执行下一步；证据不足时给排查顺序，而不是给一个假答案。 */
    fun hint(exitCode: Int?, evidence: KillEvidence): String? {
        val suspect = suspect(exitCode, evidence) ?: return null
        return when (suspect) {
            KillSuspect.PHANTOM_CHILD_LIMIT -> "疑似被系统的「子进程上限」杀掉：" +
                "Android 12+ 默认限制每个 App 最多 ${ChildProcessLimit.LIMIT} 个子进程，" +
                "退出时还剩 ${evidence.childProcessCount} 个。" +
                "少同时跑几台虚拟机，或在电脑上执行：\n${ChildProcessLimit.ADB_COMMANDS}"

            KillSuspect.MEMORY_PRESSURE -> "疑似被系统的内存回收（LMKD）杀掉：" +
                "当时可用 ${evidence.availMemMb} MB / 共 ${evidence.totalMemMb} MB" +
                (if (evidence.lowMemory == true) "，且系统已进入低内存状态" else "") +
                "。调低虚拟机内存、关掉后台大应用，或先停掉其它虚拟机再启动。"

            KillSuspect.THERMAL_OR_POWER -> "退出时温控已达「严重」（$THERMAL_SEVERE 级及以上），" +
                "热保护与省电策略可能介入——温控本身主要降频，直接杀进程少见，" +
                "所以这是推断。先让手机降温，并确认 PocketVM 的电池策略是「无限制」" +
                (if (evidence.batteryWhitelisted == false) "（当前**不在**白名单）" else "") +
                "；日志里若同时有采样中断，先按 H4 冻结排查。"

            KillSuspect.UNKNOWN -> "被系统以 SIGKILL 结束，但没有可用的旁证（读不到内存/温控/子进程状态）。" +
                "排查顺序：① 电池策略设为「无限制」；② 子进程上限监控是否开着" +
                "（`adb shell settings get global ${ChildProcessLimit.FLAG}`）；" +
                "③ 是否被安全/清理类应用终止。诊断包里的 device.txt 已带上这些事实。"
        }
    }

    /** 现场取真值：读不到的项保持 null，绝不用默认值冒充实测。 */
    fun collect(context: Context, childProcessCount: Int?): KillEvidence {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memory = ActivityManager.MemoryInfo()
        val memoryOk = runCatching { am?.getMemoryInfo(memory) }.isSuccess
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val limitFacts = runCatching { ChildProcessLimit.readFacts(app) }.getOrNull()
        return KillEvidence(
            lowMemory = if (memoryOk) memory.lowMemory else null,
            availMemMb = if (memoryOk) memory.availMem / (1024 * 1024) else 0,
            totalMemMb = if (memoryOk) memory.totalMem / (1024 * 1024) else 0,
            thermalStatus = runCatching { power?.currentThermalStatus }.getOrNull(),
            childLimit = limitFacts?.state,
            childProcessCount = childProcessCount,
            batteryWhitelisted = runCatching { BatteryOptimization.isWhitelisted(app) }.getOrNull(),
        )
    }

    private fun availRatioBelowFloor(evidence: KillEvidence): Boolean {
        if (evidence.totalMemMb <= 0) return false
        return evidence.availMemMb * 100 / evidence.totalMemMb <= AVAIL_PERCENT_FLOOR
    }
}
