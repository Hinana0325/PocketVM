package dev.pocketvm.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject

/**
 * Single source of truth for on-device paths.
 *
 * Layout (under `Android/data/dev.pocketvm/files`, i.e. app-specific external
 * storage so multi-gigabyte ISOs do not eat the internal partition):
 *
 * ```
 * files/                       ← getExternalFilesDir(), FUSE
 *   vms/<vmId>/disk.qcow2
 *   vms/<vmId>/vars.fd           UEFI variable store, one per VM
 *   vms/<vmId>/config.json       旧版配置（P2 起只读迁移源，一手存储是 Room）
 *   vms/<vmId>/logs/run-<id>.log
 *   vms/<vmId>/logs/run-<id>.json
 *   vms/<vmId>/logs/run-<id>.watchdog.jsonl   运行看门狗时间线（5 秒一拍）
 *   images/<name>.iso            imported installation media
 *   firmware/                UEFI code flash (QEMU_EFI.fd)
 *   qemu/share                   optional -L data dir for a side-loaded QEMU
 *   debug/agent.jsonl            machine-readable debug event stream (AgentFeed)
 *
 * filesDir/internal/            ← real ext4 (FUSE cannot host unix sockets)
 *   run/<vmId>.sock              QMP control channel
 *   tmp/                         TMPDIR for the child process
 * ```
 */
class VmStorageLayout @Inject constructor(@ApplicationContext context: Context) {

    private val appContext = context.applicationContext

    val root: File = run {
        val external = appContext.getExternalFilesDir(null)
        (external ?: appContext.filesDir).also { it.mkdirs() }
    }

    val vmsDir: File get() = dir("vms")
    val imagesDir: File get() = dir("images")
    val firmwareDir: File get() = dir("firmware")

    /** `-L` target: QEMU's BIOS/keymap data. Absent for a self-contained binary. */
    val qemuShareDir: File get() = File(root, "qemu/share")

    /**
     * Private (internal) storage. Distinct from [root] on purpose:
     * `/storage/emulated/...` is FUSE, and FUSE does not support Unix domain
     * sockets. QMP is a unix socket, so it must live here. TMPDIR is here too,
     * for the same reason (glib/QEMU may create sockets under it).
     */
    private val internalRoot: File = File(appContext.filesDir, "internal").apply { mkdirs() }

    val tmpDir: File get() = File(internalRoot, "tmp").apply { mkdirs() }

    /** QEMU's control socket. Internal storage only - see [internalRoot]. */
    val runDir: File get() = File(internalRoot, "run").apply { mkdirs() }

    /**
     * Windows 安装盘自动应答盘（`autounattend.xml` 的 FAT12 镜像，1.44 MB）。
     * 启动前由 LaunchPreflight 重新生成；内容与 VM 无关，所有虚拟机共用一份。
     * 放内部存储：只是运行期产物，不该混进外部存储的虚拟机目录或诊断包。
     */
    val unattendImageFile: File get() = File(internalRoot, "unattend.img")

    fun vmDir(vmId: String): File = dir("vms/${safeVmId(vmId)}")

    fun diskFile(vmId: String): File = File(vmDir(vmId), "disk.qcow2")

    fun varsFile(vmId: String): File = File(vmDir(vmId), "vars.fd")

    /**
     * 旧版 config.json 的位置。P2 起只读迁移源（Room 是一手存储）：
     * 首次启动把这里读进 Room，之后不再写入；文件留在磁盘上，
     * 一是迁移失败时可手动恢复，二是删虚拟机时整目录一起删。
     */
    fun configFile(vmId: String): File = File(vmDir(vmId), "config.json")

    /** 快照元数据与 UEFI 变量副本（qcow2 内部快照存在磁盘里，这里只放附属物）。 */
    fun snapshotsDir(vmId: String): File = dir("vms/${safeVmId(vmId)}/snapshots")

    fun qmpSocket(vmId: String): File = File(runDir, "${safeVmId(vmId)}.sock")

    /**
     * Firmware/guest serial console. Internal storage only, like [qmpSocket]:
     * it is a Unix domain socket and FUSE cannot host one. Used to detect a
     * UEFI Shell drop and recover from it automatically (see VmSession).
     */
    fun serialSocket(vmId: String): File = File(runDir, "${safeVmId(vmId)}.serial.sock")

    fun logDir(vmId: String): File = dir("vms/${safeVmId(vmId)}/logs")

    fun logFile(vmId: String, runId: String): File = File(logDir(vmId), "run-$runId.log")

    /** Captured serial console for one launch; shipped in the diagnostics zip. */
    fun serialLogFile(vmId: String, runId: String): File = File(logDir(vmId), "run-$runId.serial.log")

    /**
     * 运行期看门狗的一拍一行时间线；与 run-*.log 同目录，诊断包会自动收走。
     * 每次运行独立文件，避免上一次停摆的记录混进下一次的归因。
     */
    fun watchdogLogFile(vmId: String, runId: String): File =
        File(logDir(vmId), "run-$runId.watchdog.jsonl")

    /**
     * Debug event stream for external tooling ([dev.pocketvm.diagnostics.AgentFeed]).
     *
     * On external storage on purpose: `adb shell` can read it without root, which
     * is the whole point of the channel. It is also the only place a wedged QEMU
     * leaves evidence, since `run-*.log` is empty whenever QEMU itself is quiet.
     */
    fun agentFeedFile(): File = File(dir("debug"), "agent.jsonl")

    fun manifestFile(vmId: String, runId: String): File = File(logDir(vmId), "run-$runId.json")

    fun freeSpaceBytes(): Long = root.usableSpace

    fun deleteVm(vmId: String): Boolean {
        File(runDir, "${safeVmId(vmId)}.sock").delete()
        // TPM 控制 socket 也在这里：状态目录随整目录删，不用单独删。
        File(runDir, "${safeVmId(vmId)}.tpm.sock").delete()
        val dir = File(vmsDir, safeVmId(vmId))
        return dir.exists() && dir.deleteRecursively()
    }

    /**
     * vmId comes back from on-disk JSON; a tampered config containing `../`
     * must not escape the vms/ directory.
     */
    private fun safeVmId(vmId: String): String {
        require(vmId.matches(Regex("[A-Za-z0-9._-]+")) && vmId != "." && vmId != "..") {
            "非法的虚拟机 ID：$vmId"
        }
        return vmId
    }

    private fun dir(relative: String): File = File(root, relative).apply { mkdirs() }
}
