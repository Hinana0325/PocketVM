package dev.pocketvm.runtime

import android.content.Context
import dev.pocketvm.core.config.ConfigValidator
import dev.pocketvm.core.config.ValidationInput
import dev.pocketvm.core.config.ValidationReport
import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VncAccess
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.diagnostics.RunManifestStore
import dev.pocketvm.storage.DiskProvisioner
import dev.pocketvm.storage.DiskResult
import dev.pocketvm.storage.FirmwareManager
import dev.pocketvm.storage.FirmwareResult
import dev.pocketvm.storage.IsoBootImage
import dev.pocketvm.storage.QemuAssets
import dev.pocketvm.storage.VmStorageLayout
import dev.pocketvm.tpm.SoftwareTpmManager
import dev.pocketvm.tpm.SoftwareTpmSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 预检通过后交给启动阶梯的全部输入（字段与 [QemuLaunchRequest] 一一对应）。 */
internal data class LaunchPlan(
    val binary: QemuBinary,
    val firmware: FirmwareFiles,
    val disk: DiskResult.Ready,
    val dataDir: String?,
    val romPresent: Boolean,
    val socket: File,
    val serialSocketPath: String?,
    val tpmSocketPath: String?,
    val vncPort: Int,
    val bootImage: File?,
    /** 安装盘「按任意键」提示是否自动回车（空盘从 ISO 启动才开，见 [CdBootPrompt]）。 */
    val cdPromptAuto: Boolean,
    /** Windows 安装盘自动应答盘（autounattend.xml 的 FAT12 镜像），见 [WindowsUnattend]。 */
    val unattendImage: File?,
    val notes: List<String>,
)

internal sealed interface PreflightResult {
    data class Ready(val plan: LaunchPlan) : PreflightResult
    data class Failed(val outcome: LaunchOutcome) : PreflightResult
}

/**
 * 启动前预检（P1.4 从 [VmSession] 拆出）：环境探测 → 配置校验 → 固件 →
 * 虚拟磁盘置备/一致性检查 → QEMU 共享数据 → socket/文件权限 → TPM →
 * VNC 端口 → El Torito 引导镜像。
 *
 * 只做预检与准备，不拉起 QEMU；状态/事件/失败文案通过 [Hooks] 回写给 [VmSession]，
 * 这样「同时只能跑一台」的锁与状态机仍只有 [VmSession] 一个主人。
 */
internal class LaunchPreflight(
    private val appContext: Context,
    private val layout: VmStorageLayout,
    private val environment: QemuEnvironment,
    private val firmwareManager: FirmwareManager,
    private val diskProvisioner: DiskProvisioner,
    private val manifests: RunManifestStore,
    private val validator: ConfigValidator,
    private val tpmManager: SoftwareTpmManager,
    private val hooks: Hooks,
) {

    interface Hooks {
        fun preparing(label: String)

        fun environmentSummary(): String?

        fun setEnvironmentSummary(summary: String)

        fun fail(message: String, hint: String? = null): LaunchOutcome

        fun rejected(validation: ValidationReport, probeDetail: String?): LaunchOutcome

        fun onTpmSession(session: SoftwareTpmSession)

        fun deviceMemoryMb(): Long
    }

    suspend fun run(config: VmConfig): PreflightResult {
        val notes = mutableListOf<String>()
        val probe = withContext(Dispatchers.IO) { environment.resolve(layout) }
        hooks.setEnvironmentSummary(
            buildString {
                appendLine("nativeLibraryDir=${appContext.applicationInfo.nativeLibraryDir}")
                appendLine("systemBinary=${probe.systemBinary?.file?.absolutePath} version=${probe.systemBinary?.version}")
                appendLine("imageBinary=${probe.imageBinary?.file?.absolutePath} diagnostic=${probe.imageBinary?.diagnostic}")
                appendLine("staticExecProbe=${probe.staticExecOk}")
                appendLine("device=${DeviceInfo.vendor()} ${android.os.Build.MODEL} soc=${DeviceInfo.socLabel()} abi=${DeviceInfo.abi()}")
                appendLine("pageSizeKb=${DeviceInfo.pageSizeKb()} totalMemMb=${hooks.deviceMemoryMb()}")
                appendLine("launchMode=${config.launchMode}")
                probe.abortReason?.let { appendLine("abortReason=$it") }
            },
        )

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
                deviceMemoryMb = hooks.deviceMemoryMb(),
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
            AgentFeed.event(
                "session.rejected",
                "vm" to config.id,
                "code" to first.code,
                "message" to first.message,
            )
            return PreflightResult.Failed(hooks.rejected(validation, probe.abortReason))
        }

        val binary = probe.usable
            ?: return failed("未找到可执行的 QEMU。", probe.abortReason)

        // 虚拟盘此刻的写入量（置备前）：既决定要不要重置变量存储，也决定安装盘
        // 「按任意键」提示要不要自动应答（见 CdBootPrompt.autoAnswerEnabled）。
        val diskUsedBefore = if (disk.isFile) disk.length() else 0L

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

        // 安装盘「Press any key to boot from CD or DVD」的自动应答只对空盘开：
        // 固件串口一看到 CD 加载器启动就按节奏敲回车（见 SerialRescueWatcher.runCdPromptRescue）。
        // 盘里已经装了系统时不开——那 5 秒超时正好让固件回落到硬盘上的 Windows。
        val cdPromptAuto = CdBootPrompt.autoAnswerEnabled(config.bootFromCd, iso != null, diskUsedBefore)
        if (cdPromptAuto) {
            notes += "虚拟盘还没有系统：固件出现「按任意键从 CD 启动」时自动回车"
        }
        AgentFeed.event(
            "cd_prompt_auto",
            "enabled" to cdPromptAuto,
            "diskUsedBytes" to diskUsedBefore,
            "diskInstalled" to CdBootPrompt.looksInstalled(diskUsedBefore),
        )

        // Windows 11 安装盘在 WinPE 里先做兼容性检查（TPM 2.0 / 安全启动）：这台
        // ARM virt 机两样都没有，安装程序会停在「这台电脑当前不能满足 Windows 11
        // 系统要求」。预检时生成一张 1.44 MB 的 FAT12 盘（根目录 autounattend.xml，
        // windowsPE 阶段写 LabConfig 注册表），启动后挂成第二块 USB 盘——安装程序
        // 自己会读，不需要人工 Shift+F10。见 WindowsUnattend。
        //
        // 但现在默认不挂（ATTACH_ENABLED=false）：2026-12-24 深夜第二轮真机里，挂着它
        // （run-197fcd18）和摘掉它（run-e0810c8e）都停在 Windows 安装程序的空白转圈页
        // →「应答盘触发 ConX 安装体验」的假设被证伪，转圈与应答盘无关，等根因查清再说。
        // 见 WindowsUnattend。
        var unattendImage: File? = null
        if (WindowsUnattend.ATTACH_ENABLED &&
            WindowsUnattend.shouldAttach(config.bootFromCd, iso != null, iso?.name, config.usbDisabled)
        ) {
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    layout.unattendImageFile.also { it.writeBytes(WindowsUnattend.buildFloppyImage()) }
                }
            }
            unattendImage = written.getOrNull()
            if (unattendImage != null) {
                notes += "Windows 安装盘要 TPM 2.0 / 安全启动：已挂自动应答盘，安装程序会跳过这两项检查"
            }
            AgentFeed.event(
                "win_compat_bypass",
                "enabled" to (unattendImage != null),
                "file" to unattendImage?.absolutePath,
                "bytes" to (unattendImage?.length() ?: 0L),
                "error" to written.exceptionOrNull()?.toString(),
            )
        }

        hooks.preparing("准备 UEFI 固件")
        val firmware = when (val result = withContext(Dispatchers.IO) { firmwareManager.prepare(config, vars) }) {
            is FirmwareResult.Failure -> return failed(result.message)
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

        hooks.preparing("准备虚拟磁盘")
        val diskReady = when (val result = withContext(Dispatchers.IO) { diskProvisioner.ensure(config, disk) }) {
            is DiskResult.Failure -> return failed(result.message)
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
            !diskReady.created && LaunchChecks.lastRunWasUnclean(manifests, config.id)
        }
        if (unclean) {
            hooks.preparing("检查虚拟磁盘一致性")
            val check = withContext(Dispatchers.IO) { diskProvisioner.check(diskReady.file) }
            AgentFeed.event("disk.check", "outcome" to check.outcome, "detail" to check.detail)
            when (check.outcome) {
                dev.pocketvm.storage.CheckOutcome.CLEAN -> notes += "上次异常退出，磁盘检查通过"
                dev.pocketvm.storage.CheckOutcome.REPAIRED -> notes += "上次异常退出，已修复磁盘元数据：${check.detail.orEmpty()}"
                dev.pocketvm.storage.CheckOutcome.SKIPPED -> notes += "上次异常退出，${check.detail ?: "未做磁盘检查"}"
                dev.pocketvm.storage.CheckOutcome.BROKEN -> return failed(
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
        hooks.setEnvironmentSummary(
            hooks.environmentSummary().orEmpty() + "qemuShare=$dataDir romPresent=$romPresent\n",
        )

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
        val socketProblem = withContext(Dispatchers.IO) { LaunchChecks.probeUnixSocket(socket) }
        if (socketProblem != null) {
            return failed("无法创建 QMP 控制套接字：${socket.absolutePath}", socketProblem)
        }

        // Open every file QEMU is about to open. Without this, a permission
        // problem on emulated storage surfaces as QEMU "exit=1" with a message
        // that looks like an execution-layer bug.
        val fileProblem = withContext(Dispatchers.IO) {
            when {
                !diskReady.file.isFile ->
                    "虚拟磁盘不存在：${diskReady.file.absolutePath}"
                else -> LaunchChecks.writableProblem(diskReady.file, "虚拟磁盘")
                    ?: LaunchChecks.writableProblem(vars, "UEFI 变量存储")
                    ?: iso?.let { file ->
                        if (!file.isFile) "ISO 不存在：${file.absolutePath}"
                        else LaunchChecks.readableProblem(file, "ISO")
                    }
                    ?: LaunchChecks.readableProblem(File(firmware.codePath), "UEFI 固件")
            }
        }
        if (fileProblem != null) {
            return failed(fileProblem, "路径位于外部存储时，请确认应用仍有存储访问权限。")
        }

        // TPM 2.0：按虚拟机设置开关（config.enableTpm，默认关）。启用时先起 swtpm、
        // 拿到控制 socket 再进降级阶梯；swtpm 起不来则整个启动失败，QEMU 绝不启动。
        var tpmSocketPath: String? = null
        if (config.enableTpm) {
            hooks.preparing("启动 TPM（swtpm）")
            val session = try {
                withContext(Dispatchers.IO) { tpmManager.recover(config.id) }
                withContext(Dispatchers.IO) { tpmManager.start(config.id) }
            } catch (t: Throwable) {
                AgentFeed.event("tpm.start_failed", "vm" to config.id, "error" to t.toString())
                return failed(
                    "TPM 启动失败：${t.message}",
                    "swtpm 未就绪，QEMU 未启动；详见 vms/${config.id}/tpm/swtpm.log。",
                )
            }
            hooks.onTpmSession(session)
            tpmSocketPath = session.socketPath
            AgentFeed.event("tpm.ready", "vm" to config.id, "socket" to session.socketPath)
            notes += "TPM 2.0 已启用（swtpm）"
        }

        // A busy VNC port fails every profile identically, which looks exactly
        // like "the emulator cannot start". Pick a free one and carry it through
        // the whole launch so the manifest and UI tell the truth.
        val effectivePort = withContext(Dispatchers.IO) {
            LaunchChecks.pickVncPort(config.vncPort, allInterfaces = config.vncAccess == VncAccess.LAN)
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
        val bootImage = if (config.useBootImage && config.bootFromCd && iso != null) {
            withContext(Dispatchers.IO) { IsoBootImage.ensure(iso, layout.imagesDir) }
        } else {
            null
        }

        return PreflightResult.Ready(
            LaunchPlan(
                binary = binary,
                firmware = firmware,
                disk = diskReady,
                dataDir = dataDir,
                romPresent = romPresent,
                socket = socket,
                serialSocketPath = serialSocketPath,
                tpmSocketPath = tpmSocketPath,
                vncPort = effectivePort,
                bootImage = bootImage,
                cdPromptAuto = cdPromptAuto,
                unattendImage = unattendImage,
                notes = notes,
            ),
        )
    }

    private fun failed(message: String, hint: String? = null): PreflightResult.Failed =
        PreflightResult.Failed(hooks.fail(message, hint))
}

/**
 * 与启动相关的文件/端口检查（纯工具）。[VmSession] 的 Apple 路径与
 * [LaunchPreflight] 共用，避免两份实现漂移。
 */
internal object LaunchChecks {
    fun readableProblem(file: File, label: String): String? = try {
        java.io.FileInputStream(file).use { it.read() }
        null
    } catch (t: Throwable) {
        "$label 不可读：${file.absolutePath}（${t.javaClass.simpleName}: ${t.message}）"
    }

    fun writableProblem(file: File, label: String): String? = try {
        java.io.RandomAccessFile(file, "rw").use { }
        null
    } catch (t: Throwable) {
        "$label 不可写：${file.absolutePath}（${t.javaClass.simpleName}: ${t.message}）"
    }

    /**
     * The last run's manifest is the only durable evidence of how it ended.
     * RUNNING/STARTING means the process vanished without awaitExit running
     * (app killed, device rebooted); EXITED_ERROR means QEMU died on its own.
     */
    fun lastRunWasUnclean(manifests: RunManifestStore, vmId: String): Boolean =
        when (manifests.latest(vmId)?.outcome) {
            RunManifest.Outcome.STARTING,
            RunManifest.Outcome.RUNNING,
            RunManifest.Outcome.EXITED_ERROR,
            -> true
            else -> false
        }

    /**
     * Probes whether [preferred] can be bound, then scans 5900-5999. A busy port
     * would fail *every* profile identically, which is indistinguishable from
     * "the emulator cannot start" — and the user has no way to know why.
     */
    fun pickVncPort(preferred: Int, allInterfaces: Boolean): Int {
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
    fun probeUnixSocket(path: File): String? {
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
}