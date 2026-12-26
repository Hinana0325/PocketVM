package dev.pocketvm.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.pocketvm.core.model.VmConfig
import javax.inject.Inject
import dev.pocketvm.runtime.FirmwareFiles
import java.io.File
import java.io.RandomAccessFile

sealed interface FirmwareResult {
    data class Ready(
        val files: FirmwareFiles,
        val createdVars: Boolean,
        /** Something the user should know (e.g. the variable store was rebuilt). */
        val note: String? = null,
    ) : FirmwareResult

    data class Failure(val message: String) : FirmwareResult
}

/** virt's pflash device is fixed at 64 MiB; below this it cannot be a pflash image. */
private const val MIN_PFLASH_BYTES = 32L * 1024 * 1024

/**
 * UEFI flash management.
 *
 * AArch64 `virt` exposes UEFI through two pflash banks: code (read-only) and
 * variables (read-write). QEMU's pflash device for `-M virt` is fixed at 64 MiB,
 * so both files must be exactly 64 MiB -- a 2 MiB `QEMU_EFI.fd` is a `-bios`
 * image and gets rejected with "device requires 67108864 bytes".
 *
 * The variable bank may start as zeros: edk2 formats an unformatted store on
 * first boot. Verified by booting the shipped firmware pair under a real QEMU.
 */
class FirmwareManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val layout: VmStorageLayout,
) {

    private var bundledExtracted = false

    fun available(): List<File> {
        if (!bundledExtracted) {
            QemuAssets.ensureFirmware(context.applicationContext, layout)
            bundledExtracted = true
        }
        return scan()
    }

    /**
     * 随包三份固件：普通版 `QEMU_EFI-2026.11.fd`、自编 TPM2 版
     * `QEMU_EFI-2026.11-TPM2-RELEASE.fd`、2024.02 回退版 `QEMU_EFI.fd`。
     * 列表按文件名排序只为展示稳定，**默认选择绝不能靠排序**（issue #4：
     * '-' < '.' 让 TPM2 版排第一，0.11.1 起新建虚拟机默认固件被悄悄换成
     * 未经 Linux 客户机真机验证的自编版，Alpine 启动闪退）。默认走
     * [pickDefaultFirmware] 的显式优先级：TPM 关用普通版，开才用 TPM2 版。
     * 用户导入的其他固件仍可手动选。
     */
    private fun scan(): List<File> = layout.firmwareDir
        .listFiles()
        ?.filter { it.isFile && it.name.endsWith(".fd", ignoreCase = true) }
        ?.filterNot { it.name.contains("vars", ignoreCase = true) }
        ?.sortedBy { it.name }
        ?: emptyList()

    /** 新建虚拟机的默认固件（TPM 默认关，即普通版）。 */
    fun defaultFirmware(enableTpm: Boolean = false): File? =
        pickDefaultFirmware(available(), enableTpm)

    fun resolve(config: VmConfig): File? {
        // A configured path is only trusted when the file can actually serve as
        // a pflash image. The old 2 MiB -bios file exists and is readable, so a
        // plain isFile() check kept returning it and the bundled 64 MiB image
        // was never extracted.
        val configured = config.firmwareCodePath?.let { path ->
            File(path).takeIf { it.isFile && it.length() >= MIN_PFLASH_BYTES }
        }
        if (configured != null) {
            // 随包普通版/TPM2 版这一对按 TPM 开关自动对齐：0.11.1–0.11.4
            // 新建的虚拟机把 TPM2 版写死进了配置，TPM 没开时改回普通版
            // 自愈（issue #4）；开了 TPM 却配普通版则换 TPM2 版，否则
            // 固件里没有 TPM2 表、客户机认不到 TPM。用户导入的其他固件
            // 是显式选择，不动。
            val pair = when {
                !config.enableTpm && configured.name == TPM2_FIRMWARE ->
                    available().firstOrNull { it.name == PLAIN_FIRMWARE }
                config.enableTpm && configured.name == PLAIN_FIRMWARE ->
                    available().firstOrNull { it.name == TPM2_FIRMWARE }
                else -> null
            }
            return pair ?: configured
        }
        return defaultFirmware(config.enableTpm)
    }

    companion object {
        const val PLAIN_FIRMWARE = "QEMU_EFI-2026.11.fd"
        const val TPM2_FIRMWARE = "QEMU_EFI-2026.11-TPM2-RELEASE.fd"
        const val FALLBACK_FIRMWARE = "QEMU_EFI.fd"

        /**
         * 默认固件显式优先级，纯函数供单测：TPM 开优先 TPM2 版、关优先
         * 普通版，其次另一份 2026.11、2024.02 回退版，最后才是列表第一份
         * （只有用户导入固件时）。绝不靠文件名排序决定默认。
         */
        internal fun pickDefaultFirmware(files: List<File>, enableTpm: Boolean): File? {
            val priority = if (enableTpm) {
                listOf(TPM2_FIRMWARE, PLAIN_FIRMWARE, FALLBACK_FIRMWARE)
            } else {
                listOf(PLAIN_FIRMWARE, FALLBACK_FIRMWARE, TPM2_FIRMWARE)
            }
            for (name in priority) {
                files.firstOrNull { it.name == name }?.let { return it }
            }
            return files.firstOrNull()
        }
    }

    fun prepare(config: VmConfig, vars: File): FirmwareResult {
        val code = resolve(config)
            ?: return FirmwareResult.Failure(
                "未找到 UEFI 固件。请把 QEMU_EFI.fd 放入 ${layout.firmwareDir.absolutePath}",
            )
        if (!code.isFile) return FirmwareResult.Failure("固件不存在：${code.absolutePath}")
        if (code.length() < MIN_PFLASH_BYTES) {
            return FirmwareResult.Failure(
                "${code.name} 只有 ${code.length() / (1024 * 1024)} MB，而 virt 的 pflash 需要 64 MiB。" +
                    "这多半是旧的 2 MiB -bios 镜像；在「编辑 → 固件」里重新导入 QEMU_EFI.fd 即可。",
            )
        }

        var createdVars = false
        var note: String? = null
        if (!vars.exists()) {
            vars.parentFile?.mkdirs()
            runCatching {
                RandomAccessFile(vars, "rw").use { it.setLength(code.length()) }
            }.onFailure {
                return FirmwareResult.Failure("无法创建 UEFI 变量存储：${it.message}")
            }
            createdVars = true
        }

        if (vars.length() != code.length()) {
            // The only way this happens is an older firmware generation (2 MiB
            // vars next to a 64 MiB code image, or vice versa). Those variables
            // are unusable either way, so rebuild instead of blocking the launch
            // and asking the user to delete a file by hand.
            note = "UEFI 变量存储大小 ${vars.length() / (1024 * 1024)} MB 与固件 " +
                "${code.length() / (1024 * 1024)} MB 不一致，已重建（启动项会重新枚举）"
            runCatching {
                vars.delete()
                RandomAccessFile(vars, "rw").use { it.setLength(code.length()) }
            }.onFailure {
                return FirmwareResult.Failure("无法重建 UEFI 变量存储：${it.message}")
            }
            createdVars = true
        }

        return FirmwareResult.Ready(
            files = FirmwareFiles(codePath = code.absolutePath, varsPath = vars.absolutePath),
            createdVars = createdVars,
            note = note,
        )
    }
}
