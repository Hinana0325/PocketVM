package dev.pocketvm

import dev.pocketvm.runtime.WindowsUnattend
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Windows 11 兼容性检查自动绕过盘的纯逻辑夹具：
 * autounattend.xml 的内容 + FAT12 1.44 MB 镜像的字节布局（BPB / 双 FAT / LFN 长名 / 簇链）。
 */
class WindowsUnattendTest {

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun fat12Get(fat: ByteArray, cluster: Int): Int {
        val off = cluster + cluster / 2
        val pair = (fat[off].toInt() and 0xFF) or ((fat[off + 1].toInt() and 0xFF) shl 8)
        return if (cluster % 2 == 0) pair and 0xFFF else pair ushr 4
    }

    private fun lfnText(img: ByteArray, off: Int): String {
        val units = ArrayList<Int>()
        for (i in 0 until 5) units += le16(img, off + 1 + 2 * i)
        for (i in 0 until 6) units += le16(img, off + 14 + 2 * i)
        for (i in 0 until 2) units += le16(img, off + 28 + 2 * i)
        return units.takeWhile { it != 0 }.map { it.toChar() }.joinToString("")
    }

    private fun checksum(name: ByteArray): Int {
        var sum = 0
        for (b in name) sum = (((sum and 1) shl 7) + (sum ushr 1) + (b.toInt() and 0xFF)) and 0xFF
        return sum
    }

    @Test
    fun `bypass xml writes the three labconfig values from the windowsPE pass`() {
        val xml = WindowsUnattend.bypassXml()

        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>"))
        assertTrue(xml.contains("pass=\"windowsPE\""))
        assertTrue(xml.contains("name=\"Microsoft-Windows-Setup\""))
        assertTrue(xml.contains("processorArchitecture=\"arm64\""))
        assertTrue(xml.contains("<RunSynchronous>"))
        // 三条命令：TPM、Secure Boot（Check 与别名）。
        assertEquals(3, Regex("<RunSynchronousCommand ").findAll(xml).count())
        assertEquals(3, Regex("HKLM\\\\SYSTEM\\\\Setup\\\\LabConfig").findAll(xml).count())
        assertTrue(xml.contains("/v BypassTPMCheck /t REG_DWORD /d 1"))
        assertTrue(xml.contains("/v BypassSecureBootCheck /t REG_DWORD /d 1"))
        assertTrue(xml.contains("/v BypassSecureBoot /t REG_DWORD /d 1"))
        assertTrue(xml.contains("<Order>1</Order>"))
        assertTrue(xml.contains("<Order>2</Order>"))
        assertTrue(xml.contains("<Order>3</Order>"))
        // 只带 windowsPE 这一段：不写其它无人值守设置，装机流程保持交互。
        assertEquals(1, Regex("<settings ").findAll(xml).count())
        assertEquals(1, Regex("<component ").findAll(xml).count())
        // 跳过「检查更新」：WinPE 没网，动态更新会把安装程序卡在转圈页。
        assertTrue(xml.contains("<DynamicUpdate>"))
        assertTrue(xml.contains("<Enable>false</Enable>"))
        // DynamicUpdate 在 RunSynchronous 之前（与 xsd 的字母序一致）。
        assertTrue(xml.indexOf("<DynamicUpdate>") < xml.indexOf("<RunSynchronous>"))
    }

    @Test
    fun `attaching the answer floppy stays off by default while setup spins`() {
        // 挂/不挂应答盘都停在空白转圈页（run-197fcd18 / run-e0810c8e，2026-12-24 深夜）。
        assertFalse(WindowsUnattend.ATTACH_ENABLED)
    }

    @Test
    fun `attach gate only for windows iso booted from cd with usb enabled`() {
        assertTrue(
            WindowsUnattend.shouldAttach(
                bootFromCd = true,
                isoPresent = true,
                isoNameOrPath = "/images/Windows11_ChinaOnly_arm64_professional_zh-cn_26300_9457.iso",
                usbDisabled = false,
            ),
        )
        assertFalse(WindowsUnattend.shouldAttach(false, true, "Windows11.iso", false))
        assertFalse(WindowsUnattend.shouldAttach(true, true, "archlinux-aarch64.iso", false))
        assertFalse(WindowsUnattend.shouldAttach(true, true, null, false))
        assertFalse(WindowsUnattend.shouldAttach(false, false, null, false))
        assertFalse(WindowsUnattend.shouldAttach(true, true, "Windows11.iso", usbDisabled = true))
        // 路径分隔符两种都认。
        assertTrue(WindowsUnattend.shouldAttach(true, true, "C:\\iso\\WIN11_ARM64.iso", false))
    }

    @Test
    fun `floppy image has a valid fat12 boot sector`() {
        val img = WindowsUnattend.buildFloppyImage()

        assertEquals(WindowsUnattend.IMAGE_BYTES, img.size)
        assertEquals(1_474_560, img.size)
        assertEquals(0xEB, img[0].toInt() and 0xFF)
        assertEquals(0x55, img[510].toInt() and 0xFF)
        assertEquals(0xAA, img[511].toInt() and 0xFF)
        assertEquals(512, le16(img, 11))
        assertEquals(1, img[13].toInt())
        assertEquals(1, le16(img, 14))
        assertEquals(2, img[16].toInt())
        assertEquals(224, le16(img, 17))
        assertEquals(2880, le16(img, 19))
        assertEquals(0xF0, img[21].toInt() and 0xFF)
        assertEquals(9, le16(img, 22))
        assertEquals(18, le16(img, 24))
        assertEquals(2, le16(img, 26))
        assertEquals(0x29, img[38].toInt() and 0xFF)
        assertEquals("FAT12   ", String(img, 54, 8, Charsets.US_ASCII))
    }

    @Test
    fun `both fat copies are identical and chain clusters from two to eoc`() {
        val img = WindowsUnattend.buildFloppyImage()
        val fat1 = img.copyOfRange(512, 512 + 9 * 512)
        val fat2 = img.copyOfRange(10 * 512, 10 * 512 + 9 * 512)
        assertArrayEquals(fat1, fat2)

        assertEquals(0xFF0, fat12Get(fat1, 0))
        assertEquals(0xFFF, fat12Get(fat1, 1))
        val clusters = (WindowsUnattend.bypassXml().toByteArray(Charsets.UTF_8).size + 511) / 512
        assertTrue("xml 至少占一个簇", clusters >= 1)
        for (c in 2 until 2 + clusters - 1) assertEquals(c + 1, fat12Get(fat1, c))
        assertEquals(0xFFF, fat12Get(fat1, 2 + clusters - 1))
    }

    @Test
    fun `root directory carries the long name and its short alias`() {
        val img = WindowsUnattend.buildFloppyImage()
        val root = 19 * 512

        // 两个 LFN 项（倒序：尾段 0x42 在前，首段 0x01 在后）+ 一条 8.3 目录项。
        assertEquals(0x42, img[root].toInt() and 0xFF)
        assertEquals(0x0F, img[root + 11].toInt() and 0xFF)
        assertEquals(0x01, img[root + 32].toInt() and 0xFF)
        assertEquals(0x0F, img[root + 32 + 11].toInt() and 0xFF)

        val short = img.copyOfRange(root + 64, root + 64 + 11)
        assertEquals("AUTOUN~1XML", String(short, Charsets.US_ASCII))
        assertEquals(0x20, img[root + 64 + 11].toInt() and 0xFF)
        assertEquals(2, le16(img, root + 64 + 26))

        val cs = checksum(short)
        assertEquals(cs, img[root + 13].toInt() and 0xFF)
        assertEquals(cs, img[root + 32 + 13].toInt() and 0xFF)
        assertEquals("xml", lfnText(img, root))
        assertEquals("autounattend.", lfnText(img, root + 32))
    }

    @Test
    fun `file read back through the cluster chain equals the xml`() {
        val img = WindowsUnattend.buildFloppyImage()
        val root = 19 * 512
        val size = le32(img, root + 64 + 28)
        var cluster = le16(img, root + 64 + 26)
        val fat = img.copyOfRange(512, 512 + 9 * 512)

        val out = java.io.ByteArrayOutputStream()
        var guard = 0
        while (cluster in 2 until 0xFF8 && guard < 64) {
            out.write(img, (33 + cluster - 2) * 512, 512)
            cluster = fat12Get(fat, cluster)
            guard++
        }
        val expected = WindowsUnattend.bypassXml().toByteArray(Charsets.UTF_8)
        assertEquals(expected.size, size)
        assertArrayEquals(expected, out.toByteArray().copyOfRange(0, size))
        assertTrue("簇链要收在 EOC：$cluster", cluster >= 0xFF8)
        // 文件尾巴之外的数据区保持全零。
        val used = 33 * 512 + ((size + 511) / 512) * 512
        assertTrue(img.copyOfRange(used, img.size).all { it.toInt() == 0 })
    }
}