package dev.pocketvm.diagnostics

/**
 * 诊断做成用户产品（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * 启动失败上屏最后一因、里程碑时间线、进程死亡四分类、诊断包先预览
 * 后分享。纯逻辑，可单测；UI 只负责渲染这里产出的中文文案。
 */

/** 进程死亡四分类：谁让它死的，要有名有姓。 */
enum class DeathCause(val label: String) {
    USER_STOP("用户主动停止"),
    SUPERVISOR_KILL("监督逻辑终止"),
    GUEST_SHUTDOWN("客户机内关机"),
    HOST_KILL("宿主系统杀进程"),
    UNKNOWN("原因不明"),
}

object DeathClassifier {

    /**
     * @param userRequestedStop 用户点了停止
     * @param supervisorKilled 监督逻辑（看门狗/超时）发的终止
     * @param guestPowerdownSeen QMP 收到过 SHUTDOWN 事件或 ACPI 应答
     * @param exitCode 进程退出码；信号杀通常为 128+信号或负值
     */
    fun classify(
        userRequestedStop: Boolean,
        supervisorKilled: Boolean,
        guestPowerdownSeen: Boolean,
        exitCode: Int?,
    ): DeathCause = when {
        userRequestedStop -> DeathCause.USER_STOP
        supervisorKilled -> DeathCause.SUPERVISOR_KILL
        guestPowerdownSeen && (exitCode == null || exitCode == 0) -> DeathCause.GUEST_SHUTDOWN
        exitCode != null && (exitCode >= 128 || exitCode < 0) -> DeathCause.HOST_KILL
        else -> DeathCause.UNKNOWN
    }
}

/** 里程碑时间线：启动走到哪一步、每步多久。 */
data class Milestone(val label: String, val atEpochMs: Long)

class MilestoneTimeline(private val startedAtEpochMs: Long) {

    private val milestones = mutableListOf<Milestone>()

    @Synchronized
    fun mark(label: String, atEpochMs: Long) {
        if (milestones.lastOrNull()?.label == label) return
        milestones += Milestone(label, atEpochMs)
    }

    @Synchronized
    fun snapshot(): List<Milestone> = milestones.toList()

    /** 中文时间线文案，如「QEMU 拉起 +1.2s → 固件输出 +3.0s」。 */
    @Synchronized
    fun render(): String {
        if (milestones.isEmpty()) return "尚无里程碑"
        return milestones.joinToString(" → ") { m ->
            val seconds = (m.atEpochMs - startedAtEpochMs).coerceAtLeast(0) / 1000.0
            "${m.label} +${"%.1f".format(seconds)}s"
        }
    }

    /** 失败上屏的最后一因：卡在哪一步 + 原因。 */
    @Synchronized
    fun failureSummary(reason: String): String {
        val last = milestones.lastOrNull()
        return if (last == null) {
            "启动失败：$reason（尚未到达第一个里程碑）"
        } else {
            "启动失败：卡在「${last.label}」之后。$reason"
        }
    }
}

/** 诊断包分享前预览：明示包含范围，用户确认后才分享。 */
data class DiagnosticsPreview(
    val entries: List<String>,
    val totalBytes: Long,
) {
    fun render(): String = buildString {
        appendLine("诊断包包含 ${entries.size} 个文件，共 ${totalBytes / 1024} KB：")
        entries.forEach { appendLine("- $it") }
        append("不包含虚拟机磁盘、TPM 状态与任何密钥。确认后再分享。")
    }

    companion object {
        /** 从候选清单过滤出允许进诊断包的条目（磁盘/密钥类一律排除）。 */
        fun of(candidates: List<Pair<String, Long>>): DiagnosticsPreview {
            val banned = listOf(".qcow2", ".img", "tpm", "key", "token", "password", "vars.fd")
            val kept = candidates.filter { (name, _) ->
                banned.none { name.lowercase().contains(it) }
            }
            return DiagnosticsPreview(kept.map { it.first }, kept.sumOf { it.second })
        }
    }
}
