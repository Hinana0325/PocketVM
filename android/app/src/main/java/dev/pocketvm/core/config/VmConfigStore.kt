package dev.pocketvm.core.config

import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject

/**
 * `vms/<id>/config.json` 的读写（配置镜像 + 迁移源）。
 *
 * 一手存储是 Room（[dev.pocketvm.data.VmConfigRepository]），但每次保存都
 * 同步一份镜像到虚拟机目录里（[saveMirror]）。原因（issue #4）：签名更换
 * 导致必须卸载重装时，Room 库在内部存储、卸载即删，用户唯一能备份的只有
 * 外部存储的 `vms/` 目录；没有镜像，磁盘复制回来也识别不出这台虚拟机。
 * 镜像让「复制整个 files 目录 → 卸载 → 重装 → 复制回来」成为完整迁移路径，
 * 重装后由仓库的孤儿补导入扫回 Room。
 *
 * 读的防御姿态：单个 config.json 损坏只跳过那一台，不让 App 起不来；
 * 文件内 id 与目录名不一致也跳过（防半复制/串目录导入错机器）。
 */
class VmConfigStore @Inject constructor(private val layout: VmStorageLayout) {

    fun loadAll(): List<VmConfig> = loadAllFrom(layout.vmsDir)

    fun load(vmId: String): VmConfig? = loadFrom(layout.configFile(vmId), vmId)

    /** 把配置镜像写回虚拟机目录；失败抛给调用方记事件，不吞。 */
    fun saveMirror(config: VmConfig) = writeMirror(layout.configFile(config.id), config)

    companion object {
        private val json = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        /** 扫 [vmsDir] 下每个子目录的 config.json；纯文件逻辑，供单测。 */
        internal fun loadAllFrom(vmsDir: File): List<VmConfig> =
            vmsDir.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { loadFrom(File(it, "config.json"), it.name) }
                ?.sortedByDescending { it.createdAtEpochMs }
                ?: emptyList()

        internal fun loadFrom(file: File, expectedId: String): VmConfig? {
            if (!file.isFile) return null
            val config = runCatching {
                json.decodeFromString<VmConfig>(file.readText())
            }.getOrNull() ?: return null
            // id 与目录名对不上说明文件被串了目录，导入会让配置指向别人的磁盘。
            return config.takeIf { it.id == expectedId }
        }

        /** 原子写：先写同目录临时文件再 rename，半截文件不会被当成配置读。 */
        internal fun writeMirror(file: File, config: VmConfig) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(VmConfig.serializer(), config))
            if (!tmp.renameTo(file)) {
                // 某些 FUSE 实现 rename 覆盖已有文件会失败，退回直写并清临时文件。
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }
}
