package dev.pocketvm.runtime

/**
 * 关键线程名册（借 iDroid v0.11 的调度纪律，思想而非代码）：
 * 分类 → 排名 → 名额上限 → 过期 TID 过滤 → 档位滞回。
 *
 * 为什么不直接用 ADPF（PerformanceHintManager）：ADPF 会话只能登记
 * 本进程线程，QEMU 是 fork 的子进程，vCPU TID 登记会被系统拒绝。
 * 所以这里把纪律落到现有的 taskset+nice 路径上：名册决定绑谁、
 * 绑几个，滞回决定档位多久才能再翻，死 TID 在下发前剔除——
 * iDroid issue #3672 的教训正是「名单含已退出 TID 整批失败」与
 * 「placement 高频抖动」。
 */
enum class PerfThreadClass(val rank: Int) {
    VCPU(0),
    IO(1),
    MAIN(2),
    OTHER(3),
}

data class PerfThread(val tid: Int, val comm: String, val lastActiveMs: Long = 0L) {
    val threadClass: PerfThreadClass get() = classify(comm)

    companion object {
        /** QEMU 线程名（comm 截断 15 字符）：CPU 线程、IOThread、主循环。 */
        fun classify(comm: String): PerfThreadClass {
            val name = comm.trim()
            return when {
                name == "CPU" || name.startsWith("CPU ") || name.startsWith("TCG") ||
                    name.contains("vcpu", ignoreCase = true) -> PerfThreadClass.VCPU
                name.startsWith("IOThread") || name.contains("iothread", ignoreCase = true) ->
                    PerfThreadClass.IO
                name == "qemu-system-aar" || name.startsWith("qemu") -> PerfThreadClass.MAIN
                else -> PerfThreadClass.OTHER
            }
        }
    }
}

object PerfThreadRoster {

    /** 名册上限：绑核/nice 不是越多越好，超额只会互相抢性能核。 */
    const val MAX_ROSTER = 12

    /**
     * 选名册：先剔死 TID（[alive] 判活，生产读 /proc/<tid>），
     * 按类别排名、同类按最近活跃，截到 [max]。OTHER 不入册。
     * 同 TID 重复只留排名靠前的一条。
     */
    fun select(
        threads: List<PerfThread>,
        alive: (Int) -> Boolean,
        max: Int = MAX_ROSTER,
    ): List<PerfThread> {
        require(max > 0) { "名册上限必须为正" }
        return threads
            .filter { it.tid > 0 && it.threadClass != PerfThreadClass.OTHER && alive(it.tid) }
            .groupBy { it.tid }
            .values.map { dup -> dup.minBy { it.threadClass.rank } }
            .sortedWith(
                compareBy<PerfThread> { it.threadClass.rank }
                    .thenByDescending { it.lastActiveMs }
                    .thenBy { it.tid },
            )
            .take(max)
    }
}

/**
 * 档位滞回：温控在阈值附近振荡时，绑核档位不许跟着高频翻转
 *（每次翻转都是一轮 taskset + 迁移）。规则：
 * - 升温到 SEVERE 及以上（[urgent]=true）立即降档，不等冷却；
 * - 其余档位变化距上次生效不足 [cooldownMs] 时压住，等下一次
 *   温控事件再判（不另起定时器，温控事件本身足够密）。
 */
class ModeHysteresis(private val cooldownMs: Long = 30_000L) {

    private var lastAppliedMs: Long = Long.MIN_VALUE

    fun shouldApply(nowMs: Long, urgent: Boolean): Boolean {
        if (urgent || lastAppliedMs == Long.MIN_VALUE) return true
        return nowMs - lastAppliedMs >= cooldownMs
    }

    fun markApplied(nowMs: Long) {
        lastAppliedMs = nowMs
    }

    fun reset() {
        lastAppliedMs = Long.MIN_VALUE
    }
}
