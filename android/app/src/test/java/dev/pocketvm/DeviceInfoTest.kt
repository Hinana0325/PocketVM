package dev.pocketvm

import dev.pocketvm.runtime.CapabilityProbe
import dev.pocketvm.runtime.DeviceInfo
import dev.pocketvm.runtime.ProbeSeverity
import dev.pocketvm.runtime.ProbeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DeviceInfoTest {

    @Test
    fun `static probe is attempted on every known page size`() {
        // 探针已按 16 KB 重排；4 KB / 16 KB 设备都应尝试，能否 exec 由探针 ELF 自身对齐决定。
        assertTrue(DeviceInfo.shouldProbeStaticExec(4))
        assertTrue(DeviceInfo.shouldProbeStaticExec(16))
        assertTrue(DeviceInfo.shouldProbeStaticExec(64))
        assertFalse(DeviceInfo.shouldProbeStaticExec(0))
        assertFalse(DeviceInfo.shouldProbeStaticExec(-1))
    }

    @Test
    fun `packaged probe ELF is loadable on 4 KB and 16 KB page devices`() {
        val probe = listOf(
            File("src/main/jniLibs/arm64-v8a/libpvm-probe.so"),
            File("app/src/main/jniLibs/arm64-v8a/libpvm-probe.so"),
        ).firstOrNull { it.isFile }
        assumeTrue("找不到 libpvm-probe.so（不在模块目录下运行？）", probe != null)
        val bytes = probe!!.readBytes()
        assertTrue("探针应满足 4 KB 页对齐", DeviceInfo.elfLoadsCompatible(bytes, 4 * 1024))
        assertTrue("探针应满足 16 KB 页对齐", DeviceInfo.elfLoadsCompatible(bytes, 16 * 1024))
        // 探针没有按 64 KB 对齐（p_align=0x4000），应被判定为不兼容 → 跳过探针。
        assertFalse(DeviceInfo.elfLoadsCompatible(bytes, 64 * 1024))
    }

    @Test
    fun `elfLoadsCompatible checks alignment and congruence of every PT_LOAD`() {
        val aligned = elf64(listOf(Triple(0L, 0L, 0x4000L), Triple(0x4000L, 0x8000L, 0x4000L)))
        assertTrue(DeviceInfo.elfLoadsCompatible(aligned, 4 * 1024))
        assertTrue(DeviceInfo.elfLoadsCompatible(aligned, 16 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible(aligned, 64 * 1024))

        // p_align 不足：4 KB 对齐的旧探针在 16 KB 页上被 linker64 拒绝。
        val smallAlign = elf64(listOf(Triple(0L, 0L, 0x1000L)))
        assertTrue(DeviceInfo.elfLoadsCompatible(smallAlign, 4 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible(smallAlign, 16 * 1024))

        // p_align 够大但 p_offset 与 p_vaddr 对 16 KB 不同余——同样会被拒绝。
        val notCongruent = elf64(listOf(Triple(0L, 0L, 0x4000L), Triple(0x5000L, 0x8000L, 0x4000L)))
        assertTrue(DeviceInfo.elfLoadsCompatible(notCongruent, 4 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible(notCongruent, 16 * 1024))

        // 非 ELF / 空文件 / 没有 PT_LOAD：证明不了能加载就不 exec。
        assertFalse(DeviceInfo.elfLoadsCompatible(ByteArray(0), 4 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible("not an elf".toByteArray(), 4 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible(elf64(emptyList()), 4 * 1024))
        assertFalse(DeviceInfo.elfLoadsCompatible(aligned, 0))
    }

    @Test
    fun `page size capability item is informational and never blocks`() {
        val p16 = CapabilityProbe.pageSizeItem(16)
        assertEquals(ProbeSeverity.WARNING, p16.severity)
        assertEquals(ProbeStatus.PASS, p16.status)
        assertTrue(p16.reason.contains("16 KB"))

        val p4 = CapabilityProbe.pageSizeItem(4)
        assertEquals(ProbeStatus.PASS, p4.status)
        assertTrue(p4.reason.contains("4 KB"))

        // 64 KB 等超出验证范围的页大小只标未知，不硬拦。
        val p64 = CapabilityProbe.pageSizeItem(64)
        assertEquals(ProbeStatus.UNKNOWN, p64.status)

        // 传 null 时不显示该项（与「读不到页大小」区分）。
        val none = CapabilityProbe.environmentReport(
            deviceMemoryMb = 8192,
            executorReady = true,
            executorDetail = "QEMU 11.1.2",
            vms = listOf("Win11" to 4096),
        )
        assertFalse(none.items.any { it.id == "pageSize" })

        val withPage = CapabilityProbe.environmentReport(
            deviceMemoryMb = 8192,
            executorReady = true,
            executorDetail = "QEMU 11.1.2",
            vms = listOf("Win11" to 4096),
            pageSizeKb = 16,
        )
        assertEquals(1, withPage.items.count { it.id == "pageSize" })
        assertFalse(withPage.blocked)
    }

    /** 最小 ELF64 小端头 + 若干 PT_LOAD（只写对齐校验用到的字段）。 */
    private fun elf64(loads: List<Triple<Long, Long, Long>>): ByteArray {
        val phoff = 64
        val phentsize = 56
        val b = ByteArray(phoff + loads.size * phentsize)
        b[0] = 0x7f
        b[1] = 'E'.code.toByte()
        b[2] = 'L'.code.toByte()
        b[3] = 'F'.code.toByte()
        b[4] = 2 // ELFCLASS64
        b[5] = 1 // little-endian
        putU64(b, 32, phoff.toLong())
        putU16(b, 54, phentsize)
        putU16(b, 56, loads.size)
        loads.forEachIndexed { i, (offset, vaddr, align) ->
            val base = phoff + i * phentsize
            putU32(b, base, 1) // PT_LOAD
            putU64(b, base + 8, offset)
            putU64(b, base + 16, vaddr)
            putU64(b, base + 48, align)
        }
        return b
    }

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xff).toByte()
        b[off + 1] = ((v ushr 8) and 0xff).toByte()
    }

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }

    private fun putU64(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }
}