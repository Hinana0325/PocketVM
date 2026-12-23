package dev.pocketvm.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.pocketvm.runtime.avf.AvfAssets
import dev.pocketvm.runtime.avf.AvfKernel
import dev.pocketvm.storage.VmStorageLayout
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AVF（pKVM）启动资源的导入状态：内核 / initrd / rootfs 磁盘。
 *
 * 资源按 VM 存在 `vms/<id>/avf/` 下，不进 APK。导入时先写 `.part` 再改名，
 * 与 GSI 组件导入一致；内核的格式校验在启动与校验器里做（AvfKernel）。
 */
@HiltViewModel
class AvfViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val layout: VmStorageLayout,
) : ViewModel() {

    enum class AssetKind(val key: String, val label: String, val hint: String) {
        KERNEL(
            AvfAssets.KERNEL,
            "内核",
            "ARM64 Linux Image，或 gzip 压缩的 vmlinuz / Image.gz（启动前自动解压）",
        ),
        INITRD(
            AvfAssets.INITRD,
            "initrd",
            "初始内存盘（可选；多数发行版需要，如 initramfs-linux.img）",
        ),
        ROOT_DISK(
            AvfAssets.ROOT_DISK,
            "rootfs 磁盘",
            "raw 格式 rootfs 镜像（可选，作为 /dev/vda 挂给客户机）",
        ),
    }

    data class State(
        val vmId: String? = null,
        val status: AvfAssets.Status = AvfAssets.Status(0L, AvfKernel.Kind.MISSING, 0L, 0L),
        val busy: Boolean = false,
        val progress: String? = null,
        val notice: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun attach(vmId: String) {
        if (_state.value.vmId == vmId) {
            refresh()
            return
        }
        _state.value = State(vmId = vmId)
        refresh()
    }

    fun refresh() {
        val vmId = _state.value.vmId ?: return
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) { AvfAssets.status(layout, vmId) }
            _state.update { it.copy(status = status) }
        }
    }

    fun import(kind: AssetKind, uri: Uri) {
        val vmId = _state.value.vmId ?: return
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, progress = "导入 ${kind.label}…", notice = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val target = AvfAssets.file(layout, vmId, kind.key)
                    target.parentFile?.mkdirs()
                    val tmp = File(target.parentFile, "${target.name}.part")
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().buffered(1 shl 20).use { output ->
                                val buffer = ByteArray(1 shl 20)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    output.write(buffer, 0, read)
                                }
                            }
                        } ?: error("无法读取所选文件")
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                        val bytes = target.length()
                        kind to bytes
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
            }
            val imported = result.getOrNull()
            val message = when {
                imported == null -> "导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                kind == AssetKind.KERNEL -> {
                    val detected = AvfKernel.inspect(AvfAssets.file(layout, vmId, AvfAssets.KERNEL))
                    when (detected) {
                        AvfKernel.Kind.ARM64_IMAGE -> "已导入内核（ARM64 Image，${formatMb(imported.second)}）"
                        AvfKernel.Kind.GZIP -> "已导入内核（gzip 压缩，${formatMb(imported.second)}；启动前自动解压）"
                        else -> "已导入内核，但内容不是 ARM64 Linux 内核：请换成 arm64 的 Image 或 vmlinuz"
                    }
                }
                else -> "已导入 ${kind.label}（${formatMb(imported.second)}）"
            }
            _state.update { it.copy(busy = false, progress = null, notice = message) }
            refresh()
        }
    }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    private fun formatMb(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
        else -> "${bytes} B"
    }
}