package dev.pocketvm.runtime

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import dev.pocketvm.diagnostics.AgentFeed

/**
 * 「上次 PocketVM 自己是怎么没的」——不是 VM 的死因，是 **App 进程**的死因。
 *
 * 为什么必须单独做：QEMU 被杀还有 137 与 [ExitEvidence] 兜着；App 被系统杀掉时
 * 没有任何东西活在进程里写日志，用户看到的就是「闪退」。Android 17 对所有 App
 * 按设备内存设上限（`MemoryLimiter`），而 QEMU 子进程与 App 同 UID、占几个 GB，
 * 正是最容易被它盯上的形状——这条路径在代码里此前**完全没有记录**。
 *
 * 读的是官方 `ActivityManager.getHistoricalProcessExitReasons()`（API 30，
 * 与 minSdk 30 对齐）：系统替我们留了最近若干次退出原因与 RSS。只读、无副作用。
 *
 * 判定纪律（同 [ExitEvidence]）：先看系统给的 description，再按 reasonCode 归类；
 * 正常退出（自退 / 用户结束 / 安装更新）不算异常，不许拿它们吓用户。
 */
enum class AppDeathSignal(val label: String) {
    MEMORY_LIMIT("App 内存上限 / 资源超限"),
    LOW_MEMORY("系统低内存回收（LMK）"),
    CRASH("App 崩溃"),
    ANR("无响应被系统结束"),
    OTHER("其它异常退出"),
}

data class AppExitFact(
    val timestampMs: Long = 0,
    val signal: AppDeathSignal = AppDeathSignal.OTHER,
    val reasonCode: Int = -1,
    val description: String? = null,
    /** 退出时的 RSS（KB，系统给的近似值）；读不到为 0。 */
    val rssKb: Long = 0,
)

object AppExitRecord {

    private const val PREF_FILE = "app_exit_record"
    private const val PREF_LAST_SEEN = "last_seen_exit_ts"

    /** 内存上限是 Android 11+ 的 MemoryLimiter，描述里带这两个词之一（大小写不保证）。 */
    fun looksLikeMemoryLimiter(description: String?): Boolean {
        val text = description.orEmpty()
        return text.contains("memorylimiter", ignoreCase = true) ||
            text.contains("anonswap", ignoreCase = true) ||
            text.contains("anon swap", ignoreCase = true)
    }

    /**
     * 归类；**正常退出返回 null**（自退 / 用户结束 / 包更新），调用方据此跳过。
     */
    fun classify(reason: Int, description: String?): AppDeathSignal? {
        if (looksLikeMemoryLimiter(description)) return AppDeathSignal.MEMORY_LIMIT
        return when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> AppDeathSignal.LOW_MEMORY
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> AppDeathSignal.MEMORY_LIMIT
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            -> AppDeathSignal.CRASH
            ApplicationExitInfo.REASON_ANR -> AppDeathSignal.ANR
            // 以下都是「正常/可预期」的收尾，不算闪退。
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
            -> null
            else -> AppDeathSignal.OTHER
        }
    }

    /** 纯逻辑：从「已经过滤成异常」的列表里挑比基线更新的最新一条。 */
    fun pickNewest(facts: List<AppExitFact>, lastSeenTs: Long): AppExitFact? =
        facts.filter { it.timestampMs > lastSeenTs }.maxByOrNull { it.timestampMs }

    /** 上屏/诊断包用的一句中文；措辞必须承认「系统记录如此」，不替用户下死结论。 */
    fun hint(fact: AppExitFact): String = when (fact.signal) {
        AppDeathSignal.MEMORY_LIMIT -> "上次 PocketVM 是被系统的 App 内存上限结束的" +
            "（系统记录：${fact.description ?: "MemoryLimiter"}，RSS 约 ${fact.rssKb / 1024} MB），" +
            "不是 App 自己崩。虚拟机内存调低到 2 GB 以下、少同时跑几台，或先关掉后台大应用再试。"
        AppDeathSignal.LOW_MEMORY -> "上次 PocketVM 被系统低内存回收（LMK）结束，" +
            "当时 RSS 约 ${fact.rssKb / 1024} MB。调低虚拟机内存、关后台大应用。"
        AppDeathSignal.CRASH -> "上次 PocketVM 是自己崩溃的（系统记录了崩溃退出），" +
            "不是被系统杀。诊断包里的运行日志通常停在崩溃点前。"
        AppDeathSignal.ANR -> "上次 PocketVM 无响应，被系统结束。看诊断包里主线程停在哪。"
        AppDeathSignal.OTHER -> "上次 PocketVM 异常退出（系统原因码 ${fact.reasonCode}" +
            (fact.description?.let { "，$it" } ?: "") + "）。"
    }

    /** 读本进程的历史退出原因，只保留异常项，按时间倒序。读不到返回空表。 */
    fun read(context: Context, limit: Int = 10): List<AppExitFact> {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return emptyList()
        val own = runCatching { app.applicationInfo.processName }.getOrNull() ?: app.packageName
        val raw = runCatching { am.getHistoricalProcessExitReasons(null, 0, limit) }
            .getOrNull()
            ?: return emptyList()
        return raw.mapNotNull { info ->
            if (info.processName != own) return@mapNotNull null
            val signal = classify(info.reason, info.description) ?: return@mapNotNull null
            AppExitFact(
                timestampMs = info.timestamp,
                signal = signal,
                reasonCode = info.reason,
                description = info.description,
                rssKb = runCatching { info.rss }.getOrDefault(0),
            )
        }.sortedByDescending { it.timestampMs }
    }

    fun latestAbnormal(context: Context): AppExitFact? = read(context).firstOrNull()

    /** 诊断包 device.txt 的一行；没有异常记录时写 `none`，读不到写 `unknown`。 */
    fun summaryLine(context: Context): String {
        val latest = read(context).firstOrNull() ?: return "none"
        return "${latest.signal.name} reason=${latest.reasonCode} " +
            "rssMb=${latest.rssKb / 1024} at=${latest.timestampMs}" +
            (latest.description?.let { " desc=$it" } ?: "")
    }

    /**
     * App 启动时调用：把「上次是被谁杀掉的」写进 AgentFeed（基线推进一次，
     * 同一条记录不重复播报）。纯本地事件，不弹窗、不打断启动。
     */
    fun reportToFeed(context: Context) {
        runCatching {
            val app = context.applicationContext
            val latest = read(app).firstOrNull() ?: return@runCatching
            val prefs = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val lastSeen = prefs.getLong(PREF_LAST_SEEN, 0L)
            if (latest.timestampMs <= lastSeen) return@runCatching
            prefs.edit().putLong(PREF_LAST_SEEN, latest.timestampMs).apply()
            AgentFeed.event(
                "app.exit_prev",
                "signal" to latest.signal.name,
                "reason" to latest.reasonCode,
                "rssMb" to latest.rssKb / 1024,
                "desc" to (latest.description ?: "-"),
                "at" to latest.timestampMs,
                "hint" to hint(latest),
            )
        }
    }
}
