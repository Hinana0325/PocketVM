package dev.pocketvm

import dev.pocketvm.work.LogCleanup
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * P2.6：清理的真实文件系统路径。
 *
 * [LogCleanupWorker] 本身是 WorkManager 的薄壳，`doWork()` 需要 Android
 * Context 与 WorkerParameters；真正会删错东西的是 [LogCleanup.run]。
 * 这里用临时目录跑同一套逻辑，覆盖：
 * - 90 天前、且不在最近 20 组的运行日志整组删除；
 * - 最近 20 组即使很旧也保留；
 * - 日志目录 / images / firmware / VM 目录顶层的过期 .part、.tmp；
 * - disk.qcow2、config.json 等非日志文件永不触碰。
 */
class LogCleanupWorkerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val nowMs = 1_800_000_000_000L
    private val dayMs = 24L * 60 * 60 * 1000

    private fun makeFile(file: File, ageMs: Long, bytes: Int = 100) {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(bytes) { 1 })
        check(file.setLastModified(nowMs - ageMs)) { "无法设置 mtime: $file" }
    }

    private fun makeRunSet(logDir: File, id: String, ageMs: Long) {
        makeFile(File(logDir, "run-$id.log"), ageMs)
        makeFile(File(logDir, "run-$id.serial.log"), ageMs)
        makeFile(File(logDir, "run-$id.watchdog.jsonl"), ageMs)
        makeFile(File(logDir, "run-$id.json"), ageMs)
    }

    @Test
    fun `run deletes old run sets but keeps the latest twenty and non-log files`() {
        val vmsDir = File(temp.root, "vms").apply { mkdirs() }
        val vmDir = File(vmsDir, "vm-a").apply { mkdirs() }
        val logDir = File(vmDir, "logs").apply { mkdirs() }

        // 25 组：越靠后的越新。100 天前，最新 20 组保留，最旧 5 组删除。
        for (i in 1..25) {
            makeRunSet(logDir, "%04d".format(i), 100L * dayMs - i * 1000L)
        }
        val protectedDisk = File(vmDir, "disk.qcow2").apply { writeText("disk") }
        val protectedConfig = File(vmDir, "config.json").apply { writeText("{}") }
        makeFile(File(logDir, "run-0001.json.tmp"), 2L * dayMs)
        val freshTmp = File(logDir, "run-fresh.json.tmp").apply {
            makeFile(this, 60L * 60 * 1000)
        }
        makeFile(File(vmDir, "disk.qcow2.part"), 2L * dayMs)

        val imagesDir = File(temp.root, "images").apply { mkdirs() }
        val firmwareDir = File(temp.root, "firmware").apply { mkdirs() }
        makeFile(File(imagesDir, "win11.iso.123.part"), 2L * dayMs)
        makeFile(File(firmwareDir, "QEMU_EFI.fd.part"), 2L * dayMs)

        val report = LogCleanup.run(vmsDir, imagesDir, firmwareDir, nowMs)

        assertEquals(5, report.deletedRunSets)
        assertEquals(4, report.deletedTempFiles)
        assertEquals(24, report.deletedFiles)
        assertEquals(24L * 100, report.freedBytes)
        assertFalse(File(logDir, "run-0001.log").exists())
        assertFalse(File(logDir, "run-0005.json").exists())
        assertTrue(File(logDir, "run-0006.log").exists())
        assertTrue(File(logDir, "run-0025.serial.log").exists())
        assertTrue("最近 20 组必须保留", File(logDir, "run-0025.json").exists())
        assertTrue("新的 .tmp 不能当孤儿清掉", freshTmp.exists())
        assertTrue("磁盘不能碰", protectedDisk.exists())
        assertTrue("配置不能碰", protectedConfig.exists())
        assertFalse("过期 .tmp 应清掉", File(logDir, "run-0001.json.tmp").exists())
        assertFalse(File(imagesDir, "win11.iso.123.part").exists())
        assertFalse(File(firmwareDir, "QEMU_EFI.fd.part").exists())
        assertFalse(File(vmDir, "disk.qcow2.part").exists())
    }

    @Test
    fun `run with fewer than twenty runs keeps every run set`() {
        val vmsDir = File(temp.root, "vms").apply { mkdirs() }
        val vmDir = File(vmsDir, "vm-b").apply { mkdirs() }
        val logDir = File(vmDir, "logs").apply { mkdirs() }
        for (i in 1..5) {
            makeRunSet(logDir, "%04d".format(i), 200L * dayMs)
        }

        val report = LogCleanup.run(vmsDir, File(temp.root, "images"), File(temp.root, "firmware"), nowMs)

        assertEquals(0, report.deletedRunSets)
        assertEquals(0, report.deletedFiles)
        assertTrue(File(logDir, "run-0001.log").exists())
        assertTrue(File(logDir, "run-0005.json").exists())
    }
}
