package dev.pocketvm

import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.storage.CheckOutcome
import dev.pocketvm.storage.DiskProvisioner
import dev.pocketvm.storage.DiskResult
import dev.pocketvm.storage.Qcow2Creator
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * P2.6：磁盘创建与自检回退。
 *
 * 真机上同时存在两条路径：打包了 `qemu-img` 时优先用它；没有时用
 * [Qcow2Creator] 写同样的 qcow2。测试通过 `DiskProvisioner(null)` 直接
 * 走「没有 qemu-img」的分支，不需要 Android Context 或真实 qemu-img。
 */
class DiskProvisionerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val config = VmConfig(
        id = "test-vm",
        name = "测试虚拟机",
        diskSizeGb = 1,
    )

    private fun ready(result: DiskResult): DiskResult.Ready {
        assertTrue("期望 Ready，实际 $result", result is DiskResult.Ready)
        return result as DiskResult.Ready
    }

    @Test
    fun `ensure without qemu-img creates a valid thin qcow2`() {
        val disk = File(temp.root, "vm/disk.qcow2")
        val provisioner = DiskProvisioner(null)

        val result = ready(provisioner.ensure(config, disk))

        assertTrue("文件应存在", disk.isFile)
        assertTrue("应写 qcow2 魔数", Qcow2Creator.isQcow2(disk))
        assertEquals("qcow2", result.format)
        assertTrue("应标记为新建", result.created)
        assertEquals(1L * 1024 * 1024 * 1024, Qcow2Creator.virtualSize(disk)!!)
        // 1 GB 虚拟盘只占 4 个 64 KiB 元数据簇，不是 1 GB 实体文件。
        assertEquals(256L * 1024, disk.length())
    }

    @Test
    fun `ensure reuses an existing disk without rewriting it`() {
        val disk = File(temp.root, "existing.qcow2")
        Qcow2Creator.create(disk, 1L * 1024 * 1024 * 1024)
        val before = disk.length()

        val result = ready(DiskProvisioner(null).ensure(config, disk))

        assertEquals("qcow2", result.format)
        assertFalse("已有盘不应标记为新建", result.created)
        assertEquals(before, disk.length())
    }

    @Test
    fun `ensure detects an existing raw image instead of claiming qcow2`() {
        val disk = temp.newFile("legacy.raw").apply { writeText("raw image") }

        val result = ready(DiskProvisioner(null).ensure(config, disk))

        assertEquals("raw", result.format)
        assertFalse(result.created)
        assertEquals("raw image", disk.readText())
    }

    @Test
    fun `ensure falls back when the packaged qemu-img cannot run`() {
        val disk = File(temp.root, "vm/disk.qcow2")
        val missingQemuImg = File(temp.root, "qemu-img-not-here")

        val result = ready(DiskProvisioner(missingQemuImg).ensure(config, disk))

        assertTrue("qemu-img 失败后仍应创建 qcow2", Qcow2Creator.isQcow2(disk))
        assertEquals("qcow2", result.format)
        assertTrue(result.created)
    }

    @Test
    fun `check without qemu-img reports structural skip for a healthy image`() {
        val disk = File(temp.root, "healthy.qcow2")
        Qcow2Creator.create(disk, 64L * 1024 * 1024 * 1024)

        val result = DiskProvisioner(null).check(disk)

        assertEquals(CheckOutcome.SKIPPED, result.outcome)
        assertTrue("应说明只做了结构校验", result.detail.orEmpty().contains("结构校验"))
    }

    @Test
    fun `check without qemu-img flags a truncated image as broken`() {
        val disk = File(temp.root, "truncated.qcow2")
        Qcow2Creator.create(disk, 64L * 1024 * 1024 * 1024)
        RandomAccessFile(disk, "rw").use { it.setLength(100) }

        val result = DiskProvisioner(null).check(disk)

        assertEquals(CheckOutcome.BROKEN, result.outcome)
        assertTrue("应指出文件长度不足", result.detail.orEmpty().contains("不足"))
    }

    @Test
    fun `check treats a missing or empty disk as clean`() {
        val missing = File(temp.root, "missing.qcow2")
        val empty = temp.newFile("empty.qcow2")

        assertEquals(CheckOutcome.CLEAN, DiskProvisioner(null).check(missing).outcome)
        assertEquals(CheckOutcome.CLEAN, DiskProvisioner(null).check(empty).outcome)
    }

    @Test
    fun `usedBytes reports actual flash usage rather than virtual size`() {
        val disk = File(temp.root, "thin.qcow2")
        Qcow2Creator.create(disk, 64L * 1024 * 1024 * 1024)

        assertEquals(256L * 1024, DiskProvisioner(null).usedBytes(disk))
    }
}
