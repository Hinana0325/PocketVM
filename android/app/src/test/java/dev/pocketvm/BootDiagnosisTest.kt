package dev.pocketvm

import dev.pocketvm.runtime.BootDiagnosis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 引导失败识别的夹具全部是**真机串口原文**（小米 14 Pro，2026-12-23，
 * `vm/runs/run-6e78ca84.serial.log`）。改成「看起来差不多的」样例就等于
 * 放弃这份证据，别这么干。
 */
class BootDiagnosisTest {

    private val realDeviceNoBoot = """
        === PocketVM serial console capture ===
        BdsDxe: loading Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        BdsDxe: starting Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0)
        BdsDxe: failed to start Boot0002 "UEFI QEMU QEMU USB HARDDRIVE 1-0000:00:01.0-3" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x2,0x0): Time out
        BdsDxe: failed to load Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1" from PciRoot(0x0)/Pci(0x2,0x0)/NVMe(0x1,00-00-00-00-00-00-00-00): Not Found
        BdsDxe: No bootable option or device was found.
        BdsDxe: Press any key to enter the Boot Manager Menu.
    """.trimIndent()

    @Test
    fun `real device no boot log is attributed to the install media timeout`() {
        val hint = BootDiagnosis.classify(realDeviceNoBoot)

        assertEquals("no_boot_media_timeout", hint?.key)
        assertTrue(hint!!.label.contains("安装盘启动超时"))
        // 处置必须落在「画面」上：那 5 秒的提示不进串口，只看得见画面。
        assertTrue(hint.detail.contains("画面"))
        assertTrue(hint.detail.contains("5 秒"))
    }

    @Test
    fun `empty disk without a timeout is not blamed on the media`() {
        val tail = """
            BdsDxe: failed to load Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1": Not Found
            BdsDxe: No bootable option or device was found.
        """.trimIndent()

        assertEquals("no_boot_media_empty", BootDiagnosis.classify(tail)?.key)
    }

    @Test
    fun `give up without any attribution stays generic`() {
        val tail = "BdsDxe: No bootable option or device was found."

        val hint = BootDiagnosis.classify(tail)
        assertEquals("no_boot_media", hint?.key)
        assertTrue(hint!!.detail.contains("Boot Manager"))
    }

    @Test
    fun `boot manager wait alone is enough`() {
        val tail = "BdsDxe: Press any key to enter the Boot Manager Menu."

        assertEquals("no_boot_media", BootDiagnosis.classify(tail)?.key)
    }

    /**
     * 反例：正常引导也会先试几个空启动项。此刻若报「没有可引导设备」，
     * 用户会在系统正在起来的时候被劝去改配置。
     */
    @Test
    fun `normal boot attempts are not reported as a failure`() {
        val tail = """
            BdsDxe: loading Boot0001 "UEFI QEMU QEMU USB HARDDRIVE" from PciRoot(0x0)/Pci(0x1,0x0)/USB(0x1,0x0)
            BdsDxe: failed to load Boot0001 "UEFI QEMU QEMU USB HARDDRIVE": Not Found
            BdsDxe: loading Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1"
            BdsDxe: starting Boot0003 "UEFI QEMU NVMe Ctrl PVMDISK0 1"
            Windows Boot Manager
        """.trimIndent()

        assertNull(BootDiagnosis.classify(tail))
    }

    /** 超时句单独出现也不算——内核正常往下走时它也可能留在尾部。 */
    @Test
    fun `timeout line alone is not a verdict`() {
        val tail = "BdsDxe: failed to start Boot0002 \"UEFI QEMU QEMU USB HARDDRIVE\": Time out"

        assertNull(BootDiagnosis.classify(tail))
    }

    @Test
    fun `empty console has nothing to say`() {
        assertNull(BootDiagnosis.classify(""))
        assertNull(BootDiagnosis.classify("=== PocketVM serial console capture ===\n"))
    }
}
