package dev.pocketvm.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.pocketvm.core.config.ConfigValidator
import dev.pocketvm.core.config.ValidationInput
import dev.pocketvm.core.model.BootStage
import dev.pocketvm.core.model.CdTransport
import dev.pocketvm.core.model.LaunchProfile
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VmPlatform
import dev.pocketvm.core.model.VmRuntimeState
import dev.pocketvm.core.model.VncAccess
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.DiagContract
import dev.pocketvm.diagnostics.DiagEvent
import dev.pocketvm.diagnostics.DiagSnapshot
import dev.pocketvm.diagnostics.DiagnosticsExporter
import dev.pocketvm.diagnostics.LogTail
import dev.pocketvm.diagnostics.LogTailReader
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
import dev.pocketvm.storage.AppleAssets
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
    private val serialWatcher = SerialRescueWatcher(scope) { publishStage(it) }
    private val liveSnapshots = LiveSnapshotController { qmp }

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

    fun isRunning(): Boolean = qemuProcess?.isAlive == true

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
        // 新一次运行必须丢弃上一次的看门狗快照/事件，避免跨运行混用。
        _diag.value = null
        _diagEvents.value = emptyList()
        // iOS 机型是完全不同的一条链路：没有 UEFI / qcow2 / ISO，走 Inferno 的
        // t8030 机器。分支放在这里而不是拆成两个入口，是为了让「同时只能跑一台」
        // 与状态机、QMP、监控、停止逻辑全部共用。
        if (config.platform == VmPlatform.APPLE_T8030) return@withLock startApple(config, sessionId)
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
        val notes = mutableListOf<String>()
        val probe = withContext(Dispatchers.IO) { environment.resolve(layout) }
        environmentSummary = buildString {
            appendLine("nativeLibraryDir=${appContext.applicationInfo.nativeLibraryDir}")
            appendLine("systemBinary=${probe.systemBinary?.file?.absolutePath} version=${probe.systemBinary?.version}")
            appendLine("imageBinary=${probe.imageBinary?.file?.absolutePath} diagnostic=${probe.imageBinary?.diagnostic}")
            appendLine("staticExecProbe=${probe.staticExecOk}")
            appendLine("device=${DeviceInfo.vendor()} ${Build.MODEL} soc=${DeviceInfo.socLabel()} abi=${DeviceInfo.abi()}")
            appendLine("pageSizeKb=${DeviceInfo.pageSizeKb()} totalMemMb=${deviceMemoryMb()}")
            appendLine("launchMode=${config.launchMode}")
            probe.abortReason?.let { appendLine("abortReason=$it") }
        }

        AgentFeed.event(
            "probe",
            "binary" to probe.systemBinary?.file?.absolutePath,
            "version" to probe.systemBinary?.version,
            "origin" to probe.systemBinary?.origin,
            "executable" to probe.systemBinary?.executable,
            "qemuImg" to probe.imageBinary?.file?.absolutePath,
            "staticExec" to probe.staticExecOk,
            "ready" to probe.ready,
            "abortReason" to probe.abortReason,
        )

        val vmDir = layout.vmDir(config.id)
        val disk = layout.diskFile(config.id)
        val vars = layout.varsFile(config.id)
        val iso = config.isoPath?.let(::File)

        // 1. Validate before touching the filesystem.
        val validation = validator.validate(
            ValidationInput(
                config = config,
                firmwareCode = firmwareManager.resolve(config),
                firmwareVars = vars,
                isoFile = iso,
                diskParentWritable = vmDir.exists() && vmDir.canWrite(),
                deviceMemoryMb = deviceMemoryMb(),
                freeSpaceBytes = layout.freeSpaceBytes(),
                qemuAvailable = probe.ready,
                qemuDetail = probe.abortReason,
            ),
        )
        AgentFeed.event(
            "validation",
            "errors" to validation.errors.map { it.code },
            "warnings" to validation.warnings.map { it.code },
        )
        if (validation.hasErrors) {
            val first = validation.errors.first()
            _state.value = VmRuntimeState.Failed(config.id, first.message, probe.abortReason)
            AgentFeed.event(
                "session.rejected",
                "vm" to config.id,
                "code" to first.code,
                "message" to first.message,
            )
            return@withLock LaunchOutcome.Rejected(validation)
        }

        val binary = probe.usable
            ?: return@withLock LaunchOutcome.Failed("未找到可执行的 QEMU。", probe.abortReason)

        // When booting from CD, start with a clean UEFI variable store. A previously
        // installed OS (e.g. Windows) leaves its BootOrder — "Windows Boot Manager"
        // etc. — persisted in vars.fd, which then outranks the freshly mounted CD
        // even though the CD carries bootindex=1. Resetting vars makes the firmware
        // re-enumerate and puts the CD first, so selecting an ISO actually boots it.
        // When no ISO is attached (boot from the virtual disk), vars is left intact.
        if (config.bootFromCd && iso != null && vars.exists()) {
            if (runCatching { vars.delete() }.isSuccess) {
                notes += "已从 CD 启动：重置 UEFI 变量存储，使新挂的 ISO 优先于磁盘上已安装的系统"
            }
        }

        _state.value = VmRuntimeState.Preparing(config.id, "准备 UEFI 固件")
        val firmware = when (val result = withContext(Dispatchers.IO) { firmwareManager.prepare(config, vars) }) {
            is FirmwareResult.Failure -> return@withLock fail(config.id, result.message)
            is FirmwareResult.Ready -> {
                result.note?.let { notes += it }
                result.files
            }
        }
        AgentFeed.event(
            "firmware",
            "code" to firmware.codePath,
            "codeBytes" to File(firmware.codePath).length(),
            "vars" to firmware.varsPath,
            "varsBytes" to File(firmware.varsPath).length(),
        )

        _state.value = VmRuntimeState.Preparing(config.id, "准备虚拟磁盘")
        val diskReady = when (val result = withContext(Dispatchers.IO) { diskProvisioner.ensure(config, disk) }) {
            is DiskResult.Failure -> return@withLock fail(config.id, result.message)
            is DiskResult.Ready -> result
        }
        AgentFeed.event(
            "disk",
            "path" to diskReady.file.absolutePath,
            "format" to diskReady.format,
            "created" to diskReady.created,
            "usedBytes" to diskReady.file.length(),
        )

        // A previous session that died (killed by Android, crash, power loss) can
        // leave a qcow2 with leaked or inconsistent metadata. Booting on top of
        // that is how a repairable image becomes an unrecoverable one.
        val unclean = withContext(Dispatchers.IO) {
            !diskReady.created && lastRunWasUnclean(config.id)
        }
        if (unclean) {
            _state.value = VmRuntimeState.Preparing(config.id, "检查虚拟磁盘一致性")
            val check = withContext(Dispatchers.IO) { diskProvisioner.check(diskReady.file) }
            AgentFeed.event("disk.check", "outcome" to check.outcome, "detail" to check.detail)
            when (check.outcome) {
                CheckOutcome.CLEAN -> notes += "上次异常退出，磁盘检查通过"
                CheckOutcome.REPAIRED -> notes += "上次异常退出，已修复磁盘元数据：${check.detail.orEmpty()}"
                CheckOutcome.SKIPPED -> notes += "上次异常退出，${check.detail ?: "未做磁盘检查"}"
                CheckOutcome.BROKEN -> return@withLock fail(
                    config.id,
                    "虚拟磁盘一致性检查失败，已阻止启动以免进一步损坏。",
                    check.detail,
                )
            }
        }

        // QEMU needs its runtime data (keymaps + pc-bios ROMs) or VNC keystrokes
        // are dropped and virtio-net cannot initialise.
        val dataDir = withContext(Dispatchers.IO) { QemuAssets.ensureSharedData(appContext, layout) }
            ?.absolutePath
            ?: environment.dataDir(layout)
        val romPresent = dataDir?.let { File(it, "efi-virtio.rom").isFile } == true
        if (!romPresent) {
            notes += "缺少 efi-virtio.rom，本次启动已禁用网卡"
        }
        environmentSummary = (environmentSummary ?: "") +
            "qemuShare=$dataDir romPresent=$romPresent\n"

        // Control channel and file access are profile-independent: check once.
        val socket = layout.qmpSocket(config.id).also { it.delete() }

        // Serial console (firmware + guest output + 交互式控制台). 只要串口恢复
        // 开着就挂 unix socket：除了 UEFI Shell 自愈，还供控制台的串口终端读写。
        // 对 Windows 无副作用（客户机不往串口写）；Linux 用 console=ttyAMA0 即可用。
        val serialSocketPath = if (config.serialRecovery) {
            layout.serialSocket(config.id).also { it.delete() }.absolutePath
        } else {
            null
        }

        // Emulated storage is FUSE, which cannot host unix sockets. If the path
        // is wrong, QEMU exits 1 with a bare "Failed to bind socket: Permission
        // denied" that looks like an exec-permission problem. Catch it here.
        val socketProblem = withContext(Dispatchers.IO) { probeUnixSocket(socket) }
        if (socketProblem != null) {
            return@withLock fail(
                config.id,
                "无法创建 QMP 控制套接字：${socket.absolutePath}",
                socketProblem,
            )
        }

        // Open every file QEMU is about to open. Without this, a permission
        // problem on emulated storage surfaces as QEMU "exit=1" with a message
        // that looks like an execution-layer bug.
        val fileProblem = withContext(Dispatchers.IO) {
            when {
                !diskReady.file.isFile ->
                    "虚拟磁盘不存在：${diskReady.file.absolutePath}"
                else -> writableProblem(diskReady.file, "虚拟磁盘")
                    ?: writableProblem(vars, "UEFI 变量存储")
                    ?: iso?.let { file ->
                        if (!file.isFile) "ISO 不存在：${file.absolutePath}"
                        else readableProblem(file, "ISO")
                    }
                    ?: readableProblem(File(firmware.codePath), "UEFI 固件")
            }
        }
        if (fileProblem != null) {
            return@withLock fail(config.id, fileProblem, "路径位于外部存储时，请确认应用仍有存储访问权限。")
        }

        // TPM（阶段 2）：默认关闭（TPM_ENABLED_BY_DEFAULT）。启用时先起 swtpm、
        // 拿到控制 socket 再进降级阶梯；swtpm 起不来则整个启动失败，QEMU 绝不启动。
        var tpmSocketPath: String? = null
        if (TPM_ENABLED_BY_DEFAULT) {
            _state.value = VmRuntimeState.Preparing(config.id, "启动 TPM（swtpm）")
            val session = try {
                withContext(Dispatchers.IO) { tpmManager.recover(config.id) }
                withContext(Dispatchers.IO) { tpmManager.start(config.id) }
            } catch (t: Throwable) {
                AgentFeed.event("tpm.start_failed", "vm" to config.id, "error" to t.toString())
                return@withLock fail(
                    config.id,
                    "TPM 启动失败：${t.message}",
                    "swtpm 未就绪，QEMU 未启动；详见 vms/${config.id}/tpm/swtpm.log。",
                )
            }
            synchronized(stateLock) { tpmSession = session }
            tpmSocketPath = session.socketPath
            AgentFeed.event("tpm.ready", "vm" to config.id, "socket" to session.socketPath)
            notes += "TPM 2.0 已启用（swtpm）"
        }

        // A busy VNC port fails every profile identically, which looks exactly
        // like "the emulator cannot start". Pick a free one and carry it through
        // the whole launch so the manifest and UI tell the truth.
        val effectivePort = withContext(Dispatchers.IO) {
            pickVncPort(config.vncPort, allInterfaces = config.vncAccess == VncAccess.LAN)
        }
        if (effectivePort != config.vncPort) {
            notes += "VNC 端口 ${config.vncPort} 被占用，本次改用 $effectivePort"
        }

        // Extract the El Torito EFI boot image and attach it as its own disk:
        // firmware then boots a plain FAT image instead of having to read the
        // whole ISO (which some edk2 builds over USB mass storage cannot do).
        //
        // This is also the one variable that differs from the build that reached
        // the firmware prompt, so it is allowed to be dropped at runtime: if an
        // attempt dies with it attached, the same profile is retried without it.
        var bootImage = if (config.useBootImage && config.bootFromCd && iso != null) {
            withContext(Dispatchers.IO) { IsoBootImage.ensure(iso, layout.imagesDir) }
        } else {
            null
        }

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
                binary = binary,
                firmware = firmware,
                disk = diskReady,
                iso = iso,
                dataDir = dataDir,
                romPresent = romPresent,
                vncPort = effectivePort,
                socket = socket,
                serialSocketPath = serialSocketPath,
                tpmSocketPath = tpmSocketPath,
                enableTpm = TPM_ENABLED_BY_DEFAULT,
                bootImage = bootImage,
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
                }

                override fun healthy(attempt: HealthyAttempt) {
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
                    )
                    if (config.bootFromCd) {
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
                    socket.delete()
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
            val active = qemuProcess ?: return@withLock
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

    /** 串口终端是否已连上（QEMU 侧 socket 建立且 watcher 持有输出流）。 */
    fun isSerialConnected(): Boolean = serialWatcher.isConnected()

    /**
     * 控制台串口输入：直接写进客户机串口（Linux console=ttyAMA0 可用；
     * Windows 默认不消费串口，需自行开 EMS）。返回 false 表示串口未连接。
     */
    fun serialSend(text: String): Boolean = serialWatcher.send(text)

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

    fun exportDiagnostics(vmId: String, config: VmConfig? = null): Result<File> =
        diagnostics.export(vmId, environmentSummary, config)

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

    /**
     * iPhone 11（t8030）的启动路径。
     *
     * 与 UEFI 链路共用状态机、QMP、监控和停止逻辑，但不做任何存储置备：
     * kernelcache / SEP / NVMe 镜像全部由用户导入（见 [AppleAssets]），
     * App 只做校验、拼参数、拉起进程。
     */
    private suspend fun startApple(config: VmConfig, sessionId: String): LaunchOutcome {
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
        stopRequested = false
        preflightNote = null
        bootStage = BootStage.FIRMWARE
        val vmDir = layout.vmDir(config.id)

        _state.value = VmRuntimeState.Preparing(config.id, "探测 iOS 执行层")
        val binary = withContext(Dispatchers.IO) { environment.resolveInferno(layout) }
            ?: return fail(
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

        _state.value = VmRuntimeState.Preparing(config.id, "检查 iOS 资源")
        // 旧版导入 / 手工拷进来的 sep_nvram 只有 2 KiB，Inferno 的 at24c-eeprom
        // 要求精确 64 KiB；启动前先自愈，避免用户被迫重新导入 24 GB 还原包。
        val repairNote = withContext(Dispatchers.IO) { AppleAssets.repair(layout, config.id) }
        if (repairNote != null) {
            preflightNote = repairNote
            AgentFeed.event("apple.repair", "vm" to config.id, "note" to repairNote)
        }
        val assetProblems = withContext(Dispatchers.IO) { AppleAssets.validate(layout, config.id) }
        if (assetProblems.isNotEmpty()) {
            return fail(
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
            return fail(
                config.id,
                "恢复模式需要还原 ramdisk（${AppleAssets.RESTORE_RAMDISK}），但没有找到。",
                "在编辑页重新导入还原包 zip；新版 App 会把还原 ramdisk 一并收进 apple/ 目录。",
            )
        }
        val usbArg = config.extraArgs.firstOrNull { it.startsWith(AppleRestore.USB_PREFIX) }
        val usb = usbArg?.let { AppleRestore.parseUsb(it) }
        if (usbArg != null && usb == null) {
            return fail(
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
            ?: return fail(
                config.id,
                "缺少 iOS 的显示资源（开机图 / keymaps）。",
                "assets/qemu-ios 未能解压到应用目录，请清除应用数据后重试。",
            )

        val effectivePort = withContext(Dispatchers.IO) { pickVncPort(config.vncPort, allInterfaces = false) }
        val socket = layout.qmpSocket(config.id).also { it.delete() }
        val socketProblem = withContext(Dispatchers.IO) { probeUnixSocket(socket) }
        if (socketProblem != null) {
            return fail(config.id, "无法创建 QMP 控制套接字：${socket.absolutePath}", socketProblem)
        }

        val runId = UUID.randomUUID().toString().take(8)
        val logFile = layout.logFile(config.id, runId).also { it.parentFile?.mkdirs() }
        currentLog = logFile

        val argv = appleCommandBuilder.build(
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
            appVersion = appVersion(),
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
        currentManifest = manifest
        manifests.write(manifest)
        AgentFeed.event(
            "attempt.start",
            "session" to sessionId,
            "run" to runId,
            "platform" to "APPLE_T8030",
            "argv" to argv.joinToString(" "),
        )

        _state.value = VmRuntimeState.Preparing(config.id, "启动 iOS 虚拟机")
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
            return fail(config.id, "无法启动 iOS 执行层：${t.message}", t.message)
        }
        synchronized(stateLock) {
            qemuProcess = launched
            activeVmId = config.id
        }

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
            val code = exitCodeOf(launched)
            runCatching { launched.destroyForcibly() }
            client.close()
            socket.delete()
            synchronized(stateLock) {
                qemuProcess = null
                activeVmId = null
            }
            val logText = LogTail.read(logFile, maxBytes = 32 * 1024, maxLines = 400)
            // iOS 的失败很少是 QEMU 自己报错：内核 panic 在串口上，QEMU 以 0 退出。
            // 优先把 panic 那一行拿出来，否则用户只会看到 exit=0。
            val panic = applePanicHint(logText)
            val detail = panic ?: firstErrorLine(logText)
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
            return fail(
                config.id,
                "iOS 执行层启动后退出（exit=$code）。" + (panic?.let { "\n$it" } ?: ""),
                panic ?: detail ?: "查看运行日志；t8030 机型初始化需要 10–30 秒。",
            )
        }

        qmp = client
        val runningAt = System.currentTimeMillis()
        val runningManifest = manifest.copy(
            outcome = RunManifest.Outcome.RUNNING,
            qmpConfirmedAtEpochMs = qmpConfirmedAt,
            runningAtEpochMs = runningAt,
        )
        manifests.write(runningManifest)
        _state.value = VmRuntimeState.Running(
            vmId = config.id,
            pid = pidOf(launched),
            startedAtEpochMs = runningAt,
            vncPort = effectivePort,
            logPath = logFile.absolutePath,
        )
        AgentFeed.event(
            "attempt.running",
            "run" to runId,
            "platform" to "APPLE_T8030",
            "pid" to pidOf(launched),
            "vncPort" to effectivePort,
            "log" to logFile.absolutePath,
        )
        monitorJob = scope.launch { awaitExit(launched, runningManifest, logFile) }
        startHealthWatch(launched)
        startMetricsWatch(launched, client)
        watchdog.start(launched, client, effectivePort, config.id, runId, pidOf(launched))
        startPerformanceScheduler(launched, client)
        return LaunchOutcome.Started(
            LaunchProfile.STANDARD,
            emptyList(),
            effectivePort,
            profileChanged = false,
        )
    }

    private suspend fun awaitExit(process: Process, manifest: RunManifest, logFile: File) {
        val code = withContext(Dispatchers.IO) { process.waitFor() }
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
        val hint = FailureHints.fromLog(
            LogTail.read(logFile, maxBytes = 16 * 1024, maxLines = 200),
            code,
        )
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
            "logBytes" to logFile.length(),
            "sawStall" to sawStall,
        )
        if (ownsSession) {
            _state.value = VmRuntimeState.Exited(
                vmId = manifest.vmId,
                exitCode = code,
                hint = if (stoppedByUser) "已由用户停止" else hint,
                logPath = logFile.absolutePath,
            )
        }
    }

    private fun readableProblem(file: File, label: String): String? = try {
        java.io.FileInputStream(file).use { it.read() }
        null
    } catch (t: Throwable) {
        "$label 不可读：${file.absolutePath}（${t.javaClass.simpleName}: ${t.message}）"
    }

    private fun writableProblem(file: File, label: String): String? = try {
        java.io.RandomAccessFile(file, "rw").use { }
        null
    } catch (t: Throwable) {
        "$label 不可写：${file.absolutePath}（${t.javaClass.simpleName}: ${t.message}）"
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

    /**
     * Probes whether [preferred] can be bound, then scans 5900-5999. A busy port
     * would fail *every* profile identically, which is indistinguishable from
     * "the emulator cannot start" — and the user has no way to know why.
     */
    private fun pickVncPort(preferred: Int, allInterfaces: Boolean): Int {
        val isFree: (Int) -> Boolean = { port ->
            try {
                val address = if (allInterfaces) null else java.net.InetAddress.getLoopbackAddress()
                java.net.ServerSocket(port, 1, address).close()
                true
            } catch (t: Throwable) {
                false
            }
        }
        return VncPortAllocator.pick(preferred, isFree)
    }

    /** @return null when a unix socket can be bound at [path], else the reason. */
    private fun probeUnixSocket(path: File): String? {
        var socket: android.net.LocalSocket? = null
        return try {
            path.parentFile?.mkdirs()
            path.delete()
            socket = android.net.LocalSocket().apply {
                // bind() is what creates the socket inode; on FUSE this is the
                // call that fails with EACCES. Listening is not required to prove
                // the path is usable, and LocalSocket has no public listen().
                bind(
                    android.net.LocalSocketAddress(
                        path.absolutePath,
                        android.net.LocalSocketAddress.Namespace.FILESYSTEM,
                    ),
                )
            }
            null
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}（该路径所在文件系统不支持 Unix socket）"
        } finally {
            runCatching { socket?.close() }
            path.delete()
        }
    }

    /**
     * The last run's manifest is the only durable evidence of how it ended.
     * RUNNING/STARTING means the process vanished without [awaitExit] running
     * (app killed, device rebooted); EXITED_ERROR means QEMU died on its own.
     */
    private fun lastRunWasUnclean(vmId: String): Boolean = when (manifests.latest(vmId)?.outcome) {
        RunManifest.Outcome.STARTING,
        RunManifest.Outcome.RUNNING,
        RunManifest.Outcome.EXITED_ERROR,
        -> true
        else -> false
    }

    private fun fail(vmId: String, message: String, hint: String? = null): LaunchOutcome {
        _state.value = VmRuntimeState.Failed(vmId, message, hint)
        return LaunchOutcome.Failed(message, hint)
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
        /**
         * TPM 默认关闭：edk2 的 TCG2 审计是阶段 4，没做完之前不默认开启；
         * Room 加列 + 设置页开关是后续事，不要顺手做 Room migration。
         * VmSession 传 enableTpm 时用这个常量，别在调用处写死 true/false。
         */
        const val TPM_ENABLED_BY_DEFAULT = false

        /** Must exceed the floor in [ProcessHealth.stalled] or no verdict is ever reached. */
        const val HEALTH_INTERVAL_MS = 10_000L

        /** Dashboard cadence: one second is responsive without burning a core itself. */
        const val METRICS_INTERVAL_MS = 1_000L

        /** 诊断事件在内存里保留的条数（T6 看板默认展开上限）。 */
        const val DIAG_EVENT_LIMIT = 20
    }
}
