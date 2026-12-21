package dev.pocketvm

import dev.pocketvm.core.config.VmConfigStore
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.data.VmConfigRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * issue #4 配置镜像：卸载重装后复制回来的 vms/ 目录靠 config.json
 * 镜像被重新识别。测镜像往返、原子写无残留、损坏/串目录跳过、
 * 孤儿补导入只补缺失不覆盖现行行。
 */
class VmConfigMirrorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun config(id: String = "vm-1") = VmConfig(
        id = id,
        name = "Alpine",
        cpuCores = 2,
        memoryMb = 2048,
        isoPath = "/storage/emulated/0/Android/data/dev.pocketvm/files/images/alpine.iso",
        enableTpm = true,
        createdAtEpochMs = 123456789L,
    )

    @Test
    fun `镜像写后读回与原配置全等且无临时残留`() {
        val file = File(temp.root, "vms/vm-1/config.json")
        VmConfigStore.writeMirror(file, config())
        assertEquals(config(), VmConfigStore.loadFrom(file, "vm-1"))
        assertFalse(File(file.parentFile, "config.json.tmp").exists())
    }

    @Test
    fun `镜像覆盖旧文件`() {
        val file = File(temp.root, "vms/vm-1/config.json")
        VmConfigStore.writeMirror(file, config())
        val updated = config().copy(name = "Alpine 3.25", memoryMb = 4096)
        VmConfigStore.writeMirror(file, updated)
        assertEquals(updated, VmConfigStore.loadFrom(file, "vm-1"))
    }

    @Test
    fun `损坏或 id 与目录名不一致的镜像被跳过`() {
        val dir = File(temp.root, "vms/vm-1").apply { mkdirs() }
        val file = File(dir, "config.json")
        file.writeText("{not json")
        assertNull(VmConfigStore.loadFrom(file, "vm-1"))
        VmConfigStore.writeMirror(file, config(id = "vm-other"))
        assertNull(VmConfigStore.loadFrom(file, "vm-1"))
        assertEquals(config(id = "vm-other"), VmConfigStore.loadFrom(file, "vm-other"))
    }

    @Test
    fun `扫描目录只收可读镜像`() {
        val vms = File(temp.root, "vms")
        VmConfigStore.writeMirror(File(vms, "vm-1/config.json"), config("vm-1"))
        File(vms, "vm-orphan").mkdirs() // 只有磁盘、没有镜像的孤儿目录
        File(vms, "vm-broken").mkdirs()
        File(vms, "vm-broken/config.json").writeText("[]")
        val loaded = VmConfigStore.loadAllFrom(vms)
        assertEquals(listOf("vm-1"), loaded.map { it.id })
    }

    @Test
    fun `孤儿补导入只补缺失不覆盖现行行`() {
        val onDisk = listOf(
            config("vm-1").copy(name = "过期镜像"),
            config("vm-2"),
        )
        val orphans = VmConfigRepository.orphansToImport(setOf("vm-1"), onDisk)
        assertEquals(listOf("vm-2"), orphans.map { it.id })
        assertTrue(VmConfigRepository.orphansToImport(setOf("vm-1", "vm-2"), onDisk).isEmpty())
        assertEquals(2, VmConfigRepository.orphansToImport(emptySet(), onDisk).size)
    }
}
