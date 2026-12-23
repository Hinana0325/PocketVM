package dev.pocketvm.runtime

import android.content.Context
import android.provider.Settings
import java.util.concurrent.TimeUnit

/**
 * Android 12+ 的「子进程上限」（phantom process limit）。
 *
 * 借 iDroid 的判定纪律（只借思想，不借代码）：这条限制只拦 App 的**子进程**
 * 数量（默认 32 个），超出部分被 SIGKILL 杀掉，表现和 LMKD 内存回收一模一样——
 * 日志里没有任何 QEMU 自己的错误行，退出码 137。所以它不能靠猜，必须：
 *  1. 读**真实标志位**，而且按 Android `FeatureFlagUtils` 的口径解析
 *     （未设置＝开，只有明确非 "true" 才算关；有些 ROM/教程写 "0"，那是关）；
 *  2. 用 ADB 提升过上限的设备，App 读不到 `device_config`，只能信用户自述，
 *     并把它标成「未复核」；一旦怀疑被杀就作废，不许拿旧结论继续糊。
 *
 * PocketVM 平时只有 1–3 个子进程（每台 VM 一个 QEMU、qemu-img、swtpm），
 * 通常撞不到 32；但它是 137 的**证据之一**，所以只做归因与诊断事实，
 * 不做「能力检查」的硬提示（噪音大于价值）。
 */
enum class ChildProcessLimitState(val label: String) {
    NOT_NEEDED("不需要（Android 11 及以下没有这条限制）"),
    MONITOR_OFF("监控已关闭"),
    ADB_CONFIRMED("ADB 已提升（监控仍开，靠 device_config 放宽；自述，未复核）"),
    MONITOR_ON("监控开启：子进程超过 32 个会被系统杀"),
}

data class ChildProcessLimitFacts(
    val sdkInt: Int,
    val flagValue: String? = null,
    val adbConfirmed: Boolean = false,
) {
    val state: ChildProcessLimitState
        get() = ChildProcessLimit.state(sdkInt, flagValue, adbConfirmed)
}

object ChildProcessLimit {

    /** Android 12 起的默认上限。 */
    const val LIMIT = 32

    /** 判定「像子进程上限」时，幸存子进程数的下限（留出其它 App 共享配额的余量）。 */
    const val SURVIVOR_FLOOR = 16

    const val FLAG = "settings_enable_monitor_phantom_procs"

    /** 用户在设置里确认「我用 ADB 提升过」的本地标记。 */
    const val PREF_ADB_CONFIRMED = "phantom_limit_adb_confirmed"

    /** 在电脑上执行的命令（与 iDroid 的引导口径一致：先锁住 device_config，再放宽并关监控）。 */
    val ADB_COMMANDS: String = """
        adb shell device_config set_sync_disabled_for_tests persistent
        adb shell device_config put activity_manager max_phantom_processes 2147483647
        adb shell settings put global settings_enable_monitor_phantom_procs false
    """.trimIndent()

    /**
     * 按 Android `FeatureFlagUtils` 的口径解析标志位：
     * 未设置 → 默认开；设置为 "true"（任意大小写）→ 开；其它值（含 "0"、"false"）→ 关。
     */
    fun flagOn(value: String?): Boolean {
        val v = value?.trim()
        return v.isNullOrEmpty() || v.equals("true", ignoreCase = true)
    }

    fun state(sdkInt: Int, flagValue: String?, adbConfirmed: Boolean): ChildProcessLimitState = when {
        sdkInt < 31 -> ChildProcessLimitState.NOT_NEEDED
        !flagOn(flagValue) -> ChildProcessLimitState.MONITOR_OFF
        adbConfirmed -> ChildProcessLimitState.ADB_CONFIRMED
        else -> ChildProcessLimitState.MONITOR_ON
    }

    /** 读标志位：先 `Settings.Global`，读不到再问 `getprop` 的开发者选项覆盖值。 */
    fun readFlag(context: Context): String? {
        val fromSettings = runCatching {
            Settings.Global.getString(context.contentResolver, FLAG)
        }.getOrNull()
        if (fromSettings != null) return fromSettings
        return readProperty("persist.sys.fflag.override.$FLAG")
    }

    fun readFacts(context: Context): ChildProcessLimitFacts = ChildProcessLimitFacts(
        sdkInt = android.os.Build.VERSION.SDK_INT,
        flagValue = readFlag(context),
        adbConfirmed = isAdbConfirmed(context),
    )

    fun isAdbConfirmed(context: Context): Boolean = runCatching {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getBoolean(PREF_ADB_CONFIRMED, false)
    }.getOrDefault(false)

    fun setAdbConfirmed(context: Context, confirmed: Boolean) {
        runCatching {
            context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ADB_CONFIRMED, confirmed).apply()
        }
    }

    /** 诊断包与退出日志里的一行事实。 */
    fun summary(facts: ChildProcessLimitFacts): String =
        "sdk=${facts.sdkInt} state=${facts.state.label} flag=${facts.flagValue ?: "unset"}"

    private const val PREF_FILE = "child_process_limit"

    /**
     * `getprop <name>`：只在 Settings 读不到时兜底。Android 15/16 上部分 ROM 把标志位
     * 只写进属性；超时 300 ms，拿不到就返回 null（不猜）。
     */
    private fun readProperty(name: String): String? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", name)
            .redirectErrorStream(true)
            .start()
        try {
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                process.destroy()
                return@runCatching null
            }
            process.inputStream.bufferedReader().readText().trim().ifEmpty { null }
        } finally {
            runCatching { process.destroy() }
        }
    }.getOrNull()
}
