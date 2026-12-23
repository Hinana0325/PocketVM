package dev.pocketvm.diagnostics

import dev.pocketvm.core.model.RunManifest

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

/** 诊断包分享前预览：明示包含范围，用户确认后才分享。 */data class DiagnosticsPreview(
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

/**
 * 「最近一次失败」的挑选纪律（借 iDroid v0.12 的思想：上游把旧版本的
 * 关机/重启记录混在「上次失败」里，害人拿着已经修好的结论继续排查）。
 *
 * 三条剔除规则：
 *  1. 干净收尾不算失败——客户机内关机、用户主动停止、正常退出都是成功路径；
 *  2. 不是本 App 版本写的记录不当依据——旧版本的归因口径可能已被修掉，
 *     但也不能悄悄丢掉，计数后如实写明「已忽略 N 条旧版本记录」；
 *  3. 没有失败记录时明确说「本次版本没有失败」，而不是退回一条旧记录充数。
 *
 * 纯逻辑，可单测；诊断包里的 `vm/last-failure.txt` 就是它的输出。
 */
object FailureHistory {

    fun isFailure(manifest: RunManifest): Boolean =
        manifest.outcome == RunManifest.Outcome.EXITED_ERROR ||
            manifest.outcome == RunManifest.Outcome.LAUNCH_FAILED

    /** [currentAppVersion] 为 null 表示读不到版本，此时不做版本剔除。 */
    fun isLegacy(manifest: RunManifest, currentAppVersion: String?): Boolean =
        currentAppVersion != null && manifest.appVersion != currentAppVersion

    /** 最新的「真正的失败」，按开始时间倒序取第一条；没有则 null。 */
    fun latestFailure(
        all: List<RunManifest>,
        currentAppVersion: String?,
    ): RunManifest? = all
        .asSequence()
        .filter { isFailure(it) }
        .filter { !isLegacy(it, currentAppVersion) }
        .maxByOrNull { it.startedAtEpochMs }

    /**
     * `vm/last-failure.txt` 正文：最近一次真失败 + 被忽略的旧记录计数。
     * 读包的人第一眼就能分清「这次版本的问题」和「历史残留」。
     */
    fun render(
        all: List<RunManifest>,
        currentAppVersion: String?,
        generatedAtEpochMs: Long,
    ): String {
        val latest = latestFailure(all, currentAppVersion)
        val legacyFailures = all.count { isFailure(it) && isLegacy(it, currentAppVersion) }
        val cleanEnds = all.count {
            it.outcome == RunManifest.Outcome.EXITED_OK ||
                it.outcome == RunManifest.Outcome.STOPPED_BY_USER
        }
        return buildString {
            appendLine("PocketVM 最近一次失败（自动挑选，已剔旧）")
            appendLine("generatedAt=${java.util.Date(generatedAtEpochMs)}")
            appendLine("appVersion=${currentAppVersion ?: "unknown"}")
            appendLine("runs=${all.size} failures=${all.count { isFailure(it) }} " +
                "cleanEnds=$cleanEnds legacyFailuresIgnored=$legacyFailures")
            if (latest == null) {
                appendLine("result=本次版本没有失败记录")
                if (legacyFailures > 0) {
                    appendLine(
                        "note=另有 $legacyFailures 条旧版本失败记录未采用：口径可能已变，" +
                            "完整历史见 vm/runs/run-*.json",
                    )
                }
            } else {
                appendLine("result=找到失败记录")
                appendLine("run=${latest.runId} vm=${latest.vmName}(${latest.vmId})")
                appendLine("startedAt=${java.util.Date(latest.startedAtEpochMs)}")
                appendLine("appVersionOfRun=${latest.appVersion}")
                appendLine("profile=${latest.profile ?: "-"} attempt=${latest.attempt}")
                appendLine("outcome=${latest.outcome} exitCode=${latest.exitCode ?: "-"}")
                appendLine("failureHint=${latest.failureHint ?: "-"}")
                latest.logExcerpt?.let { appendLine("logExcerpt=$it") }
                if (legacyFailures > 0) {
                    appendLine(
                        "note=另有 $legacyFailures 条旧版本失败记录未采用（见 vm/runs/run-*.json）",
                    )
                }
            }
        }
    }
}

