package dev.pocketvm.runtime.avf

import dev.pocketvm.storage.VmStorageLayout
import java.io.File

/**
 * AVF 客户机资源：按 VM 存在 `vms/<id>/avf/` 下，不进 APK（内核/rootfs
 * 受各自发行版许可约束）。
 *
 * - `kernel`：ARM64 Linux Image，或 gzip 压缩的 vmlinuz（启动前自动解压为 kernel.raw）
 * - `initrd`：初始内存盘（多数发行版需要，可选）
 * - `rootfs.img`：可写 raw 磁盘镜像，作为 virtio-blk 挂给客户机（可选）
 */
object AvfAssets {

    const val KERNEL = "kernel"
    const val INITRD = "initrd"
    const val ROOT_DISK = "rootfs.img"

    data class Status(
        val kernelBytes: Long,
        val kernelKind: AvfKernel.Kind,
        val initrdBytes: Long,
        val rootDiskBytes: Long,
    ) {
        val kernelPresent: Boolean get() = kernelBytes > 0
    }

    fun dir(layout: VmStorageLayout, vmId: String): File =
        File(layout.vmDir(vmId), "avf").apply { mkdirs() }

    fun file(layout: VmStorageLayout, vmId: String, name: String): File =
        File(dir(layout, vmId), name)

    fun status(layout: VmStorageLayout, vmId: String): Status {
        val kernel = file(layout, vmId, KERNEL)
        val initrd = file(layout, vmId, INITRD)
        val root = file(layout, vmId, ROOT_DISK)
        return Status(
            kernelBytes = kernel.takeIf { it.isFile }?.length() ?: 0L,
            kernelKind = AvfKernel.inspect(kernel),
            initrdBytes = initrd.takeIf { it.isFile }?.length() ?: 0L,
            rootDiskBytes = root.takeIf { it.isFile }?.length() ?: 0L,
        )
    }

    /** 启动前检查（纯文件逻辑，便于单测）：返回中文问题，null 表示可以进入 AVF 配置构建。 */
    fun validateKernel(kernel: File): String? = when (AvfKernel.inspect(kernel)) {
        AvfKernel.Kind.MISSING ->
            "还没有导入 Linux 内核（ARM64 Image 或 vmlinuz）。在编辑页「AVF 启动资源」点「导入内核」。"
        AvfKernel.Kind.UNKNOWN ->
            "导入的内核不是 ARM64 Linux 内核（既不是 raw Image，也不是 gzip 压缩的 vmlinuz）。请重新导入正确的 arm64 内核文件。"
        AvfKernel.Kind.GZIP, AvfKernel.Kind.ARM64_IMAGE -> null
    }

    /** 启动前检查：返回中文问题，null 表示可以进入 AVF 配置构建。 */
    fun validate(layout: VmStorageLayout, vmId: String): String? =
        validateKernel(file(layout, vmId, KERNEL))
}