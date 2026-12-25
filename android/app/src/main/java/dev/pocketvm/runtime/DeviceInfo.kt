package dev.pocketvm.runtime

import android.os.Build
import android.system.Os
import android.system.OsConstants

/**
 * Physical facts about the phone that actually change how QEMU behaves.
 *
 * Recorded in diagnostics and shown in the environment card because "it works on
 * one Snapdragon and not another" is usually one of these: SoC generation, page
 * size (16 KB devices need 16 KB-aligned ELF segments), or available RAM.
 */
object DeviceInfo {

    /** e.g. "Qualcomm SM8650" / "QCOM SM8650"; falls back to Build.HARDWARE. */
    fun socLabel(): String {
        val maker = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        val parts = listOfNotNull(maker?.takeIf { it.isNotBlank() && it != "unknown" },
            model?.takeIf { it.isNotBlank() && it != "unknown" })
        return if (parts.isEmpty()) Build.HARDWARE else parts.joinToString(" ")
    }

    /** Page size in KiB. 4 on most phones, 16 on newer kernels. */
    fun pageSizeKb(): Long = runCatching {
        Os.sysconf(OsConstants._SC_PAGESIZE) / 1024
    }.getOrDefault(0L)

    /**
     * 页大小读得出来就应该尝试静态探针（`libpvm-probe.so`）。
     *
     * 探针已按 16 KB 重排（`p_align=0x4000`），4 KB 与 16 KB 页设备都能直接 exec；
     * 旧注释里「16 KB 设备一律跳过」的前提已不成立。能否真的在本机加载由
     * [elfLoadsCompatible] 按探针自身的 ELF 段对齐判断（64 KB 页设备、或将来误换回
     * 4 KB 对齐的探针时会自动跳过），不把「探针对齐不兼容」误报成「静态链接不可用」。
     */
    fun shouldProbeStaticExec(pageSizeKb: Long): Boolean = pageSizeKb > 0

    /**
     * ELF64 小端文件的全部 PT_LOAD 是否满足 [pageSizeBytes] 页大小下 linker64 的加载要求：
     * `p_align >= pageSizeBytes` 且 `(p_vaddr - p_offset) % pageSizeBytes == 0`。
     * 与 `scripts/elf-page-align.py --check`、Gradle `verifyElfPageAlign` 同一口径。
     * 非 ELF64、没有 PT_LOAD、或头/段越界一律返回 false（证明不了能加载就不 exec）。
     */
    fun elfLoadsCompatible(elf: ByteArray, pageSizeBytes: Long): Boolean {
        if (pageSizeBytes <= 0) return false
        if (elf.size < 64) return false
        if ((elf[0].toInt() and 0xff) != 0x7f || elf[1] != 'E'.code.toByte() ||
            elf[2] != 'L'.code.toByte() || elf[3] != 'F'.code.toByte()
        ) return false
        if (elf[4].toInt() != 2 || elf[5].toInt() != 1) return false // ELFCLASS64, little-endian

        fun u16(o: Int): Long = (elf[o].toLong() and 0xff) or ((elf[o + 1].toLong() and 0xff) shl 8)
        fun u32(o: Int): Long = u16(o) or (u16(o + 2) shl 16)
        fun u64(o: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) v = (v shl 8) or (elf[o + i].toLong() and 0xff)
            return v
        }

        val phoff = u64(32)
        val phentsize = u16(54)
        val phnum = u16(56)
        if (phentsize < 56 || phnum == 0L || phnum > 4096) return false
        if (phoff < 0 || phoff + phnum * phentsize > elf.size) return false

        var loads = 0
        for (i in 0 until phnum.toInt()) {
            val base = (phoff + i * phentsize).toInt()
            if (u32(base) != 1L) continue // PT_LOAD
            val offset = u64(base + 8)
            val vaddr = u64(base + 16)
            val align = u64(base + 48)
            if (align < pageSizeBytes) return false
            val diff = (vaddr - offset) % pageSizeBytes
            if (diff != 0L) return false
            loads++
        }
        return loads > 0
    }

    fun abi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"

    /** Coarse vendor bucket, used only for diagnostics text. */
    fun vendor(): String = Build.MANUFACTURER
}
