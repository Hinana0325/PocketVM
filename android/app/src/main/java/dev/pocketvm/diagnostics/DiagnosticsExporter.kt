package dev.pocketvm.diagnostics

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import android.content.Intent
import androidx.core.content.FileProvider
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import javax.inject.Inject
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One file that answers "why did it fail?" without asking the user to run adb.
 * Contains: config, every run manifest, every log, device facts, QEMU probe.
 */
class DiagnosticsExporter @Inject constructor(
    @ApplicationContext context: Context,
    private val layout: VmStorageLayout,
    private val manifests: RunManifestStore,
) {

    private val appContext = context.applicationContext

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private companion object {
        const val MAX_WHOLE_FILE_BYTES = 4L * 1024 * 1024
    }

    /**
     * [config] 是调用方从 Room 读到的当前配置：P2 起磁盘上的 config.json
     * 不再更新（只读迁移源），包里的 config.json 必须写 live 配置才可信。
     * 传 null 时回退到磁盘文件（虚拟机已删、或旧版调用）。
     */
    fun export(
        vmId: String,
        environmentSummary: String? = null,
        config: VmConfig? = null,
        timelineText: String? = null,
    ): Result<File> = runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(appContext.cacheDir, "diagnostics").apply { mkdirs() }
        val out = File(outDir, "pocketvm-$vmId-$stamp.zip")

        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            fun addFile(prefix: String, file: File) {
                if (!file.isFile) return
                // QEMU logs can reach hundreds of MB; readBytes() would OOM.
                // Small files ship whole, large ones ship their tail (the part
                // that contains the failure anyway).
                if (file.length() <= MAX_WHOLE_FILE_BYTES) {
                    add("$prefix/${file.name}", file.readBytes())
                } else {
                    add("$prefix/${file.name}.tail", LogTail.read(file, maxBytes = 256 * 1024).toByteArray())
                }
            }

            // 环境快照（iDroid v0.12 #2）：温控档位、电池白名单、CPU 拓扑、
            // 执行层/AVF 状态都写进来——「同样的参数换台机器就不崩」的答案
            // 往往在这一屏里，而不是在日志里。
            add("device.txt", environmentSnapshot(environmentSummary).toByteArray())
            environmentSummary?.let { add("qemu-probe.txt", it.toByteArray()) }
            // 最近一次失败（已剔旧）：读包的人先看这一份，不必自己在几十个
            // run-*.json 里翻，也不会把旧版本/干净关机的记录当成这次的病因。
            val runs = runCatching { manifests.listAll(vmId) }.getOrDefault(emptyList())
            add(
                "vm/last-failure.txt",
                FailureHistory.render(runs, appVersion(), System.currentTimeMillis()).toByteArray(),
            )
            // 启动里程碑（iDroid #7 的时间线上屏）：每步 +N.Ns，读包的人一眼看出
            // 卡在「QEMU 拉起」还是「QMP 就绪」，不必自己在日志里对时间戳。
            add(
                "vm/timeline.txt",
                (timelineText ?: "尚无里程碑（本次启动未记录阶段，或 App 进程在启动途中被系统杀掉）")
                    .toByteArray(),
            )
            // The agent feed goes in first: when QEMU dies inside machine init it
            // writes nothing to run-*.log, so this stream is the only account of
            // what the app was doing up to that point.
            addFile("debug", layout.agentFeedFile())

            val vmDir = layout.vmDir(vmId)
            if (config != null) {
                add("vm/config.json", json.encodeToString(VmConfig.serializer(), config).toByteArray())
            } else {
                addFile("vm", File(vmDir, "config.json"))
            }
            val logs = layout.logDir(vmId).listFiles()
                ?.sortedBy { it.name }
                ?: emptyList()
            // Serial console captures (run-*.serial.log) come first so a UEFI
            // Shell drop is the first thing a reviewer sees in the zip.
            val serial = logs.filter { it.name.endsWith(".serial.log") }
            // 运行看门狗时间线是停摆归因的第一手证据（T4 §6.2：异常窗口必须
            // 随包发布）。单独点名，避免未来日志过滤/改名把它漏掉。
            val watchdog = logs.filter { it.name.endsWith(".watchdog.jsonl") }
            serial.forEach { addFile("vm/runs", it) }
            watchdog.forEach { addFile("vm/runs", it) }
            (logs - serial.toSet() - watchdog.toSet()).forEach { addFile("vm/runs", it) }
        }
        out
    }

    /**
     * 分享前先预览（iDroid #7）：按与 [export] 相同的范围列出候选条目，
     * 交给 [DiagnosticsPreview.of] 过滤磁盘/密钥类后给用户确认。
     */
    fun preview(vmId: String, config: VmConfig? = null, timelineText: String? = null): DiagnosticsPreview {
        val candidates = mutableListOf<Pair<String, Long>>()
        candidates += "device.txt" to 0L
        candidates += "vm/last-failure.txt" to 0L
        candidates += "vm/timeline.txt" to (timelineText?.toByteArray()?.size?.toLong() ?: 0L)
        val vmDir = layout.vmDir(vmId)
        candidates += "vm/config.json" to (config?.let { 0L } ?: File(vmDir, "config.json").length())
        layout.agentFeedFile().takeIf { it.isFile }?.let {
            candidates += "debug/${it.name}" to it.length()
        }
        val logs = layout.logDir(vmId).listFiles()
            ?.sortedBy { it.name }
            ?: emptyList()
        logs.filter { it.isFile }.forEach { candidates += "vm/runs/${it.name}" to it.length() }
        return DiagnosticsPreview.of(candidates)
    }

    fun shareIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "PocketVM 诊断包")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * 环境快照正文：事实全部现场读（不猜值），AVF 能力用只读探测，
     * 执行层细节在 qemu-probe.txt 里，这里只留指路。
     */
    private fun environmentSnapshot(environmentSummary: String?): String =
        DiagnosticsEnvironment.collect(
            context = appContext,
            layout = layout,
            executorLine = environmentSummary?.let { "见 qemu-probe.txt" },
            avfLine = runCatching { dev.pocketvm.runtime.avf.AvfProbe.check(appContext).summary }
                .getOrNull(),
        )

    /** 当前 App 版本名；读不到时返回 null（[FailureHistory] 会据此跳过版本剔除）。 */
    private fun appVersion(): String? = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull()
}
