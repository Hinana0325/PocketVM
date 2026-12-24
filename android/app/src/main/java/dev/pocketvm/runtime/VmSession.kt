package dev.pocketvm.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.pocketvm.core.config.ConfigValidator
import dev.pocketvm.core.config.ValidationInput
import dev.pocketvm.core.config.ValidationReport
import dev.pocketvm.core.model.BootHint
import dev.pocketvm.core.model.BootStage
import dev.pocketvm.core.model.CdTransport
import dev.pocketvm.core.model.LaunchProfile
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VmPlatform
import dev.pocketvm.core.model.VmRuntimeState
import dev.pocketvm.core.model.VncAccess
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.DeathCause
import dev.pocketvm.diagnostics.DeathClassifier
import dev.pocketvm.diagnostics.DiagContract
import dev.pocketvm.diagnostics.DiagEvent
import dev.pocketvm.diagnostics.DiagSnapshot
import dev.pocketvm.diagnostics.DiagnosticsExporter
import dev.pocketvm.diagnostics.LogTail
import dev.pocketvm.diagnostics.LogTailReader
import dev.pocketvm.diagnostics.MilestoneTimeline
import dev.pocketvm.diagnostics.ProcessHealth
import dev.pocketvm.diagnostics.ProcStats
import dev.pocketvm.diagnostics.QmpProbe
import dev.pocketvm.diagnostics.RunManifestStore
import dev.pocketvm.diagnostics.RuntimeWatchdog
import dev.pocketvm.diagnostics.RuntimeWatchdogSampler
import dev.pocketvm.diagnostics.ThreadRole
import dev.pocketvm.diagnostics.VmMetrics
import dev.pocketvm.diagnostics.VmMetricsSampler
import dev.pocketvm.diagnostics.VncBannerProbe
import dev.pocketvm.diagnostics.WatchdogDetector
import dev.pocketvm.diagnostics.WatchdogLog
import dev.pocketvm.runtime.avf.AvfLaunchRunner
import dev.pocketvm.storage.CheckOutcome
import dev.pocketvm.storage.DiskProvisioner
import dev.pocketvm.storage.DiskResult
import dev.pocketvm.storage.IsoBootImage
import dev.pocketvm.storage.FirmwareManager
import dev.pocketvm.storage.FirmwareResult
import dev.pocketvm.storage.QemuAssets
import dev.pocketvm.storage.VmStorageLayout
import dev.pocketvm.tpm.SoftwareTpmManager
import dev.pocketvm.tpm.SoftwareTpmSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Owns exactly one QEMU process.
 *
 * Ordering in [start] is the contract: probe → validate → prepare storage → write
 * manifest → fork → confirm over QMP. The manifest is written *before* the fork so
 * that a crash between fork and confirmation still leaves the exact argv on disk.
 *
 * 每个运行中的 VM 一个实例，由 [VmSessionHost] 统一持有（多机同跑）。
 * UI 只通过 [VmRuntimeState] 看到执行层；不要在 ViewModel 里手动 new，
 * 也不要把它放进 ViewModel（旋转屏幕、UI 重建都不该碰到 QEMU 进程）。
 */
class VmSession @Inject constructor(
    @ApplicationContext context: Context,
    private val layout: VmStorageLayout,
    private val environment: QemuEnvironment,
    private val firmwareManager: FirmwareManager,
    private val diskProvisioner: DiskProvisioner,
    private val manifests: RunManifestStore,
    private val diagnostics: DiagnosticsExporter,
    private val validator: ConfigValidator = ConfigValidator(),
    private val commandBuilder: QemuCommandBuilder = QemuCommandBuilder(),
    private val appleCommandBuilder: AppleCommandBuilder = AppleCommandBuilder(),
    private val tpmManager: SoftwareTpmManager,
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val serialWatcher = SerialRescueWatcher(
        scope,
        { publishStage(it) },
        { publishBootHint(it) },
        // 安装盘「按任意键」提示的自动回车走 QMP send-key（USB 键盘），和 VNC 按键同一条路。
        sendKey = { qcode -> runCatching { qmp?.sendKey(qcode) == true }.getOrDefault(false) },
    )
    private val liveSnapshots = LiveSnapshotController { qmp }

    /**
     * AVF（pKVM）执行层：与 QEMU 进程链路并行的一条分支（平台 AVF_ARM64）。
     * 没有 QEMU 进程/QMP，只把状态、日志与串口流回写到 VmSession 的公共契约。
     */
    private val avfRunner: AvfLaunchRunner = AvfLaunchRunner(
        appContext = appContext,
        layout = layout,
        manifests = manifests,
        hooks = object : AvfLaunchRunner.Hooks {
            override fun beginLaunch() {
                stopRequested = false
                bootStage = BootStage.FIRMWARE
                currentManifest = null
                currentLog = null
            }

            override fun preparing(vmId: String, label: String) {
                _state.value = VmRuntimeState.Preparing(vmId, label)
            }

            override fun onRunning(manifest: RunManifest, logFile: File, startedAtEpochMs: Long) {
                synchronized(stateLock) {
                    currentManifest = manifest
                    currentLog = logFile
                    activeVmId = manifest.vmId
                    qemuProcess = null
                }
                _metrics.value = null
                _state.value = VmRuntimeState.Running(
                    vmId = manifest.vmId,
                    pid = 0,
                    startedAtEpochMs = startedAtEpochMs,
                    vncPort = 0,
                    logPath = logFile.absolutePath,
                    stage = BootStage.FIRMWARE,
                )
            }

            override fun onExited(manifest: RunManifest, logFile: File, exitCode: Int, hint: String?) {
                synchronized(stateLock) {
                    currentManifest = manifest
                    currentLog = logFile
                    if (qemuProcess == null && activeVmId == manifest.vmId) activeVmId = null
                }
                _metrics.value = null
                _state.value = VmRuntimeState.Exited(
                    vmId = manifest.vmId,
                    exitCode = exitCode,
                    hint = hint,
                    logPath = logFile.absolutePath,
                )
                VmKeepAliveService.stop(appContext)
            }

            override fun failed(vmId: String, message: String, hint: String?): LaunchOutcome =
                this@VmSession.fail(vmId, message, hint)

            override fun appVersion(): String = this@VmSession.appVersion()
        },
    )

    /** 只保护「进程/QMP 字段的赋值与清理」这一小段，不参与启动/停止的长时间锁。 */
    private val stateLock = Any()

    private val _state = MutableStateFlow<VmRuntimeState>(VmRuntimeState.Idle)
    val state: StateFlow<VmRuntimeState> = _state.asStateFlow()

    /**
     * Live performance samples for the running VM; null whenever nothing runs.
     * Host-side only — see [VmMetrics] for what each number means.
     */
    private val _metrics = MutableStateFlow<VmMetrics?>(null)
    val metrics: StateFlow<VmMetrics?> = _metrics.asStateFlow()

    /**
     * 运行期看门狗的快照（T6 诊断看板契约）。每 5 秒整体替换一次；新一次
     * start 时清空，进程退出后保留最后一次运行的数据供 Exited 状态展示。
     */
    private val _diag = MutableStateFlow<DiagSnapshot?>(null)
    val diag: StateFlow<DiagSnapshot?> = _diag.asStateFlow()

    /** 最近 20 条判读事件，新→旧；随看门狗采样更新。 */
    private val _diagEvents = MutableStateFlow<List<DiagEvent>>(emptyList())
    val diagEvents: StateFlow<List<DiagEvent>> = _diagEvents.asStateFlow()

    /**
     * 本次启动的里程碑时间线（iDroid #7）：每次 start 新建，失败时用来回答
     * 「卡在哪一步」，退出后随诊断包以 `vm/timeline.txt` 发布。
     */
    @Volatile
    private var timeline: MilestoneTimeline? = null

    private val watchdog = VmWatchdogController(
        scope = scope,
        layout = layout,
        metricsProvider = { _metrics.value },
        perfStateProvider = { perfScheduler?.state?.value },
        stopRequestedProvider = { stopRequested },
        onSample = { snapshot, fresh ->
            _diag.value = snapshot
            if (fresh.isNotEmpty()) {
                // 新→旧，最多 20 条：新事件插到队首，旧事件自然淘汰。
                _diagEvents.update { (fresh + it).take(DIAG_EVENT_LIMIT) }
            }
        },
    )

    @Volatile
    private var qemuProcess: Process? = null
    private var monitorJob: Job? = null
    private var healthJob: Job? = null
    private var metricsJob: Job? = null
    /** 运行期性能调度器（绑核 + 温控降档）；与看门狗同生同死。 */
    private var perfScheduler: VmPerformanceScheduler? = null

    /**
     * 活动的 swtpm 会话（TPM 启用时才有）。随 VmSession 单例持有——同时
     * 只能跑一台 VM，TPM 会话也只能有一个。赋值与取走由 [stateLock] 保护，
     * 停止与 QEMU 退出两条路径都可能先到。
     */
    private var tpmSession: SoftwareTpmSession? = null

    /** Last CPU-tick sample; the only way to tell "running" from "wedged". */
    private var lastHealth: ProcessHealth.Sample? = null

    /** Set when a health sample showed a live process burning no CPU. */
    @Volatile
    private var sawStall = false

    /**
     * Latest stage reported to the console. Monotonic on purpose — a burst of
     * console output after a Shell drop must not walk the UI back to "loading".
     */
    @Volatile
    private var bootStage = BootStage.FIRMWARE

    @Volatile
    private var qmp: QmpClient? = null
    @Volatile
    private var currentManifest: RunManifest? = null
    @Volatile
    private var currentLog: File? = null

    /**
     * UI 每秒轮询日志与串口尾部。用增量读取器，避免日志静止时仍然每秒读满 64 KB
     * （`LogTailReader` 在文件长度不变时直接返回上次结果）。
     *
     * 两个文件各自维护偏移：run 切换时路径会变，读取器自己会重置。
     */
    private val logTail = LogTailReader()
    private val serialTail = LogTailReader()

    /** Which VM the live process belongs to. The UI can open any VM's console. */
    @Volatile
    private var activeVmId: String? = null

    @Volatile
    private var stopRequested = false

    var environmentSummary: String? = null
        private set

    /** Outcome of the post-crash disk check performed by the last [start]. */
    var preflightNote: String? = null
        private set

    fun isRunning(): Boolean = qemuProcess?.isAlive == true || avfRunner.isRunning()

    /** vmId of the live VM, or null when nothing is running. */
    fun runningVmId(): String? = if (isRunning()) activeVmId else null

    /** @param vmId 传入时只在它确实是当前/最近一次运行所属的 VM 时返回。 */
    fun currentRun(vmId: String? = null): RunManifest? {
        val manifest = currentManifest ?: return null
        return if (vmId == null || manifest.vmId == vmId) manifest else null
    }

    /** Injects one keystroke into the guest (used for the boot prompt). */
    fun sendKey(qcode: String = "ret"): Boolean =
        runCatching { qmp?.sendKey(qcode) == true }.getOrDefault(false)

    /** 组合键，例如 Ctrl+Alt+Del。 */
    fun sendKeys(qcodes: List<String>): Boolean =
        runCatching { qmp?.sendKeys(qcodes) == true }.getOrDefault(false)

    /**
     * Types [text] into the guest as keystrokes (US 布局子集，见 [QmpClient.typeText]）。
     * 阻塞：每个字符 ~95 ms，必须放在 IO 线程上调用。
     */
    fun typeText(text: String): Boolean =
        runCatching { qmp?.typeText(text) == true }.getOrDefault(false)

    /**
     * Types the UEFI Shell boot command into the guest. When the firmware drops
     * to the shell instead of booting the installer, this is the one line the
     * user would otherwise have to hunt-and-peck on a phone keyboard.
     *
     * Blocking (roughly 40 ms per character); call it off the main thread.
     */
    fun bootFromShell(shellFs: String = "fs0"): Boolean = runCatching {
        qmp?.typeText("$shellFs:\\EFI\\BOOT\\BOOTAA64.EFI\r") == true
    }.getOrDefault(false)

    suspend fun start(config: VmConfig): LaunchOutcome = withContext(NonCancellable) {
        // 前台服务由 session 自己管：它在用户还在 App 内、刚点启动时就拉起，
        // 不依赖 ViewModel 的 collector（Activity 销毁后 collector 就没了）。
        VmKeepAliveService.start(appContext)
        val outcome = try {
            startLocked(config)
        } catch (t: Throwable) {
            if (!isRunning()) {
                // 启动半路抛错：QEMU 没跑起来时 swtpm 也不能留着。
                runCatching { stopTpmSession() }
                VmKeepAliveService.stop(appContext)
            }
            throw t
        }
        if (outcome !is LaunchOutcome.Started && !isRunning()) {
            VmKeepAliveService.stop(appContext)
        }
        outcome
    }

    private suspend fun startLocked(config: VmConfig): LaunchOutcome = mutex.withLock {
        if (isRunning()) return@withLock LaunchOutcome.Failed("已有虚拟机在运行，请先停止。")
        // 一次用户启动只生成一个 sessionId：降级阶梯内所有 attempt 共用，
        // 报表靠它把「一次启动」和「单次 attempt（runId）」分开。
        val sessionId = UUID.randomUUID().toString().take(8)
        // 里程碑时间线（iDroid #7）：每次启动新建一份，QEMU 路径在预检完成 /
        // 进程拉起 / QMP 就绪 / 进程退出各打一点；Apple 与 AVF 分支只留
        // 「启动开始」，失败摘要仍能如实说「尚未到达第一个里程碑」。
        val tl = MilestoneTimeline(System.currentTimeMillis())
        tl.mark("启动开始", System.currentTimeMillis())
        timeline = tl
        // 新一次运行必须丢弃上一次的看门狗快照/事件，避免跨运行混用。
        _diag.value = null
        _diagEvents.value = emptyList()
        // iOS 机型是完全不同的一条链路：没有 UEFI / qcow2 / ISO，走 Inferno 的
        // t8030 机器。分支放在这里而不是拆成两个入口，是为了让「同时只能跑一台」
        // 与状态机、QMP、监控、停止逻辑全部共用。
        if (config.platform == VmPlatform.APPLE_T8030) return@withLock startApple(config, sessionId)
        // AVF（pKVM）是第三条链路：硬件虚拟化的自定义 Linux 客户机，
        // 没有 QEMU 进程/QMP/VNC，状态与串口由 AvfLaunchRunner 回写。
        if (config.platform == VmPlatform.AVF_ARM64) return@withLock avfRunner.start(config, sessionId)
        // Android 机型的系统盘来自用户导入的完整镜像。没有镜像时不能走磁盘置备
        // （那会创建一个空的 qcow2，启动后只会停在引导器），在这里提前拦下。
        if (config.platform == VmPlatform.ANDROID_ARM64) {
            val disk = layout.diskFile(config.id)
            if (!disk.isFile || disk.length() == 0L) {
                return@withLock fail(
                    config.id,
                    "还没有导入 Android 磁盘镜像。",
                    "在编辑页点「导入磁盘镜像」，选择可 UEFI 启动的 .img / .qcow2。",
                )
            }
        }

        AgentFeed.attach(layout.agentFeedFile())
        AgentFeed.event(
            "session.start",
            "session" to sessionId,
            "vm" to config.id,
            "name" to config.name,
            "mode" to config.launchMode,
            "cpu" to config.cpuCores,
            "memMb" to config.memoryMb,
            "diskGb" to config.diskSizeGb,
            "controller" to config.storageController,
            "bootFromCd" to config.bootFromCd,
            "iso" to config.isoPath,
            "vncPort" to config.vncPort,
            "vncAccess" to config.vncAccess,
        )

        stopRequested = false
        preflightNote = null
        bootStage = BootStage.FIRMWARE

        // 预检（环境探测/校验/固件/磁盘/共享数据/socket/TPM/端口/引导镜像）已拆到
        // LaunchPreflight；这里只消费结果并发起降级阶梯。
        val preflight = LaunchPreflight(
            appContext = appContext,
            layout = layout,
            environment = environment,
            firmwareManager = firmwareManager,
            diskProvisioner = diskProvisioner,
            manifests = manifests,
            validator = validator,
            tpmManager = tpmManager,
            hooks = object : LaunchPreflight.Hooks {
                override fun preparing(label: String) {
                    _state.value = VmRuntimeState.Preparing(config.id, label)
                }

                override fun environmentSummary(): String? = this@VmSession.environmentSummary

                override fun setEnvironmentSummary(summary: String) {
                    environmentSummary = summary
                }

                override fun fail(message: String, hint: String?): LaunchOutcome =
                    this@VmSession.fail(config.id, message, hint)

                override fun rejected(validation: ValidationReport, probeDetail: String?): LaunchOutcome {
                    val first = validation.errors.first()
                    _state.value = VmRuntimeState.Failed(config.id, first.message, probeDetail)
                    return LaunchOutcome.Rejected(validation)
                }

                override fun onTpmSession(session: SoftwareTpmSession) {
                    synchronized(stateLock) { tpmSession = session }
                }

                override fun deviceMemoryMb(): Long = this@VmSession.deviceMemoryMb()
            },
        ).run(config)
        val plan = when (preflight) {
            is PreflightResult.Failed -> return@withLock preflight.outcome
            is PreflightResult.Ready -> preflight.plan
        }
        tl.mark("预检完成", System.currentTimeMillis())

        val vmDir = layout.vmDir(config.id)
        val iso = config.isoPath?.let(::File)
        val notes = plan.notes.toMutableList()

        val launchOutcome = QemuLaunchLadder(
            commandBuilder = commandBuilder,
            manifests = manifests,
            environment = environment,
            layout = layout,
            appVersion = ::appVersion,
            pidOf = ::pidOf,
            exitCodeOf = ::exitCodeOf,
            firstErrorLine = ::firstErrorLine,
            signalName = ::signalName,
        ).run(
            QemuLaunchRequest(
                config = config,
                sessionId = sessionId,
                vmDir = vmDir,
                binary = plan.binary,
                firmware = plan.firmware,
                disk = plan.disk,
                iso = iso,
                dataDir = plan.dataDir,
                romPresent = plan.romPresent,
                vncPort = plan.vncPort,
                socket = plan.socket,
                serialSocketPath = plan.serialSocketPath,
                tpmSocketPath = plan.tpmSocketPath,
                enableTpm = config.enableTpm,
                bootImage = plan.bootImage,
                unattendImage = plan.unattendImage,
                notes = notes,
            ),
            object : QemuLaunchHooks {
                override fun preparing(label: String) {
                    _state.value = VmRuntimeState.Preparing(config.id, label)
                }

                override fun currentAttempt(logFile: File, manifest: RunManifest) {
                    currentLog = logFile
                    currentManifest = manifest
                }

                override fun processStarted(process: Process) {
                    synchronized(stateLock) {
                        qemuProcess = process
                        activeVmId = config.id
                    }
                    // 拉起与 QMP 就绪分开记：卡在这两点之间通常是客机固件/机器
                    // 初始化太慢或直接崩，而不是 App 没 fork 出去。
                    tl.mark("QEMU 已拉起", System.currentTimeMillis())
                }

                override fun healthy(attempt: HealthyAttempt) {
                    tl.mark("QMP 就绪", System.currentTimeMillis())
                    qmp = attempt.client
                    _state.value = VmRuntimeState.Running(
                        vmId = config.id,
                        pid = pidOf(attempt.process),
                        startedAtEpochMs = attempt.startedAtEpochMs,
                        vncPort = attempt.vncPort,
                        logPath = attempt.logFile.absolutePath,
                    )
                    AgentFeed.event(
                        "attempt.running",
                        "run" to attempt.runId,
                        "profile" to attempt.profile.name,
                        "pid" to pidOf(attempt.process),
                        "vncPort" to attempt.vncPort,
                        "log" to attempt.logFile.absolutePath,
                    )
                    monitorJob = scope.launch { awaitExit(attempt.process, attempt.manifest, attempt.logFile) }
                    startHealthWatch(attempt.process)
                    startMetricsWatch(attempt.process, attempt.client)
                    watchdog.start(
                        attempt.process,
                        attempt.client,
                        attempt.vncPort,
                        config.id,
                        attempt.runId,
                        pidOf(attempt.process),
                    )
                    startPerformanceScheduler(attempt.process, attempt.client)
                    serialWatcher.start(
                        attempt.process,
                        attempt.serialSocketPath,
                        layout.serialLogFile(config.id, attempt.runId),
                        attempt.logFile,
                        cdPromptAuto = plan.cdPromptAuto,
                        // 每轮新的 CD 启动行出现时现查虚拟盘：还 ≤ 4 GiB 才再救一轮
                        // （安装程序退出重启后还能重新进安装盘；第一阶段写完就不按）。
                        diskStillEmpty = {
                            runCatching {
                                !CdBootPrompt.looksInstalled(layout.diskFile(config.id).length())
                            }.getOrDefault(false)
                        },
                    )
                    if (config.bootFromCd && plan.cdPromptAuto) {
                        // 串口没接上（关了串口恢复 / socket 没连上）时的退化路径：等不到
                        // 「starting Boot…」那一行，只能按真机时序盲敲。空盘才敲（同一开关）。
                        scope.launch {
                            delay(7_000)
                            if (serialWatcher.isLive()) return@launch
                            AgentFeed.event("boot.qmp_fallback", "reason" to "serial console 未接入")
                            runCatching { attempt.client.sendKey("ret") }
                            delay(5_000)
                            runCatching { attempt.client.sendKey("ret") }
                        }
                    }
                    preflightNote = attempt.notes.takeIf { it.isNotEmpty() }?.joinToString("；")
                }

                override fun attemptFailed(process: Process, client: QmpClient) {
                    serialWatcher.stop()
                    healthJob?.cancel()
                    metricsJob?.cancel()
                    watchdog.stop()
                    stopPerformanceScheduler()
                    synchronized(stateLock) {
                        if (qemuProcess === process) qemuProcess = null
                        if (activeVmId == config.id) activeVmId = null
                    }
                    client.close()
                    plan.socket.delete()
                }

                override fun ladderFailed(summary: String, hint: String?, cdTransport: CdTransport) {
                    _state.value = VmRuntimeState.Failed(config.id, summary, hint)
                }

                override fun fail(message: String, hint: String?): LaunchOutcome =
                    this@VmSession.fail(config.id, message, hint)
            },
        )
        if (launchOutcome !is LaunchOutcome.Started) {
            // 阶梯全败或 exec 失败：QEMU 没跑起来，swtpm 不能留着。
            stopTpmSession()
        }
        return@withLock launchOutcome
    }

    /**
     * Graceful stop: ACPI power button first, `quit` only when the guest ignores
     * it. Killing the process while Windows writes to disk is how you get a
     * corrupted qcow2, so the forced path waits as long as it reasonably can.
     */
    suspend fun stop(vmId: String, graceMs: Long = 25_000) {
        withContext(NonCancellable) { stopLocked(vmId, graceMs) }
    }

    private suspend fun stopLocked(vmId: String, graceMs: Long) {
        // The mutex serializes with start(): calling stop while a launch is in
        // progress waits for it to settle instead of being silently swallowed.
        mutex.withLock {
            val active = qemuProcess
            if (active == null) {
                // AVF 平台没有 QEMU 进程：停止走 VirtualMachine.stop()，等回调收尾。
                if (activeVmId == vmId && avfRunner.isRunning()) {
                    stopRequested = true
                    runCatching { watchdog.stop() }
                    stopPerformanceScheduler()
                    _state.value = VmRuntimeState.Stopping(vmId)
                    avfRunner.stop(vmId, graceMs)
                    stopTpmSession()
                    VmKeepAliveService.stop(appContext)
                }
                return@withLock
            }
            val target = activeVmId
            if (vmId != target) {
                // The console of a non-running VM must not kill somebody else's.
                return@withLock
            }
            AgentFeed.event("stop.requested", "vm" to vmId)
            stopRequested = true
            // 关机过程中 VNC/QMP 会按预期有序失联，不是停摆；先停看门狗再发
            // powerdown，避免把用户停止记成一个异常窗口。
            runCatching { watchdog.stop() }
            stopPerformanceScheduler()
            _state.value = VmRuntimeState.Stopping(vmId)
            val client = qmp
            withContext(Dispatchers.IO) {
                client?.systemPowerdown()
                val deadline = System.currentTimeMillis() + graceMs
                var down = false
                while (System.currentTimeMillis() < deadline && active.isAlive) {
                    down = active.waitFor(500, TimeUnit.MILLISECONDS)
                    if (down) break
                }
                if (!down && active.isAlive) {
                    client?.quit()
                    down = active.waitFor(5, TimeUnit.SECONDS)
                }
                if (!down && active.isAlive) {
                    active.destroy()
                    down = active.waitFor(3, TimeUnit.SECONDS)
                }
                // Last resort: SIGKILL. Better a possibly-dirty qcow2 than an
                // immortal process that Android kills anyway (same corruption,
                // plus a stuck UI and a stale wake lock).
                if (!down && active.isAlive) {
                    active.destroyForcibly()
                    active.waitFor(3, TimeUnit.SECONDS)
                }
            }
            AgentFeed.event("stop.done", "vm" to vmId, "alive" to active.isAlive)
            // Settle the state transition before releasing the lock so a
            // start() right after stop() sees a clean slate.
            val monitor = monitorJob
            if (monitor != null) {
                kotlinx.coroutines.withTimeoutOrNull(10_000) { monitor.join() }
            }
            // 停止顺序：QEMU 正常退出 → 超时强制杀（上面已做）→ 停 swtpm →
            // 确认退出 → 删 socket → 保留状态。
            stopTpmSession()
            // Activity 可能已经销毁，它的 collector 不会再来停服务。
            VmKeepAliveService.stop(appContext)
        }
    }

    /**
     * @param vmId 传入时只返回这台 VM 当前/最近一次运行的日志；控制台 A 不能
     *   显示 B 的日志（旧实现直接取「最后一次 run」，切 VM 会串台）。
     */
    fun readLog(vmId: String? = null, maxLines: Int = 400): String {
        if (vmId != null && currentManifest?.vmId != vmId) return ""
        return currentLog?.let { logTail.read(it, maxLines) } ?: ""
    }

    /**
     * Tail of the guest's serial console for the current run.
     *
     * This is the only in-app view of what the guest is doing: the guest screen
     * goes to a VNC client, and QEMU itself prints nothing on a healthy launch.
     * The firmware trace — boot options, a Shell drop, the installer's prompt —
     * lands here and nowhere else, so the console screen shows it verbatim.
     */
    fun readSerialTail(vmId: String? = null, maxLines: Int = 120): String {
        val manifest = currentManifest ?: return ""
        if (vmId != null && manifest.vmId != vmId) return ""
        val file = layout.serialLogFile(manifest.vmId, manifest.runId)
        if (!file.exists()) return ""
        return serialTail.read(file, maxLines)
    }

    /** 运行中快照：委托给 [LiveSnapshotController]（qcow2 内部快照，不含 UEFI 变量 / TPM）。 */
    suspend fun saveVmState(tag: String): Result<Unit> = liveSnapshots.save(tag)

    /**
     * 回到运行中快照：HMP `loadvm` 之后 VM 处于暂停态，控制器会补一条 `cont` 让它继续跑。
     */
    suspend fun loadVmState(tag: String): Result<Unit> = liveSnapshots.load(tag)

    /**
     * Publishes [stage] to the UI, never moving backwards.
     *
     * Called from the serial watcher and the health probe, i.e. from two
     * coroutines that can fire in any order; the monotonic check keeps the
     * reported stage meaningful when they interleave.
     */
    private fun publishStage(stage: BootStage) {
        if (stage.ordinal <= bootStage.ordinal) return
        bootStage = stage
        _state.update { current ->
            if (current is VmRuntimeState.Running) current.copy(stage = stage) else current
        }
        AgentFeed.event("boot.stage", "stage" to stage.name, "label" to stage.label)
    }

    /**
     * 固件自己报「没东西可引导」时把它送上屏。
     *
     * 只在 Running 状态下贴结论：进程退出后状态已经换成 Exited，那里另有
     * 退出文案。同一个 key 的去重由串口 watcher 做（它每段输出都会重新分类）。
     */
    private fun publishBootHint(hint: BootHint) {
        _state.update { current ->
            if (current is VmRuntimeState.Running) current.copy(bootHint = hint) else current
        }
        AgentFeed.event("boot.hint", "key" to hint.key, "label" to hint.label)
    }

    /** 串口终端是否已连上（QEMU 侧 socket 建立且 watcher 持有输出流）。 */
    fun isSerialConnected(): Boolean = avfRunner.isRunning() || serialWatcher.isConnected()

    /**
     * 控制台串口输入：直接写进客户机串口（Linux console=ttyAMA0 可用；
     * Windows 默认不消费串口，需自行开 EMS）。返回 false 表示串口未连接。
     */
    fun serialSend(text: String): Boolean =
        if (avfRunner.isRunning()) avfRunner.sendInput(text) else serialWatcher.send(text)

    /**
     * Periodically reports process health to the debug channel.
     *
     * `isAlive` cannot tell "running" from "wedged": QEMU can block inside its
     * main loop with the process alive, the VNC socket still LISTENing and TCP
     * still completing handshakes — while the guest executes nothing and the
     * listener never accepts. Discovered on a real device only by hand-reading
     * `/proc/<pid>/stat`; the app reported 运行中 the whole time. The kernel's
     * CPU accounting is the one objective signal.
     *
     * Observation only: a stall is recorded, not acted on. Turning it into a UI
     * state or an automatic restart is a separate decision.
     */
    private fun startHealthWatch(process: Process) {
        healthJob?.cancel()
        val pid = pidOf(process)
        if (pid <= 0) return
        sawStall = false
        lastHealth = ProcessHealth.sample(pid)
        healthJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && process.isAlive) {
                    delay(HEALTH_INTERVAL_MS)
                val now = ProcessHealth.sample(pid) ?: run {
                // A null sample means /proc/<pid>/stat became unreadable (the process
                // is being reaped, or the ROM tightened read permissions). Say so
                // instead of letting the heartbeats simply stop.
                AgentFeed.event("health.probe_lost", "pid" to pid)
                return@launch
            }
                val stalled = ProcessHealth.stalled(lastHealth, now)
                if (stalled == true) sawStall = true
                AgentFeed.event(
                    "health",
                    "pid" to pid,
                    "alive" to process.isAlive,
                    "cpuTicks" to now.cpuTicks,
                    "dTicks" to (now.cpuTicks - (lastHealth?.cpuTicks ?: now.cpuTicks)),
                    "stalled" to stalled,
                    "qmpOpen" to (qmp != null),
                )
                lastHealth = now
                }
            } catch (t: Throwable) {
                // Same rule as the serial watcher: never let a monitoring failure
                // become a FATAL EXCEPTION.
                AgentFeed.event("health.error", "pid" to pid, "error" to t.toString())
            }
        }
    }

    /** 当前（或最近一次）启动的里程碑文案；本次进程还没启动过时返回 null。 */
    fun timelineText(): String? =
        timeline?.takeIf { it.snapshot().isNotEmpty() }?.render()

    fun exportDiagnostics(vmId: String, config: VmConfig? = null): Result<File> =
        diagnostics.export(vmId, environmentSummary, config, timelineText())

    fun previewDiagnostics(vmId: String, config: VmConfig? = null): dev.pocketvm.diagnostics.DiagnosticsPreview =
        diagnostics.preview(vmId, config, timelineText())

    /**
     * Feeds the performance dashboard once a second.
     *
     * Host-side only: `/proc/<pid>/{stat,statm,io}` for the whole process, plus
     * `/proc/<tid>/stat` per vCPU thread (the tid list comes from QMP once — it
     * is stable for a run). A null sample means `/proc/<pid>` went away, which
     * only happens when the process is being reaped; [awaitExit] clears the
     * flow, so simply stop here.
     */
    /**
     * Wall-clock launch time from `/proc/<pid>/stat` starttime + `/proc/uptime`.
     *
     * Null when procfs is unreadable; the caller then falls back to "now", which
     * under-reports the uptime but keeps the dashboard running.
     */
    private fun processStartedAt(pid: Int): Long? = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        val uptime = File("/proc/uptime").readText()
        ProcStats.processAgeMs(stat, uptime)?.let { System.currentTimeMillis() - it }
    }.getOrNull()

    private fun startMetricsWatch(process: Process, client: QmpClient) {
        metricsJob?.cancel()
        val pid = pidOf(process)
        if (pid <= 0) return
        _metrics.value = null
        metricsJob = scope.launch(Dispatchers.IO) {
            try {
                val sampler = VmMetricsSampler(
                    pid = pid,
                    pageSizeKb = dev.pocketvm.runtime.DeviceInfo.pageSizeKb().takeIf { it > 0 } ?: 4,
                    // Android 可能连自己子进程的 /proc/<pid>/io 都不给读；
                    // QMP 已经连着，块设备计数是现成的兜底。
                    ioFallback = { client.blockIoBytes() },
                )
                // 从 QEMU 进程自己的 starttime 推启动时刻：QMP 握手要等固件起步，
                // 用它当锚点会把「已运行」显示得比实际短一截。
                val startedAt = processStartedAt(pid) ?: System.currentTimeMillis()
                val vcpuTids = runCatching { client.cpuThreadIds() }.getOrDefault(emptyList())
                while (isActive && process.isAlive) {
                    val now = System.currentTimeMillis()
                    val sample = sampler.sample(
                        nowMs = now,
                        vcpuTids = vcpuTids,
                        uptimeMs = now - startedAt,
                    )
                    _metrics.value = sample
                    delay(METRICS_INTERVAL_MS)
                }
            } catch (t: Throwable) {
                AgentFeed.event("metrics.error", "pid" to pid, "error" to t.toString())
            }
        }
    }

    /**
     * 运行期性能调度：QMP 握手 + 稳定窗口之后再绑核——vCPU 线程在机器初始化
     * 完成前不存在，太早绑会扑空。只做两件事：启动时 taskset 的细粒度补充
     * （逐 vCPU 线程绑核 + 提优先级）与温控降档；主线程不动，启动参数
     * （档位/磁盘/内存/核数）一律不动。任何一步失败都只记事件，绝不影响
     * 已经跑起来的 VM。
     */
    private fun startPerformanceScheduler(process: Process, client: QmpClient) {
        val pid = pidOf(process)
        if (pid <= 0) return
        val powerManager =
            appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val scheduler = VmPerformanceScheduler(
            scope = scope,
            thermalSource = PowerManagerThermalSource(powerManager, appContext.mainExecutor),
        )
        perfScheduler = scheduler
        // vCPU 线程号一次运行内不变，取一次即可；取不到时调度器退化为
        // 「只监听温控、发警告」，仍然比没有强。
        val vcpuTids = runCatching { client.cpuThreadIds() }.getOrDefault(emptyList())
        scheduler.arm(vcpuTids)
    }

    private fun stopPerformanceScheduler() {
        runCatching { perfScheduler?.disarm() }
        perfScheduler = null
    }

    /**
     * 停 swtpm 并清掉会话引用：QEMU 退出后（正常停止或意外退出）都要走这里。
     * 删 socket、保留状态文件；重复调用是空操作。停止与 QEMU 退出两条路径
     * 都可能先到，取走会话引用由 [stateLock] 保护。
     */
    private suspend fun stopTpmSession() {
        val session = synchronized(stateLock) { tpmSession.also { tpmSession = null } } ?: return
        runCatching { tpmManager.stop(session) }.onFailure {
            AgentFeed.event("tpm.stop_failed", "vm" to session.vmId, "error" to it.toString())
        }
    }

    /** iPhone 11（t8030）启动入口：专用流程已拆到 [AppleLaunchRunner]，这里只接线状态与监控。 */
    private suspend fun startApple(config: VmConfig, sessionId: String): LaunchOutcome =
        AppleLaunchRunner(
            appContext = appContext,
            layout = layout,
            environment = environment,
            manifests = manifests,
            commandBuilder = appleCommandBuilder,
            hooks = object : AppleLaunchRunner.Hooks {
                override fun beginLaunch() {
                    stopRequested = false
                    preflightNote = null
                    bootStage = BootStage.FIRMWARE
                }

                override fun preparing(label: String) {
                    _state.value = VmRuntimeState.Preparing(config.id, label)
                }

                override fun setPreflightNote(note: String) {
                    preflightNote = note
                }

                override fun setCurrentRun(logFile: File, manifest: RunManifest) {
                    currentLog = logFile
                    currentManifest = manifest
                }

                override fun processStarted(process: Process) {
                    synchronized(stateLock) {
                        qemuProcess = process
                        activeVmId = config.id
                    }
                }

                override fun processCleared(process: Process) {
                    synchronized(stateLock) {
                        if (qemuProcess === process) qemuProcess = null
                        if (activeVmId == config.id) activeVmId = null
                    }
                }

                override fun succeeded(
                    process: Process,
                    client: QmpClient,
                    manifest: RunManifest,
                    logFile: File,
                    port: Int,
                ) {
                    qmp = client
                    val runningAt = manifest.runningAtEpochMs ?: System.currentTimeMillis()
                    _state.value = VmRuntimeState.Running(
                        vmId = config.id,
                        pid = pidOf(process),
                        startedAtEpochMs = runningAt,
                        vncPort = port,
                        logPath = logFile.absolutePath,
                    )
                    AgentFeed.event(
                        "attempt.running",
                        "run" to manifest.runId,
                        "platform" to "APPLE_T8030",
                        "pid" to pidOf(process),
                        "vncPort" to port,
                        "log" to logFile.absolutePath,
                    )
                    monitorJob = scope.launch { awaitExit(process, manifest, logFile) }
                    startHealthWatch(process)
                    startMetricsWatch(process, client)
                    watchdog.start(process, client, port, config.id, manifest.runId, pidOf(process))
                    startPerformanceScheduler(process, client)
                }

                override fun failed(vmId: String, message: String, hint: String?): LaunchOutcome =
                    this@VmSession.fail(vmId, message, hint)

                override fun appVersion(): String = this@VmSession.appVersion()

                override fun pidOf(process: Process): Int = this@VmSession.pidOf(process)

                override fun exitCodeOf(process: Process): Int = this@VmSession.exitCodeOf(process)

                override fun firstErrorLine(log: String): String? =
                    this@VmSession.firstErrorLine(log)

                override fun applePanicHint(log: String): String? =
                    this@VmSession.applePanicHint(log)

                override fun probeUnixSocket(path: File): String? =
                    LaunchChecks.probeUnixSocket(path)

                override fun pickVncPort(preferred: Int, allInterfaces: Boolean): Int =
                    LaunchChecks.pickVncPort(preferred, allInterfaces)
            },
        ).start(config, sessionId)

    private suspend fun awaitExit(process: Process, manifest: RunManifest, logFile: File) {
        val code = withContext(Dispatchers.IO) { process.waitFor() }
        timeline?.mark("进程退出", System.currentTimeMillis())
        // Identity check: a quick stop→start cycle may have installed a *new*
        // process and QMP client already. This coroutine only settles the run
        // it actually watched; the new session owns the shared fields now.
        val ownsSession = synchronized(stateLock) {
            if (qemuProcess !== process) {
                false
            } else {
                runCatching { qmp?.close() }
                runCatching { serialWatcher.stop() }
                runCatching { healthJob?.cancel() }
                runCatching { metricsJob?.cancel() }
                runCatching { watchdog.stop() }
                stopPerformanceScheduler()
                _metrics.value = null
                // 保留最后一次运行的诊断快照供 Exited 展示，但要标明进程已不在。
                _diag.update { it?.copy(processAlive = false) }
                qmp = null
                qemuProcess = null
                activeVmId = null
                true
            }
        }
        if (ownsSession) {
            // QEMU 意外退出也要停 swtpm：TPM 后端没人连了，留着只是占着状态锁。
            stopTpmSession()
            // VM 已经退出，但前台服务/唤醒锁不能等 UI 来收：Activity 被销毁时
            // collector 已经不在了，通知和 12h wakelock 会一直挂着。
            VmKeepAliveService.stop(appContext)
        }
        // 137（SIGKILL）不能只报「内存压力」——退出这一刻能拿到的旁证先收齐：
        // 剩余子进程数、可用内存/低内存、温控档位、子进程上限状态。QEMU 已经没了，
        // 所以子进程数是「剩下的同伴」，只会偏小，宁可漏判也不误判。
        val childCount = runCatching {
            dev.pocketvm.diagnostics.ChildProcess.countChildren(android.os.Process.myPid())
        }.getOrNull()
        val killEvidence = runCatching { ExitEvidence.collect(appContext, childCount) }.getOrNull()
        val hint = FailureHints.fromLog(
            LogTail.read(logFile, maxBytes = 16 * 1024, maxLines = 200),
            code,
            killEvidence,
        )
        // 「我用 ADB 提升过子进程上限」只是用户自述：一旦真怀疑被上限杀掉，就作废，
        // 下回还要重新确认，不许拿旧结论继续糊。
        if (killEvidence != null &&
            ExitEvidence.suspect(code, killEvidence) == KillSuspect.PHANTOM_CHILD_LIMIT
        ) {
            runCatching { ChildProcessLimit.setAdbConfirmed(appContext, false) }
        }
        // The manifest is this run's own record (unique runId), so it is always
        // written; the shared runtime state is only touched when we still own it.
        val stoppedByUser = stopRequested
        manifests.write(
            manifest.copy(
                finishedAtEpochMs = System.currentTimeMillis(),
                exitCode = code,
                outcome = when {
                    stoppedByUser -> RunManifest.Outcome.STOPPED_BY_USER
                    code == 0 -> RunManifest.Outcome.EXITED_OK
                    else -> RunManifest.Outcome.EXITED_ERROR
                },
                failureHint = hint,
            ),
        )
        AgentFeed.event(
            "run.exit",
            "vm" to manifest.vmId,
            "run" to manifest.runId,
            "exitCode" to code,
            "signal" to signalName(code),
            "stoppedByUser" to stoppedByUser,
            "deathCause" to DeathClassifier.classify(stoppedByUser, false, false, code).name,
            "killSuspect" to (killEvidence?.let { ExitEvidence.suspect(code, it)?.name } ?: "-"),
            "childProcesses" to (killEvidence?.childProcessCount ?: -1),
            "logBytes" to logFile.length(),
            "sawStall" to sawStall,
        )
        // iDroid #7：退出先按证据四分类（用户停止 / 宿主杀进程 / 客户机关机 / 未知），
        // 再把死因与日志归因合并成上屏文案；UNKNOWN 不额外加噪音（保持原有 hint）。
        val deathCause = DeathClassifier.classify(
            userRequestedStop = stoppedByUser,
            supervisorKilled = false,
            guestPowerdownSeen = false,
            exitCode = code,
        )
        val exitHint = when {
            stoppedByUser -> "已由用户停止"
            deathCause == DeathCause.UNKNOWN -> hint
            hint == null -> deathCause.label
            else -> "${deathCause.label}：$hint"
        }
        if (ownsSession) {
            _state.value = VmRuntimeState.Exited(
                vmId = manifest.vmId,
                exitCode = code,
                hint = exitHint,
                logPath = logFile.absolutePath,
            )
        }
    }

    /**
     * First line QEMU actually complained about.
     *
     * The program name is the *executable's basename*, which here is
     * `libqemu-system-aarch64.so` — matching on "qemu-system-aarch64:" silently
     * failed for every error. Match on the generic `<prog>: ` shape instead, and
     * fall back to the last non-blank line.
     */
    private fun firstErrorLine(log: String): String? {
        val lines = log.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val prefixed = lines.firstOrNull { line ->
            val colon = line.indexOf(": ")
            colon in 1..80 && (line.substring(0, colon).endsWith(".so") ||
                line.substring(0, colon).contains("qemu"))
        }
        return (prefixed ?: lines.last()).take(300)
    }

    /**
     * iOS 的启动失败通常在串口上：内核 panic 或 launchd 的 boot task failure，
     * 而 QEMU 自己以 0 退出。没有这一层，UI 只能显示「exit=0」。
     */
    private fun applePanicHint(log: String): String? {
        val lines = log.lines().map { it.trim() }.filter { it.isNotEmpty() }
        fun first(vararg needles: String): String? = lines.firstOrNull { line ->
            needles.any { line.contains(it, ignoreCase = true) }
        }

        // 先按「能给出具体动作」的特征匹配，再退回落原始 panic 行。
        first(
            "boot task failure: data-protection",
            "Boot task failed: data-protection",
            "exited due to exit(2)",
        )?.let { line ->
            return "$line\n→ 数据卷打不开：旧 restore 镜像与当前 Inferno 的 chip-id 补丁不兼容。" +
                "App 侧修不了，需按官方流程重新 restore（编辑页打开「恢复模式」+ companion idevicerestore，" +
                "随后打 InfernoFSPatcher）。若日志里同时出现 Gigalocker / xarts，也可能是还原没做完或磁盘损坏。"
        }
        first("Gigalocker", "init_data_protection")?.let { line ->
            return "$line\n→ /private/xarts 下的 Gigalocker 文件缺失，说明还原的第二阶段（数据迁移）没完成或系统盘损坏；" +
                "重新 restore，或用完整镜像覆盖 nvme.1。"
        }
        first("at24c-eeprom", "Backing file size")?.let { line ->
            return "$line\n→ sep_nvram 必须是精确 64 KiB。重启一次虚拟机会自动补零；" +
                "仍不行就在编辑页重新导入还原包。"
        }
        first("SEP Boot Failure", "SEP ROM timeout", "cannot find IOAESAccelerator")?.let { line ->
            return "$line\n→ SEP ROM / 固件不匹配，或只是启动期偶发。先重启几次；" +
                "持续失败则检查 AppleSEPROM-Cebu-B1 与 sep-firmware 是否来自 14.0b5 还原包。"
        }
        first("panic(")?.let { return it.take(300) }
        first("Boot task failed")?.let { return it.take(300) }
        first("Missing emulator branding")?.let { return it.take(300) }
        return null
    }

    private fun fail(vmId: String, message: String, hint: String? = null): LaunchOutcome {
        // 时间线先记下失败点，再让上屏文案指名「卡在「X」之后」——用户看到的
        // 不是一句孤立的报错，而是启动走到第几步才断的（iDroid #7）。
        val tl = timeline
        tl?.mark("失败", System.currentTimeMillis())
        val summary = tl?.failureSummary(message) ?: message
        _state.value = VmRuntimeState.Failed(vmId, summary, hint)
        return LaunchOutcome.Failed(summary, hint)
    }

    private fun deviceMemoryMb(): Long {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem / (1024 * 1024)
    }

    private fun appVersion(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    /**
     * Child PID for display only — and, more importantly, the key every reader
     * of `/proc/<pid>` (stat, statm, io) needs: the health probe and the
     * performance dashboard both bail out when this returns -1.
     *
     * `Process.pid()` may be missing or hidden on some ART versions, and the
     * reflective invoke also dies on JDK 16+ (module encapsulation), so the
     * last resort is a `/proc` scan: our direct child whose cmdline says qemu.
     * A failure here must never affect the launch, hence -1.
     */
    private fun pidOf(process: Process): Int {
        runCatching {
            val method = process.javaClass.methods
                .firstOrNull { it.name == "pid" && it.parameterCount == 0 }
            if (method != null) return (method.invoke(process) as Number).toInt()
        }
        var type: Class<*>? = process.javaClass
        while (type != null) {
            runCatching {
                val field = type!!.getDeclaredField("pid").apply { isAccessible = true }
                return field.getInt(process)
            }
            type = type.superclass
        }
        return dev.pocketvm.diagnostics.ChildProcess.findChildPid(
            parentPid = android.os.Process.myPid(),
        )
    }

    private fun exitCodeOf(process: Process): Int = runCatching {
        if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else -1
    }.getOrDefault(-1)

    /**
     * A process killed by a signal reports 128 + signo. Printing the name turns
     * "exit=132" into "SIGILL", which is the difference between "a parameter was
     * rejected" and "the emulator executed an illegal instruction".
     */
    private fun signalName(code: Int): String? = when (code) {
        129 -> "SIGHUP"
        130 -> "SIGINT"
        131 -> "SIGQUIT"
        132 -> "SIGILL"
        133 -> "SIGTRAP"
        134 -> "SIGABRT"
        135 -> "SIGBUS"
        136 -> "SIGFPE"
        137 -> "SIGKILL"
        139 -> "SIGSEGV"
        141 -> "SIGPIPE"
        143 -> "SIGTERM"
        else -> null
    }

    private companion object {
        /** Must exceed the floor in [ProcessHealth.stalled] or no verdict is ever reached. */
        const val HEALTH_INTERVAL_MS = 10_000L

        /** Dashboard cadence: one second is responsive without burning a core itself. */
        const val METRICS_INTERVAL_MS = 1_000L

        /** 诊断事件在内存里保留的条数（T6 看板默认展开上限）。 */
        const val DIAG_EVENT_LIMIT = 20
    }
}
