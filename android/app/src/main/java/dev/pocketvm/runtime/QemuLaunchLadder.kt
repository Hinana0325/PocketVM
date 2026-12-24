package dev.pocketvm.runtime

import dev.pocketvm.core.model.CdTransport
import dev.pocketvm.core.model.LaunchProfile
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.LogTail
import dev.pocketvm.diagnostics.RunManifestStore
import dev.pocketvm.storage.DiskResult
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 降级阶梯启动所需的所有已准备资源；不包含 VmSession 的生命周期状态。 */
internal data class QemuLaunchRequest(
    val config: VmConfig,
    val sessionId: String,
    val vmDir: File,
    val binary: QemuBinary,
    val firmware: FirmwareFiles,
    val disk: DiskResult.Ready,
    val iso: File?,
    val dataDir: String?,
    val romPresent: Boolean,
    val vncPort: Int,
    val socket: File,
    val serialSocketPath: String?,
    val tpmSocketPath: String?,
    val enableTpm: Boolean,
    val bootImage: File?,
    /** Windows 安装盘自动应答盘（autounattend.xml 的 FAT12 镜像），见 [WindowsUnattend]。 */
    val unattendImage: File?,
    val notes: MutableList<String>,
)

/** 成功 attempt 的运行期交接信息，由 VmSession 的 hook 接上监控与串口。 */
internal data class HealthyAttempt(
    val process: Process,
    val client: QmpClient,
    val runId: String,
    val logFile: File,
    val manifest: RunManifest,
    val profile: LaunchProfile,
    val vncPort: Int,
    val serialSocketPath: String?,
    val startedAtEpochMs: Long,
    val notes: List<String>,
)

/**
 * 启动阶梯与 VmSession 生命周期之间的接线口。
 *
 * 阶梯只做「准备 attempt → fork → QMP 健康窗口 → 成功/失败判定」；进程字段、
 * StateFlow、监控 job 与串口 watcher 仍由 VmSession 持有，避免把状态机搬进
 * 一个需要反向依赖 session 的类。
 */
internal interface QemuLaunchHooks {
    fun preparing(label: String)
    fun currentAttempt(logFile: File, manifest: RunManifest)
    fun processStarted(process: Process)
    fun healthy(attempt: HealthyAttempt)
    fun attemptFailed(process: Process, client: QmpClient)
    fun ladderFailed(summary: String, hint: String?, cdTransport: CdTransport)
    fun fail(message: String, hint: String? = null): LaunchOutcome
}

/**
 * 降级阶梯执行器：STANDARD → COMPAT → MINIMAL，一次失败换下一个档位。
 *
 * 只允许在阶梯里改 TCG/CPU/可选设备；磁盘控制器、内存、vCPU 数一律不动，
 * 否则已装好的 Windows 会无法启动。CD 总线与 USB 输入各自有独立降级，
 * 引导镜像失败时先在同一档重试一次不带镜像。
 */
internal class QemuLaunchLadder(
    private val commandBuilder: QemuCommandBuilder,
    private val manifests: RunManifestStore,
    private val environment: QemuEnvironment,
    private val layout: VmStorageLayout,
    private val appVersion: () -> String,
    private val pidOf: (Process) -> Int,
    private val exitCodeOf: (Process) -> Int,
    private val firstErrorLine: (String) -> String?,
    private val signalName: (Int) -> String?,
) {

    suspend fun run(request: QemuLaunchRequest, hooks: QemuLaunchHooks): LaunchOutcome {
        val config = request.config
        val binary = request.binary
        val firmware = request.firmware
        val diskReady = request.disk
        val iso = request.iso
        val dataDir = request.dataDir
        val romPresent = request.romPresent
        val effectivePort = request.vncPort
        val socket = request.socket
        val serialSocketPath = request.serialSocketPath
        val tpmSocketPath = request.tpmSocketPath
        val vmDir = request.vmDir
        val notes = request.notes

        // Fallback ladder: 标准 → 兼容 → 最小 (or a single profile when the user
        // pinned one). Each attempt gets its own log and manifest, so a failed
        // profile does not erase the evidence of why it failed.
        val ladder = LaunchProfile.ladder(config.launchMode)
        val failedAttempts = mutableListOf<String>()
        var lastHint: String? = null
        var representativeDetail: String? = null
        var bootImage = request.bootImage
        var bootImageDropped = false
        var configFatal = false
        // CD transport is a boot-or-not decision (see CdTransport), so it gets its
        // own fallback rung: AUTO starts on USB and drops to virtio-scsi if the
        // USB stack kills QEMU.
        var cdTransport = when {
            config.usbDisabled -> CdTransport.VIRTIO_SCSI
            config.cdTransport == CdTransport.AUTO -> CdTransport.USB
            else -> config.cdTransport
        }
        var cdTransportDowngraded = false
        // The CD downgrade keeps USB input. Measured on the Xiaomi 14 Pro
        // (2026-10-25): with the CD moved to virtio-scsi + AHCI, usb-kbd on xHCI
        // still moved GRUB's highlight over RFB and QEMU survived the guest's USB
        // enumeration, while virtio-keyboard-pci dropped every key. Only when the
        // same profile dies again with USB input attached is the input bus worth
        // dropping. usbDisabled 从一开始就不带任何 USB 设备。
        var usbInput = config.usbInput && !config.usbDisabled
        var usbInputDowngraded = false

        var index = 0
        while (index < ladder.size) {
            val profile = ladder[index]
            hooks.preparing(
                when {
                    bootImageDropped -> "重试${profile.label}（不带引导镜像）"
                    index == 0 -> "启动 QEMU（${profile.label}）"
                    else -> "尝试${profile.label}模式"
                },
            )

            val runId = UUID.randomUUID().toString().take(8)
            val logFile = layout.logFile(config.id, runId).also { it.parentFile?.mkdirs() }
            socket.delete()
            layout.serialSocket(config.id).delete()
            // Serial is only useful when a CD is actually attached — the no-media
            // rung has nothing for the shell recovery to boot. 0.9.2 computed this
            // path once, before the ladder, and ignored dropMedia.
            val attemptSerial = serialSocketPath?.takeUnless { profile.dropMedia }

            val argv = commandBuilder.build(
                LaunchRequest(
                    executable = binary.file.absolutePath,
                    firmware = firmware,
                    diskPath = diskReady.file.absolutePath,
                    diskFormat = diskReady.format,
                    isoPath = iso?.absolutePath,
                    driverIsoPath = config.driverIsoPath,
                    portForwards = config.portForwards,
                    cpuCores = config.cpuCores,
                    memoryMb = config.memoryMb,
                    vncPort = effectivePort,
                    vncBindAddress = if (config.vncAccess == dev.pocketvm.core.model.VncAccess.LAN) {
                        "0.0.0.0"
                    } else {
                        "127.0.0.1"
                    },
                    vncPasswordProtected = !config.vncPassword.isNullOrBlank(),
                    qmpSocketPath = socket.absolutePath,
                    bootFromCd = config.bootFromCd,
                    vmName = config.name,
                    storageController = config.storageController,
                    cdTransport = cdTransport,
                    usbInput = usbInput,
                    usbDisabled = config.usbDisabled,
                    displayDevice = config.displayDevice,
                    cpuModel = config.cpuModel,
                    rng = config.rng,
                    profile = profile,
                    bootImagePath = bootImage?.absolutePath,
                    // A missing option ROM must not block the VM itself.
                    enableNet = if (romPresent) config.enableNet else false,
                    dataDir = dataDir,
                    serialSocketPath = attemptSerial,
                    extraArgs = config.extraArgs,
                    // TPM 按虚拟机开关（config.enableTpm，默认关）；启用时 socket 已在
                    // 降级阶梯之前拿到，见 startLocked 开头的 TPM 段。
                    enableTpm = request.enableTpm,
                    tpmSocketPath = tpmSocketPath,
                    unattendImagePath = request.unattendImage?.absolutePath,
                ),
            )

            // 大小核调度：TCG 的 vCPU 线程限制在性能核上（taskset），小核留给 UI。
            // taskset 不可用、CPU 同频或频率读不到时，原样启动。
            val affinity = CpuTopology.read()
            val taskset = CpuTopology.tasksetPath()
            val affinityMask = affinity.maskHex?.takeIf { taskset != null }
            val launchArgv = if (affinityMask != null) listOf(taskset!!, affinityMask) + argv else argv

            val manifest = RunManifest(
                runId = runId,
                vmId = config.id,
                vmName = config.name,
                appVersion = appVersion(),
                startedAtEpochMs = System.currentTimeMillis(),
                executablePath = binary.file.absolutePath,
                executableVersion = binary.version,
                argv = launchArgv,
                firmwareCodePath = firmware.codePath,
                firmwareVarsPath = firmware.varsPath,
                diskPath = diskReady.file.absolutePath,
                diskFormat = diskReady.format,
                isoPath = iso?.absolutePath,
                vncPort = effectivePort,
                vncBindAddress = if (config.vncAccess == dev.pocketvm.core.model.VncAccess.LAN) {
                    "0.0.0.0"
                } else {
                    "127.0.0.1"
                },
                vncPasswordProtected = !config.vncPassword.isNullOrBlank(),
                qmpSocketPath = socket.absolutePath,
                logPath = logFile.absolutePath,
                profile = profile.name,
                attempt = index + 1,
                sessionId = request.sessionId,
                cdTransport = cdTransport.name,
                usbInput = usbInput,
                serialEnabled = attemptSerial != null,
            )
            hooks.currentAttempt(logFile, manifest)
            manifests.write(manifest)
            AgentFeed.event(
                "attempt.start",
                "session" to request.sessionId,
                "run" to runId,
                "profile" to profile.name,
                "attempt" to index + 1,
                "bootImage" to (bootImage != null),
                "serial" to (attemptSerial != null),
                "media" to (iso != null && !profile.dropMedia),
                // The full argv, because on a device the only other way to get it
                // is reading /proc/<pid>/cmdline — and by then the process that
                // had it is usually already gone.
                "argv" to launchArgv.joinToString(" "),
                "affinity" to (affinityMask ?: "off"),
            )

            fun startQemu(args: List<String>) = ProcessBuilder(args)
                .directory(vmDir)
                .redirectErrorStream(true)
                .redirectOutput(logFile)
                .apply { environment().putAll(environment.childEnvironment(layout)) }
                .start()

            val launched = try {
                try {
                    startQemu(launchArgv)
                } catch (t: Throwable) {
                    if (affinityMask == null) throw t
                    // taskset 被 SELinux/ROM 拒绝时不能把整次启动判死，退回不绑核。
                    AgentFeed.event("launch.affinity_failed", "error" to t.toString())
                    startQemu(argv)
                }
            } catch (t: Throwable) {
                manifests.write(
                    manifest.copy(
                        finishedAtEpochMs = System.currentTimeMillis(),
                        outcome = RunManifest.Outcome.LAUNCH_FAILED,
                        failureHint = t.message,
                    ),
                )
                // Exec failure (EACCES, ENOEXEC) will not be fixed by a smaller
                // tb-size; stop the ladder instead of retrying it three times.
                return hooks.fail("无法启动 QEMU：${t.message}", t.message)
            }

            hooks.processStarted(launched)

            // "Process alive" is not proof of a working VM: QEMU can abort during
            // machine init, and it also takes a moment to die. connect() gives up
            // as soon as the child is gone instead of waiting out the timeout.
            val client = QmpClient(socket.absolutePath)
            val confirmed = withContext(Dispatchers.IO) {
                client.connect(totalWaitMs = 20_000) { launched.isAlive }
            }
            // QMP 握手成功是控制面可用的最早证据；失败 attempt 也要留下这个时刻。
            val qmpConfirmedAt = if (confirmed) System.currentTimeMillis() else null
            // The QMP greeting is sent while chardevs initialise, *before* machine
            // init finishes. A bad device or pflash image can therefore survive
            // the handshake and die a moment later — requiring a short stability
            // window before this profile is declared good.
            var healthy = confirmed && launched.isAlive
            if (healthy) {
                healthy = withContext(Dispatchers.IO) {
                    !launched.waitFor(2_500, TimeUnit.MILLISECONDS) && launched.isAlive
                }
            }
            AgentFeed.event(
                "attempt.qmp",
                "run" to runId,
                "confirmed" to confirmed,
                "alive" to launched.isAlive,
                "healthy" to healthy,
            )
            if (healthy) {
                // Arm the password before announcing "running": with password=on
                // and no key set every client is rejected, so the window must be
                // as short as possible and is never observable by the UI.
                val passwordOk = config.vncPassword?.takeIf { it.isNotBlank() }?.let { password ->
                    withContext(Dispatchers.IO) { client.setVncPassword(password) }
                } ?: true
                if (!passwordOk) {
                    AgentFeed.event("vnc.password_failed", "run" to runId)
                    notes += "VNC 密码设置失败：RFB 客户端会被拒绝，请改回「仅本机」并检查 QMP"
                }

                val runningAt = System.currentTimeMillis()
                val runningManifest = manifest.copy(
                    outcome = RunManifest.Outcome.RUNNING,
                    qmpConfirmedAtEpochMs = qmpConfirmedAt,
                    runningAtEpochMs = runningAt,
                )
                manifests.write(runningManifest)
                if (bootImage != null) {
                    notes += "已用提取的引导镜像启动，固件不依赖 ISO9660"
                }
                hooks.healthy(
                    HealthyAttempt(
                        process = launched,
                        client = client,
                        runId = runId,
                        logFile = logFile,
                        manifest = runningManifest,
                        profile = profile,
                        vncPort = effectivePort,
                        serialSocketPath = attemptSerial,
                        startedAtEpochMs = runningAt,
                        notes = notes.toList(),
                    ),
                )
                return LaunchOutcome.Started(
                    profile, failedAttempts.toList(), effectivePort,
                    cdTransport = cdTransport, profileChanged = index > 0,
                )
            }

            // This profile failed. Keep the log, clean up, try the next one.
            val code = exitCodeOf(launched)
            runCatching { launched.destroyForcibly() }
            hooks.attemptFailed(launched, client)
            val logText = LogTail.read(logFile, maxBytes = 16 * 1024, maxLines = 200)
            val hint = FailureHints.fromLog(logText, code)
            // The single most useful thing in the whole failure path: QEMU's own
            // first error line ("-drive ...: Could not open ..." / "Failed to
            // bind ..."). Without it every diagnosis is guesswork.
            val detail = firstErrorLine(logText)
            manifests.write(
                manifest.copy(
                    finishedAtEpochMs = System.currentTimeMillis(),
                    exitCode = code,
                    outcome = RunManifest.Outcome.LAUNCH_FAILED,
                    failureHint = hint,
                    logExcerpt = detail,
                    qmpConfirmedAtEpochMs = qmpConfirmedAt,
                ),
            )
            AgentFeed.event(
                "attempt.failed",
                "run" to runId,
                "profile" to profile.name,
                "attempt" to index + 1,
                "exitCode" to code,
                "signal" to signalName(code),
                // 0 means QEMU was killed before writing a single byte, which is
                // exactly why FailureHints finds nothing and failureHint stays
                // null in the manifest.
                "logBytes" to logFile.length(),
                "hint" to hint,
                "detail" to detail,
            )
            lastHint = hint
            if (detail != null) representativeDetail = detail
            failedAttempts += buildString {
                append(profile.label).append(" exit=").append(code)
                signalName(code)?.let { append("/").append(it) }
                if (bootImage != null) append("（带引导镜像）")
            }

            // A rejection from the command line — or from a path every profile shares —
            // reads identically under 标准/兼容/最小, so the rest of the ladder would
            // only repeat it. One device run turned a single VNC-password rejection
            // into five identical attempts whose summary named none of them.
            if (FailureHints.isConfigFatal(logText)) {
                configFatal = true
                AgentFeed.event(
                    "ladder.aborted",
                    "run" to runId,
                    "profile" to profile.name,
                    "detail" to detail,
                )
                break
            }

            // Boot image attached and the attempt still died: drop that variable
            // and retry the *same* profile before spending the rest of the ladder.
            // exit >= 128 means the process was killed by a signal (132 = SIGILL,
            // 139 = SIGSEGV) - a configuration-independent crash that no smaller
            // tb-size will fix.
            if (bootImage != null) {
                bootImage = null
                bootImageDropped = true
                notes += "引导镜像挂载失败（exit=$code），本次改为从光盘引导"
                continue
            }

            // The CD sat on USB and QEMU was killed by a signal: that is the
            // SIGILL the USB mass-storage chain produces on some devices (e.g.
            // Snapdragon 8 Gen3). Retry the same profile with the CD on
            // virtio-scsi + AHCI and leave USB input alone — keyboard/tablet are
            // a separate device stack and measured working with this CD, unlike
            // virtio input.
            if (cdTransport == CdTransport.USB && code >= 128) {
                cdTransport = CdTransport.VIRTIO_SCSI
                cdTransportDowngraded = true
                notes += "USB 光驱导致 QEMU 崩溃（exit=$code），本次改为 virtio-scsi + AHCI，输入保持 USB"
                continue
            }
            // Same profile died again with the USB keyboard/tablet attached: the
            // input bus is now the remaining suspect. Retry once on virtio.
            if (usbInput && code >= 128) {
                usbInput = false
                usbInputDowngraded = true
                notes += "USB 输入导致 QEMU 崩溃（exit=$code），本次输入改为 virtio"
                continue
            }
            index += 1
        }

        // One representative line beats four identical paragraphs: the ladder is
        // only useful if the reader can see *why* every rung failed.
        val summary = buildString {
            if (failedAttempts.size == 1) {
                append("启动失败（").append(failedAttempts.first()).append("）")
            } else {
                append("所有启动模式都失败（").append(failedAttempts.joinToString(" / ")).append("）")
            }
            append("\nQEMU：").append(representativeDetail ?: "没有任何输出")
            if (configFatal) {
                append("\n（QEMU 拒绝的是启动参数，与加速档位无关，已跳过其余档位）")
            }
            if (bootImageDropped) {
                append("\n（引导镜像已挂载时 QEMU 直接崩溃，本次已回退为光盘引导）")
            }
            if (cdTransportDowngraded) {
                append("\n（USB 光驱导致 QEMU 崩溃，已改为 virtio-scsi + AHCI，键鼠仍走 USB。" +
                    "WinPE 缺 vioscsi 驱动，读不到 virtio-scsi 上的 install.wim——" +
                    "请挂一张含 VirtIO 驱动的 AHCI 驱动盘（在 WinPE 里加载 vioscsi 后再装），" +
                    "或改用已注入 vioscsi 的 Windows 镜像）")
            }
            if (usbInputDowngraded) {
                append("\n（USB 键鼠也导致 QEMU 崩溃，本次输入改为 virtio；" +
                    "若键盘无响应，请在编辑页把输入设备改回 USB）")
            }
        }
        AgentFeed.event(
            "session.failed",
            "vm" to config.id,
            "attempts" to failedAttempts,
            "detail" to representativeDetail,
            "hint" to lastHint,
        )
        hooks.ladderFailed(summary, lastHint ?: representativeDetail, cdTransport)
        return LaunchOutcome.Failed(summary, lastHint ?: representativeDetail, cdTransport = cdTransport)
    }
}
