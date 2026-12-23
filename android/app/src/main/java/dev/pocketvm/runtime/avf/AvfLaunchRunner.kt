package dev.pocketvm.runtime.avf

import android.content.Context
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.RunManifestStore
import dev.pocketvm.runtime.LaunchOutcome
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AVF（pKVM）执行层：通过 `android.system.virtualmachine` 启停一台非保护型
 * 自定义 Linux 客户机，串口接到 PocketVM 现有控制台。
 *
 * 与 QEMU 进程模型的差异：
 * - 没有 QEMU 进程/QMP/VNC：客户机由系统 `virtualization service`（crosvm）
 *   托管，生命周期靠 `VirtualMachineCallback` 回调（onStopped / onDied / onError）；
 * - 串口是 `getConsoleOutput()` / `getConsoleInput()` 两个流，分别泵进
 *   `run-<id>.serial.log` 与从控制台写回；
 * - 只支持 ARM64 Linux 内核（raw ARM64 Image，或 gzip vmlinuz 启动前解压），
 *   运行 Windows 仍需 QEMU 平台。
 */
internal class AvfLaunchRunner(
    private val appContext: Context,
    private val layout: VmStorageLayout,
    private val manifests: RunManifestStore,
    private val hooks: Hooks,
) {

    interface Hooks {
        /** 清空上一轮状态（stopRequested / bootStage 等）。 */
        fun beginLaunch()

        fun preparing(vmId: String, label: String)

        /** 客户机已进入运行态：写 manifest、置 Running 状态、启动计时。 */
        fun onRunning(manifest: RunManifest, logFile: File, startedAtEpochMs: Long)

        /** 客户机退出/启动失败：写最终 manifest、置 Exited/Failed、停保活服务。 */
        fun onExited(manifest: RunManifest, logFile: File, exitCode: Int, hint: String?)

        fun failed(vmId: String, message: String, hint: String? = null): LaunchOutcome

        fun appVersion(): String
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var vmHandle: Any? = null
    @Volatile private var active = false
    @Volatile private var stopRequested = false
    @Volatile private var consoleIn: OutputStream? = null
    @Volatile private var activeVmId: String? = null
    private var consoleJob: Job? = null
    private var manifest: RunManifest? = null
    private var logFile: File? = null
    private var serialFile: File? = null

    private val finished = AtomicBoolean(true)

    fun isRunning(): Boolean = active

    fun sendInput(text: String): Boolean {
        val out = consoleIn ?: return false
        return runCatching {
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            true
        }.getOrDefault(false)
    }

    suspend fun start(config: VmConfig, sessionId: String): LaunchOutcome {
        AgentFeed.attach(layout.agentFeedFile())
        AgentFeed.event(
            "session.start",
            "session" to sessionId,
            "vm" to config.id,
            "name" to config.name,
            "platform" to "AVF_ARM64",
            "cpu" to config.cpuCores,
            "memMb" to config.memoryMb,
        )
        hooks.beginLaunch()
        stopRequested = false
        activeVmId = config.id
        finished.set(false)
        // 上一轮若异常残留了 handle，先清掉引用（不 delete，避免误伤正在收尾的服务）。
        vmHandle = null
        consoleIn = null
        manifest = null
        logFile = null
        serialFile = null

        hooks.preparing(config.id, "检查 AVF 能力")
        val readiness = AvfProbe.check(appContext)
        readiness.blocker?.let { blocker ->
            finished.set(true)
            return hooks.failed(config.id, "AVF 不可用：${blocker.message}", blocker.hint)
        }
        val manager = AvfReflect.manager(appContext)
        if (manager == null) {
            finished.set(true)
            return hooks.failed(
                config.id,
                "AVF 不可用：取不到 VirtualMachineManager。",
                "确认设备支持并启用了 AVF；详见环境页「能力检查」。",
            )
        }
        AgentFeed.event(
            "avf.capabilities",
            "feature" to readiness.feature,
            "capabilities" to AvfCapabilities.decode(readiness.capabilities),
            "canManage" to readiness.canManage,
            "canCustom" to readiness.canCustom,
        )

        hooks.preparing(config.id, "检查 Linux 内核与 initrd")
        val assetProblem = withContext(Dispatchers.IO) { AvfAssets.validate(layout, config.id) }
        if (assetProblem != null) {
            finished.set(true)
            return hooks.failed(
                config.id,
                assetProblem,
                "在编辑页「AVF 启动资源」点「导入内核」，选择 arm64 Linux 内核（raw Image 或 gzip vmlinuz）。",
            )
        }
        val prepared = withContext(Dispatchers.IO) {
            runCatching {
                val kernel = AvfKernel.prepareRaw(AvfAssets.file(layout, config.id, AvfAssets.KERNEL))
                val initrd = AvfAssets.file(layout, config.id, AvfAssets.INITRD)
                    .takeIf { it.isFile && it.length() > 0 }
                val root = AvfAssets.file(layout, config.id, AvfAssets.ROOT_DISK)
                    .takeIf { it.isFile && it.length() > 0 }
                Triple(kernel, initrd, root)
            }
        }
        if (prepared.isFailure) {
            finished.set(true)
            return hooks.failed(
                config.id,
                prepared.exceptionOrNull()?.message ?: "内核准备失败",
                "重新导入 ARM64 Linux 内核（raw Image 或 gzip 压缩的 vmlinuz）。",
            )
        }
        val (kernel, initrd, rootDisk) = prepared.getOrThrow()
        val rawPlan = when (val result = AvfPlanner.plan(config, kernel, initrd, rootDisk)) {
            is AvfPlanResult.Ready -> result.plan
            is AvfPlanResult.Rejected -> {
                finished.set(true)
                return hooks.failed(config.id, result.message, result.hint)
            }
        }
        // 设备关闭了 AVF 网络特性（com.android.kvm.NETWORK）时不要声明 virtio-net，
        // 否则部分设备的 virtmgr 会在启动时直接报错退出。
        val netFeature = AvfReflect.isNetworkFeatureEnabled(manager)
        val plan = rawPlan.copy(
            network = rawPlan.network && netFeature,
            headlessGpu = rawPlan.headlessGpu && netFeature,
        )
        val netNotice = if (rawPlan.network && !plan.network) {
            "设备未启用 AVF 网络特性（com.android.kvm.NETWORK），本次以无网络启动"
        } else {
            null
        }

        hooks.preparing(config.id, "构建 AVF 虚拟机配置")
        val built = withContext(Dispatchers.IO) {
            runCatching { buildVm(manager, plan) }
        }
        if (built.isFailure) {
            val err = rootMessage(built.exceptionOrNull())
            finished.set(true)
            AgentFeed.event("avf.build_failed", "vm" to config.id, "error" to err)
            return hooks.failed(
                config.id,
                "AVF 创建虚拟机失败：$err",
                "确认设备支持 AVF 非保护型虚拟机且已授予两个开发态权限；旧版 AVF 可能缺少自定义镜像 API。",
            )
        }
        val vmObj = built.getOrThrow()

        val runId = UUID.randomUUID().toString().take(8)
        val lf = layout.logFile(config.id, runId).also { it.parentFile?.mkdirs() }
        val sf = layout.serialLogFile(config.id, runId).also { it.parentFile?.mkdirs() }
        // 每次运行单独一份串口日志，旧内容不能混进来。
        runCatching { if (sf.exists()) sf.delete() }
        val startedAt = System.currentTimeMillis()
        val starting = RunManifest(
            runId = runId,
            vmId = config.id,
            vmName = config.name,
            appVersion = hooks.appVersion(),
            startedAtEpochMs = startedAt,
            executablePath = "avf:pvm",
            executableVersion = "AVF",
            argv = listOf(
                "avf",
                "vm=${plan.vmName}",
                "kernel=${plan.kernelPath}",
                "initrd=${plan.initrdPath ?: "-"}",
                "rootfs=${plan.rootDiskPath ?: "-"}",
                "memMb=${plan.memoryBytes / (1024 * 1024)}",
                "cpus=${plan.cpuCores}",
                "net=${plan.network}",
                "cmdline=${plan.cmdline}",
            ),
            diskPath = plan.rootDiskPath,
            diskFormat = plan.rootDiskPath?.let { "raw" },
            profile = "AVF_NON_PROTECTED",
            vncPort = 0,
            logPath = lf.absolutePath,
            sessionId = sessionId,
            serialEnabled = true,
            outcome = RunManifest.Outcome.STARTING,
        )
        manifests.write(starting)
        lf.appendText(
            buildString {
                appendLine("AVF 启动：${plan.vmName}")
                appendLine("kernel=${plan.kernelPath}")
                appendLine("initrd=${plan.initrdPath ?: "-"}")
                appendLine("rootfs=${plan.rootDiskPath ?: "-"}")
                appendLine("cmdline=${plan.cmdline}")
                appendLine("memory=${plan.memoryBytes / (1024 * 1024)} MB cpus=${plan.cpuCores} net=${plan.network}")
                if (netNotice != null) appendLine(netNotice)
            },
        )
        this.manifest = starting
        this.logFile = lf
        this.serialFile = sf
        this.vmHandle = vmObj

        val callback = AvfReflect.newVmCallback(
            onError = { code, msg ->
                val text = "AVF 错误：${AvfExitReason.errorLabel(code)}" +
                    (msg?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: "")
                val stopping = stopRequested
                finish(
                    exitCode = if (stopping) 0 else 1,
                    hint = if (stopping) null else text,
                    logNote = "AVF onError: $text",
                )
            },
            onStopped = { reason -> finishFromReason(reason, source = "onStopped") },
            onDied = { reason -> finishFromReason(reason, source = "onDied") },
        )
        val runSet = runCatching {
            AvfReflect.setCallback(vmObj, ForkJoinPool.commonPool(), callback)
            val out = runCatching { AvfReflect.consoleOutput(vmObj) }.getOrNull()
            val inp = runCatching { AvfReflect.consoleInput(vmObj) }.getOrNull()
            consoleIn = inp
            if (out != null) {
                consoleJob = scope.launch { pumpConsole(out, sf) }
            }
            // 先置运行态再 run()：manifest 在启动前落盘，早退回调也能从 Running 正常收尾。
            active = true
            val running = starting.copy(
                outcome = RunManifest.Outcome.RUNNING,
                runningAtEpochMs = System.currentTimeMillis(),
            )
            this.manifest = running
            manifests.write(running)
            hooks.onRunning(running, lf, startedAt)
            AvfReflect.run(vmObj)
        }
        if (runSet.isFailure) {
            val err = rootMessage(runSet.exceptionOrNull())
            finish(
                exitCode = 1,
                hint = "AVF 启动失败：$err",
                logNote = "AVF run() 失败：$err",
                outcomeOverride = RunManifest.Outcome.LAUNCH_FAILED,
            )
            runCatching { AvfReflect.delete(manager, plan.vmName) }
            return hooks.failed(
                config.id,
                "AVF 启动失败：$err",
                "确认设备 AVF 服务可用且已授予开发态权限；详见环境页「能力检查」。",
            )
        }
        // run() 返回后若已收到终止回调（启动即失败/重启），不要谎称「已启动」。
        if (finished.get() && !active) {
            return LaunchOutcome.Failed("AVF 虚拟机启动后立即退出，详情见日志与串口输出。")
        }
        AgentFeed.event(
            "avf.started",
            "vm" to config.id,
            "run" to runId,
            "vmName" to plan.vmName,
            "cpus" to plan.cpuCores,
            "memMb" to (plan.memoryBytes / (1024 * 1024)),
        )
        return LaunchOutcome.Started(vncPort = config.vncPort)
    }

    /** 请求停止并等待回调；超时后强制收尾（再发一次 stop 不成功也置 Exited）。 */
    suspend fun stop(vmId: String, graceMs: Long) {
        val target = activeVmId
        if (target != vmId || !active) return
        val handle = vmHandle
        if (handle == null) {
            finish(exitCode = 1, hint = "AVF 句柄已失效，已结束会话", logNote = "stop：句柄为空，直接收尾")
            return
        }
        stopRequested = true
        AgentFeed.event("stop.requested", "vm" to vmId, "platform" to "AVF")
        withContext(Dispatchers.IO) {
            val requested = runCatching { AvfReflect.stop(handle) }
            if (requested.isFailure) {
                runCatching {
                    logFile?.appendText(
                        "AVF stop() 请求失败：${rootMessage(requested.exceptionOrNull())}\n",
                    )
                }
            }
            val deadline = System.currentTimeMillis() + graceMs
            while (active && System.currentTimeMillis() < deadline) {
                delay(100)
            }
            if (active) {
                runCatching { AvfReflect.stop(handle) }
                finish(
                    exitCode = 1,
                    hint = "AVF 停止超时，已强制收尾",
                    logNote = "stop 等待 ${graceMs}ms 未收到回调，强制收尾",
                    hintOnStop = "AVF 停止超时，已强制收尾",
                )
            }
        }
        AgentFeed.event("stop.done", "vm" to vmId, "active" to active, "platform" to "AVF")
    }

    private fun finishFromReason(reason: Int, source: String) {
        val wasStop = stopRequested
        val code = AvfExitReason.exitCode(reason, wasStop)
        val hint = if (wasStop) null else AvfExitReason.hint(reason, false)
        finish(
            exitCode = code,
            hint = hint,
            logNote = "AVF $source reason=$reason（${AvfExitReason.stopLabel(reason)}）wasStop=$wasStop",
        )
    }

    private fun finish(
        exitCode: Int,
        hint: String?,
        logNote: String?,
        outcomeOverride: RunManifest.Outcome? = null,
        hintOnStop: String? = null,
    ) {
        if (!finished.compareAndSet(false, true)) return
        active = false
        consoleIn = null
        vmHandle = null
        consoleJob?.let { runCatching { it.cancel() } }
        consoleJob = null
        val m = manifest
        val lf = logFile
        val vmId = activeVmId
        if (m == null || lf == null || vmId == null) return
        if (logNote != null) runCatching { lf.appendText(logNote + "\n") }
        val wasStop = stopRequested && outcomeOverride == null
        val outcome = outcomeOverride ?: when {
            wasStop -> RunManifest.Outcome.STOPPED_BY_USER
            exitCode == 0 -> RunManifest.Outcome.EXITED_OK
            else -> RunManifest.Outcome.EXITED_ERROR
        }
        // 用户主动停止时，迟到的 onError/退出原因不再覆盖成失败文案；
// 只有强制收尾（hintOnStop 非空）才把超时提示带上屏。
        val finalHint = if (wasStop) hintOnStop else hint
        val finalManifest = m.copy(
            finishedAtEpochMs = System.currentTimeMillis(),
            exitCode = exitCode,
            outcome = outcome,
            failureHint = finalHint,
        )
        manifests.write(finalManifest)
        AgentFeed.event(
            "run.exit",
            "vm" to vmId,
            "run" to m.runId,
            "exitCode" to exitCode,
            "stoppedByUser" to wasStop,
            "platform" to "AVF",
            "outcome" to outcome.name,
            "hint" to finalHint,
        )
        hooks.onExited(
            finalManifest,
            lf,
            exitCode,
            if (wasStop) hintOnStop ?: "已由用户停止" else finalHint,
        )
    }

    private fun buildVm(manager: Any, plan: AvfPlan): Any {
        val config = AvfReflect.buildConfig(appContext, manager, plan, protectedVm = plan.protectedVm)
        return try {
            val existing = AvfReflect.getOrCreate(manager, plan.vmName, config)
            try {
                AvfReflect.setConfig(existing, config)
                existing
            } catch (_: Throwable) {
                // 旧配置与当前规格不兼容（例如内存/内核升级后）→ 删掉重建。
                AvfReflect.delete(manager, plan.vmName)
                AvfReflect.create(manager, plan.vmName, config)
            }
        } catch (_: Throwable) {
            // getOrCreate 本身可能因旧配置无效而失败，兜底删掉重建一次。
            AvfReflect.delete(manager, plan.vmName)
            AvfReflect.create(manager, plan.vmName, config)
        }
    }

    /**
     * 把客户机串口输出泵进 `run-<id>.serial.log`（控制台「串口/控制台」区
     * 直接读这个文件）。文件超过 8 MB 时截断为最近 64 KB，避免交互会话把
     * 日志撑爆。
     */
    private fun pumpConsole(input: InputStream, serial: File) {
        val tail = ByteArrayOutputStream()
        var out: FileOutputStream = FileOutputStream(serial, false)
        var written = 0L
        try {
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                out.flush()
                written += n
                tail.write(buf, 0, n)
                if (tail.size() > 64 * 1024) {
                    val bytes = tail.toByteArray()
                    tail.reset()
                    tail.write(bytes, bytes.size - 16 * 1024, 16 * 1024)
                }
                if (written > 8L * 1024 * 1024) {
                    val keep = tail.toByteArray()
                    runCatching { out.close() }
                    out = FileOutputStream(serial, false)
                    out.write(keep)
                    out.flush()
                    written = keep.size.toLong()
                }
            }
        } catch (_: Throwable) {
            // 客户机停止/流关闭是正常路径。
        } finally {
            runCatching { out.close() }
        }
    }

    private fun rootMessage(t: Throwable?): String {
        if (t == null) return "未知错误"
        var cur: Throwable? = t
        var depth = 0
        while (cur?.cause != null && cur.cause !== cur && depth < 5) {
            cur = cur.cause
            depth++
        }
        return listOfNotNull(cur?.message?.takeIf { it.isNotBlank() }, cur?.javaClass?.simpleName)
            .distinct()
            .joinToString("：")
            .ifBlank { "未知错误" }
    }
}