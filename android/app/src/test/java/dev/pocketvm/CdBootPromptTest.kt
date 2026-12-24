package dev.pocketvm

import dev.pocketvm.runtime.CdBootPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「按任意键从 CD 启动」自动应答的纯逻辑夹具。
 *
 * 正例串口原文取自**真机**（小米 14 Pro，2026-12-23，`run-6e78ca84.serial.log`）：
 * 固件把 USB 光驱叫作 `USB HARDDRIVE`，`starting` 之后 15 秒内就走到 `Time out`。
 */
class CdBootPromptTest {

    private val realDeviceNoBoot = """
        === PocketVM serial console capture ===
        BdsDxe: loading Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        BdsDxe: starting Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        BdsDxe: failed to start Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0): Time out
        BdsDxe: failed to load Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1" from PciRoot(0x0)/Pci(0x2,0x0)/NVMe(0x1,00-00-00-00-00-00-00-00): Not Found
        BdsDxe: No bootable option or device was found.
        BdsDxe: Press any key to enter the Boot Manager Menu.
    """.trimIndent()

    /** 真机原文里 `starting Boot0002 … USB HARDDRIVE` 就是触发点，`Time out` 就是没赶上的证据。 */
    @Test
    fun `real device log triggers on the usb cd loader and shows the timeout`() {
        assertTrue(CdBootPrompt.isCdLoaderStarting(realDeviceNoBoot))
        assertTrue(CdBootPrompt.timeoutSeen(realDeviceNoBoot))
        assertEquals("ret", CdBootPrompt.ENTER_QCODE)
    }

    /** `loading` 行先到、`starting` 行后到：只有后者才算 CD 加载器已经跑起来。 */
    @Test
    fun `loading line alone does not trigger`() {
        val tail = """
            BdsDxe: loading Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        """.trimIndent()

        assertFalse(CdBootPrompt.isCdLoaderStarting(tail))
        assertFalse(CdBootPrompt.timeoutSeen(tail))
    }

    /** 反例：NVMe 上的磁盘启动项不是 CD，往它身上敲回车只会打扰已装好的系统。 */
    @Test
    fun `nvme disk boot option is not the cd loader`() {
        val tail = """
            BdsDxe: loading Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1" from PciRoot(0x0)/Pci(0x2,0x0)/NVMe(0x1,00-00-00-00-00-00-00-00)
            BdsDxe: starting Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1" from PciRoot(0x0)/Pci(0x2,0x0)/NVMe(0x1,00-00-00-00-00-00-00-00)
        """.trimIndent()

        assertFalse(CdBootPrompt.isCdLoaderStarting(tail))
    }

    /** 其它光驱总线（USB 被禁 / 降级 virtio-scsi）在 edk2 里的描述是 CD-ROM。 */
    @Test
    fun `scsi cdrom descriptor also triggers`() {
        val tail = "BdsDxe: starting Boot0001 \"UEFI QEMU QEMU CD-ROM 2.5+\" from PciRoot(0x0)/Pci(0x3,0x0)/Scsi(0x0,0x1)\r\n"

        assertTrue(CdBootPrompt.isCdLoaderStarting(tail))
    }

    /** 尾部里先出现别的启动项、后出现 CD：多行扫描要能找到后面的那行。 */
    @Test
    fun `earlier non-cd starting line does not hide a later cd line`() {
        val tail = """
            BdsDxe: starting Boot0001 "EFI Internal Shell" from Fv(7CB8BDC9-F8EB-4F34-AAEA-3EE4AF6516A1)/FvFile(7C04A583-9E3E-4F1C-AD65-E05268D0B4D1)
            BdsDxe: starting Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        """.trimIndent()

        assertTrue(CdBootPrompt.isCdLoaderStarting(tail))
    }

    @Test
    fun `empty console has no cd loader and no timeout`() {
        assertFalse(CdBootPrompt.isCdLoaderStarting(""))
        assertFalse(CdBootPrompt.isCdLoaderStarting("=== PocketVM serial console capture ===\n"))
        assertFalse(CdBootPrompt.timeoutSeen(""))
        assertEquals(0, CdBootPrompt.cdLoaderStartCount(""))
    }

    /**
     * 真机一轮里那一行只出现一次 → 计数 1；机器自己重启（安装程序退出 → 复位）后固件
     * 又打一行 → 计数 2。watcher 靠「次数变多」认出「固件又点了一次安装盘」，对每一轮
     * 重新问虚拟盘是否还空（见 SerialRescueWatcher.run）。
     */
    @Test
    fun `cd loader start count increments once per firmware boot attempt`() {
        assertEquals(1, CdBootPrompt.cdLoaderStartCount(realDeviceNoBoot))

        val restarted = realDeviceNoBoot + "\n" + realDeviceNoBoot
        assertEquals(2, CdBootPrompt.cdLoaderStartCount(restarted))

        // NVMe 的 starting 行不算进 CD 启动次数。
        val nvme = "BdsDxe: starting Boot0003 \"UEFI QEMU NVMe Ctrl PVMDISK0 1\" from PciRoot(0x0)/Pci(0x2,0x0)/NVMe(0x1,00-00-00-00-00-00-00-00)\r\n"
        assertEquals(1, CdBootPrompt.cdLoaderStartCount(nvme + "\n" + realDeviceNoBoot))
    }

    /**
     * 时刻表必须踩得住提示窗口：真机提示窗口约 5 秒，只要出现时刻落在
     * 串口 `starting` 行之后 0–6 秒的任意位置，至少有一次回车在窗口内。
     */
    @Test
    fun `press schedule covers every prompt onset up to six seconds`() {
        val offsets = CdBootPrompt.PRESS_OFFSETS_MS

        assertTrue("首键不能太晚：${offsets.first()}ms", offsets.first() <= 1_000L)
        assertTrue("末键要覆盖到 6.5s 之后：${offsets.last()}ms", offsets.last() >= 6_500L)
        assertTrue("末键别拖进安装界面：${offsets.last()}ms", offsets.last() <= 10_000L)
        offsets.zipWithNext { a, b ->
            assertTrue("时刻表必须严格递增：$a -> $b", b > a)
            assertTrue("步长要小于提示窗口 5s：$a -> $b", b - a <= 5_000L)
        }
        for (onset in 0L..6_000L step 100L) {
            val hit = offsets.any { it in onset..(onset + 5_000L) }
            assertTrue("提示在 +${onset}ms 出现时没有任何一次回车落在窗口内", hit)
        }
    }

    @Test
    fun `auto answer only when booting from an attached cd on a disk without a system`() {
        val freshQcow2 = 393_216L // 真机新建的 256 GB 空盘在宿主上的文件大小
        val installed = 5L * 1024 * 1024 * 1024

        assertTrue(CdBootPrompt.autoAnswerEnabled(bootFromCd = true, isoPresent = true, diskUsedBytes = 0L))
        assertTrue(CdBootPrompt.autoAnswerEnabled(bootFromCd = true, isoPresent = true, diskUsedBytes = freshQcow2))
        assertFalse(CdBootPrompt.autoAnswerEnabled(bootFromCd = true, isoPresent = true, diskUsedBytes = installed))
        // 不从 CD 启动 / 没有 ISO：没有可应答的提示
        assertFalse(CdBootPrompt.autoAnswerEnabled(bootFromCd = false, isoPresent = true, diskUsedBytes = 0L))
        assertFalse(CdBootPrompt.autoAnswerEnabled(bootFromCd = true, isoPresent = false, diskUsedBytes = 0L))
    }

    @Test
    fun `installed threshold follows the four gib boundary`() {
        assertFalse(CdBootPrompt.looksInstalled(0L))
        assertFalse(CdBootPrompt.looksInstalled(CdBootPrompt.INSTALLED_DISK_BYTES))
        assertTrue(CdBootPrompt.looksInstalled(CdBootPrompt.INSTALLED_DISK_BYTES + 1L))
    }
}