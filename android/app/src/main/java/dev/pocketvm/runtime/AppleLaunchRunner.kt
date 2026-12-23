package dev.pocketvm.runtime

import android.content.Context
import dev.pocketvm.core.model.BootStage
import dev.pocketvm.core.model.LaunchProfile
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VmRuntimeState
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.LogTail
import dev.pocketvm.diagnostics.RunManifestStore
import dev.pocketvm.storage.AppleAssets
import dev.pocketvm.storage.QemuAssets
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * iPhone 11（t8030）的启动路径。
 *
 * 与 UEFI 链路共用状态机、QMP、监控和停止逻辑，但不做任何存储置备：
 * kernelcache / SEP / NVMe 镜像全部由用户导入（见 [AppleAssets]），
 * App 只做校验、拼参数、拉起进程。
 *
 * 从 [VmSession] 拆出（P1.4）：本类只负责 Apple 专用流程，进程/QMP/监控
 * 仍由 [VmSession] 持有，通过 [Hooks] 回写，避免两边抢状态。
 */
internal class AppleLaunchRunner(
    private val appContext: Context,
    private val layout: VmStorageLayout,
    private val environment: QemuEnvironment,
    private val manifests: RunManifestStore,
    private val commandBuilder: AppleCommandBuilder,
    private val hooks: Hooks,
) {

    interface Hooks {
        /** 清空上一轮 stop/预检/阶段状态。 */
        fun beginLaunch()

        fun preparing(label: String)

        fun setPreflightNote(note: String)

        fun setCurrentRun(logFile: File, manifest: RunManifest)

        fun processStarted(process: Process)

        fun processCleared(process: Process)

        /** RUNNING manifest 已落盘；接线 QMP、状态、监控、看门狗。 */
        fun succeeded(
            process: Process,
            client: QmpClient,
            manifest: RunManifest,
            logFile: File,
            port: Int,
        )

        fun failed(vmId: String, message: String, hint: String? = null): LaunchOutcome

        fun appVersion(): String

        fun pidOf(process: Process): Int

        fun exitCodeOf(process: Process): Int

        fun firstErrorLine(log: String): String?

        fun applePanicHint(log: String): String?

        fun probeUnixSocket(path: File): String?

        fun pickVncPort(preferred: Int, allInterfaces: Boolean): Int
    }

    suspend fun start(config: VmConfig, sessionId: String): LaunchOutcome {
        AgentFeed.attach(layout.agentFeedFile())
        AgentFeed.event(
            "session.start",
            "session" to sessionId,
            "vm" to config.id,
            "name" to config.name,
            "platform" to "APPLE_T8030",
            "cpu" to config.cpuCores,
            "memMb" to config.memoryMb,
            "vncPort" to config.vncPort,
        )
        hooks.beginLaunch()
        val vmDir = layout.vmDir(config.id)

        hooks.preparing("探测 iOS 执行层")
        val binary = withContext(Dispatchers.IO) { environment.resolveInferno(layout) }
            ?: return hooks.failed(
                config.id,
                "没有找到 iOS 执行层（libqemu-inferno-system-aarch64.so）。",
                "APK 需要包含 Inferno 二进制；请确认安装包完整。",
            )
        AgentFeed.event(
            "probe.apple",
            "binary" to binary.file.absolutePath,
            "version" to binary.version,
            "executable" to binary.executable,
        )

        hooks.preparing("检查 iOS 资源")
        // 旧版导入 / 手工拷进来的 sep_nvram 只有 2 KiB，Inferno 的 at24c-eeprom
        // 要求精确 64 KiB；启动前先自愈，避免用户被迫重新导入 24 GB 还原包。
        val repairNote = withContext(Dispatchers.IO) { AppleAssets.repair(layout, config.id) }
        if (repairNote != null) {
            hooks.setPreflightNote(repairNote)
            AgentFeed.event("apple.repair", "vm" to config.id, "note" to repairNote)
        }
        val assetProblems = withContext(Dispatchers.IO) { AppleAssets.validate(layout, config.id) }
        if (assetProblems.isNotEmpty()) {
            return hooks.failed(
                config.id,
                assetProblems.first(),
                "在编辑页点「导入 iOS 资源包」，选择包含 nvme.1 / kernelcache 的还原包 zip。",
            )
        }
        val appleDir = AppleAssets.dir(layout, config.id)
        val rootDisk = AppleAssets.file(layout, config.id, AppleAssets.ROOT_DISK)

        // 恢复模式：extraArgs 里的哨兵翻译成 -initrd / boot-mode / companion USB。
        // 这是重做 restore 的入口（旧镜像与新版 Inferno 的 chip-id 补丁不兼容时唯一的正路）。
        val restoreRequested = config.extraArgs.any { it == AppleRestore.FLAG }
        val restoreRamdisk = File(appleDir, AppleAssets.RESTORE_RAMDISK)
        if (restoreRequested && !restoreRamdisk.isFile) {
            return hooks.failed(
                config.id,
                "恢复模式需要还原 ramdisk（${AppleAssets.RESTORE_RAMDISK}），但没有找到。",
                "在编辑页重新导入还原包 zip；新版 App 会把还原 ramdisk 一并收进 apple/ 目录。",
            )
        }
        val usbArg = config.extraArgs.firstOrNull { it.startsWith(AppleRestore.USB_PREFIX) }
        val usb = usbArg?.let { AppleRestore.parseUsb(it) }
        if (usbArg != null && usb == null) {
            return hooks.failed(
                config.id,
                "companion 地址格式不对：$usbArg",
                "应写成 ${AppleRestore.USB_PREFIX}<IP>:<端口>，例如 ${AppleRestore.USB_PREFIX}127.0.0.1:8030。",
            )
        }
        val passedExtraArgs = config.extraArgs.filterNot {
            it == AppleRestore.FLAG || it.startsWith(AppleRestore.USB_PREFIX)
        }
        if (restoreRequested) {
            AgentFeed.event(
                "apple.restore",
                "vm" to config.id,
                "ramdisk" to restoreRamdisk.absolutePath,
                "usb" to "${usb?.first ?: "127.0.0.1"}:${usb?.second ?: 8030}",
            )
        }
        val share = withContext(Dispatchers.IO) { QemuAssets.ensureIosShare(appContext, layout) }
            ?: return hooks.failed(
                config.id,
                "缺少 iOS 的显示资源（开机图 / keymaps）。",
                "assets/qemu-ios 未能解压到应用目录，请清除应用数据后重试。",
            )

        val effectivePort = withContext(Dispatchers.IO) { hooks.pickVncPort(config.vncPort, allInterfaces = false) }
        val socket = layout.qmpSocket(config.id).also { it.delete() }
        val socketProblem = withContext(Dispatchers.IO) { hooks.probeUnixSocket(socket) }
        if (socketProblem != null) {
            return hooks.failed(config.id, "无法创建 QMP 控制套接字：${socket.absolutePath}", socketProblem)
        }

        val runId = UUID.randomUUID().toString().take(8)
        val logFile = layout.logFile(config.id, runId).also { it.parentFile?.mkdirs() }

        val argv = commandBuilder.build(
            AppleLaunchRequest(
                executable = binary.file.absolutePath,
                assetDir = AppleAssets.dir(layout, config.id).absolutePath,
                cpuCores = config.cpuCores,
                memoryMb = config.memoryMb,
                vncPort = effectivePort,
                qmpSocketPath = socket.absolutePath,
                dataDir = share.absolutePath,
                vmName = config.name,
                restoreRamdisk = if (restoreRequested) restoreRamdisk.absolutePath else null,
                bootMode = if (restoreRequested) "enter_recovery" else null,
                usbConnType = if (restoreRequested) "ipv4" else null,
                usbConnAddr = if (restoreRequested) (usb?.first ?: "127.0.0.1") else null,
                usbConnPort = if (restoreRequested) (usb?.second ?: 8030) else null,
                extraArgs = passedExtraArgs,
            ),
        )
        val manifest = RunManifest(
            runId = runId,
            vmId = config.id,
            vmName = config.name,
            appVersion = hooks.appVersion(),
            startedAtEpochMs = System.currentTimeMillis(),
            executablePath = binary.file.absolutePath,
            executableVersion = binary.version,
            argv = argv,
            diskPath = rootDisk.absolutePath,
            diskFormat = "raw",
            vncPort = effectivePort,
            vncBindAddress = "127.0.0.1",
            qmpSocketPath = socket.absolutePath,
            logPath = logFile.absolutePath,
            profile = "APPLE_T8030",
            attempt = 1,
            sessionId = sessionId,
        )
        hooks.setCurrentRun(logFile, manifest)
        manifests.write(manifest)
        AgentFeed.event(
            "attempt.start",
            "session" to sessionId,
            "run" to runId,
            "platform" to "APPLE_T8030",
            "argv" to argv.joinToString(" "),
        )

        hooks.preparing("启动 iOS 虚拟机")
        val launched = try {
            ProcessBuilder(argv)
                .directory(vmDir)
                .redirectErrorStream(true)
                .redirectOutput(logFile)
                .apply {
                    environment().putAll(environment.childEnvironment(layout))
                    // 显示管线默认按安装目录找开机图；APK 里没有那个路径，
                    // 用环境变量指向解压出来的 assets（见 QEMU 的 PVM_BOOTSPLASH 补丁）。
                    environment()["PVM_BOOTSPLASH"] =
                        File(share, QemuAssets.IOS_SPLASH).absolutePath
                }
                .start()
        } catch (t: Throwable) {
            manifests.write(
                manifest.copy(
                    finishedAtEpochMs = System.currentTimeMillis(),
                    outcome = RunManifest.Outcome.LAUNCH_FAILED,
                    failureHint = t.message,
                ),
            )
            return hooks.failed(config.id, "无法启动 iOS 执行层：${t.message}", t.message)
        }
        hooks.processStarted(launched)

        val client = QmpClient(socket.absolutePath)
        val confirmed = withContext(Dispatchers.IO) {
            client.connect(totalWaitMs = 20_000) { launched.isAlive }
        }
        val qmpConfirmedAt = if (confirmed) System.currentTimeMillis() else null
        var healthy = confirmed && launched.isAlive
        if (healthy) {
            // t8030 的机器初始化（SEP、AIC、NVMe 控制器）比 virt 慢得多，
            // 握手成功后再等一段时间，避免把「正在初始化」误判成「已启动」。
            healthy = withContext(Dispatchers.IO) {
                !launched.waitFor(15_000, TimeUnit.MILLISECONDS) && launched.isAlive
            }
        }
        AgentFeed.event(
            "attempt.qmp",
            "run" to runId,
            "confirmed" to confirmed,
            "alive" to launched.isAlive,
            "healthy" to healthy,
        )
        if (!healthy) {
            val code = hooks.exitCodeOf(launched)
            runCatching { launched.destroyForcibly() }
            client.close()
            socket.delete()
            hooks.processCleared(launched)
            val logText = LogTail.read(logFile, maxBytes = 32 * 1024, maxLines = 400)
            // iOS 的失败很少是 QEMU 自己报错：内核 panic 在串口上，QEMU 以 0 退出。
            // 优先把 panic 那一行拿出来，否则用户只会看到 exit=0。
            val panic = hooks.applePanicHint(logText)
            val detail = panic ?: hooks.firstErrorLine(logText)
            manifests.write(
                manifest.copy(
                    finishedAtEpochMs = System.currentTimeMillis(),
                    exitCode = code,
                    outcome = RunManifest.Outcome.LAUNCH_FAILED,
                    failureHint = detail,
                    logExcerpt = detail,
                    qmpConfirmedAtEpochMs = qmpConfirmedAt,
                ),
            )
            return hooks.failed(
                config.id,
                "iOS 执行层启动后退出（exit=$code）。" + (panic?.let { "\n$it" } ?: ""),
                panic ?: detail ?: "查看运行日志；t8030 机型初始化需要 10–30 秒。",
            )
        }

        val runningAt = System.currentTimeMillis()
        val runningManifest = manifest.copy(
            outcome = RunManifest.Outcome.RUNNING,
            qmpConfirmedAtEpochMs = qmpConfirmedAt,
            runningAtEpochMs = runningAt,
        )
        manifests.write(runningManifest)
        hooks.succeeded(launched, client, runningManifest, logFile, effectivePort)
        return LaunchOutcome.Started(
            LaunchProfile.STANDARD,
            emptyList(),
            effectivePort,
            profileChanged = false,
        )
    }
}