package dev.pocketvm.data

import dev.pocketvm.core.config.VmConfigStore
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.diagnostics.AgentFeed
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * 虚拟机配置的唯一读写入口（P2 数据层）。
 *
 * 一手存储是 Room（[VmDatabase]，`pocketvm.db`）；`vms/<id>/config.json`
 * 是同步镜像（[VmConfigStore.saveMirror]），不是旧文件：签名更换被迫
 * 卸载重装时 Room 随内部存储一起删，用户能备份的只有外部存储的
 * `vms/` 目录，镜像让复制回来的目录能被重新识别（issue #4）。
 * 读写的调用方（VmViewModel / CreateVmViewModel）只认这个类，
 * 不直接碰 DAO 或 JSON 文件。
 *
 * 启动扫描（[ensureMigrated]，每进程一次）的规则：
 * - 磁盘上有 config.json、Room 里没有的 id 一律补导入（孤儿补导入）：
 *   覆盖首次迁移、卸载重装后复制回来、以及「重装后先打开了 App、
 *   再复制目录回来」三种情况。只导入缺失的，绝不覆盖 Room 现行行，
 *   过期镜像改不掉现行配置。
 * - 删虚拟机时整目录一起删（[delete]），所以补导入不会复活已删的机器；
 *   用户手动把旧目录复制回来则视为有意恢复。
 * - Room 里已有的行回填镜像：存量用户不改配置也能拿到镜像文件，
 *   过期镜像被 Room 现行版覆盖。
 * - 读不出的 `config.json`（损坏、id 与目录名不一致）跳过并记
 *   AgentFeed 事件，不静默丢数据，文件留在磁盘上可手动恢复。
 * - `meta` 完成标记保留：首次扫描与标记同事务写（[VmConfigDao.importLegacy]），
 *   空库也写，避免每次启动都当首次迁移。
 *
 * 方法都是 suspend，内部自己切到 IO 线程：调用方在主线程调也安全。
 * 运行清单（RunManifestStore）、诊断事件、AgentFeed 是追加型日志，
 * 不是结构化配置，仍走文件，不进这个仓库。
 */
class VmConfigRepository @Inject constructor(
    private val database: VmDatabase,
    private val legacyStore: VmConfigStore,
    private val layout: VmStorageLayout,
) {

    private val dao get() = database.vmConfigDao()

    private val migrated = AtomicBoolean(false)

    suspend fun ensureMigrated() {
        if (migrated.get()) return
        withContext(Dispatchers.IO) {
            if (migrated.get()) return@withContext
            val existing = dao.getAll().map { it.toVmConfig() }
            val existingIds = existing.map { it.id }.toSet()
            val onDisk = legacyStore.loadAll()
            val orphans = orphansToImport(existingIds, onDisk)
            if (dao.getMeta(VmConfigDao.KEY_LEGACY_IMPORT_DONE) == null) {
                dao.importLegacy(orphans.map { VmConfigEntity.fromVmConfig(it) })
            } else if (orphans.isNotEmpty()) {
                dao.upsertAll(orphans.map { VmConfigEntity.fromVmConfig(it) })
                AgentFeed.event(
                    "room.orphan_imported",
                    "count" to orphans.size,
                    "vmIds" to orphans.joinToString(",") { it.id },
                )
            }
            migrated.set(true)
            // 回填镜像：存量行补上 config.json，过期镜像以 Room 为准覆盖。
            existing.forEach { mirrorQuietly(it) }
            val knownIds = existingIds + orphans.map { it.id }
            val skipped = layout.vmsDir.listFiles()
                ?.filter { it.isDirectory }
                ?.map { it.name }
                ?.filter { it !in knownIds }
                .orEmpty()
            if (skipped.isNotEmpty()) {
                AgentFeed.event(
                    "room.migration_skipped",
                    "count" to skipped.size,
                    "vmIds" to skipped.joinToString(","),
                )
            }
        }
    }

    suspend fun loadAll(): List<VmConfig> = withContext(Dispatchers.IO) {
        ensureMigrated()
        dao.getAll().map { it.toVmConfig() }
    }

    suspend fun load(id: String): VmConfig? = withContext(Dispatchers.IO) {
        ensureMigrated()
        dao.getById(id)?.toVmConfig()
    }

    suspend fun save(config: VmConfig) {
        withContext(Dispatchers.IO) {
            ensureMigrated()
            dao.upsert(VmConfigEntity.fromVmConfig(config))
            mirrorQuietly(config)
        }
    }

    /** 镜像写失败只记事件：Room 是主存储，保存本身不能因此失败。 */
    private fun mirrorQuietly(config: VmConfig) {
        runCatching { legacyStore.saveMirror(config) }
            .onFailure {
                AgentFeed.event(
                    "room.mirror_failed",
                    "vm" to config.id,
                    "error" to it.toString(),
                )
            }
    }

    /**
     * 删配置行 + 删整台虚拟机的目录（磁盘、日志、vars、镜像），
     * 删 VM 就是删目录，补导入不会把它复活。
     */
    suspend fun delete(id: String) {
        withContext(Dispatchers.IO) {
            ensureMigrated()
            dao.deleteById(id)
            layout.deleteVm(id)
        }
    }

    companion object {
        /** 只补导入 Room 里不存在的 id，绝不覆盖现行行；纯逻辑供单测。 */
        internal fun orphansToImport(
            existingIds: Set<String>,
            onDisk: List<VmConfig>,
        ): List<VmConfig> = onDisk.filter { it.id !in existingIds }
    }
}
