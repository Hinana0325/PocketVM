package dev.pocketvm

import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.storage.FirmwareManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * issue #4 闪退修复的纯逻辑单测：
 * - 默认固件显式优先级（TPM 关用普通版，绝不靠文件名排序选 TPM2 版）；
 * - VNC 脏区与画布取交集（分辨率切换瞬间越界不崩）。
 */
class Issue4FixTest {

    private val bundled = listOf(
        File("/fw/${FirmwareManager.TPM2_FIRMWARE}"),
        File("/fw/${FirmwareManager.PLAIN_FIRMWARE}"),
        File("/fw/${FirmwareManager.FALLBACK_FIRMWARE}"),
    )

    @Test
    fun `TPM 关时默认固件是普通版不是排序第一的 TPM2 版`() {
        assertEquals(
            FirmwareManager.PLAIN_FIRMWARE,
            FirmwareManager.pickDefaultFirmware(bundled, enableTpm = false)?.name,
        )
    }

    @Test
    fun `TPM 开时默认固件是 TPM2 版`() {
        assertEquals(
            FirmwareManager.TPM2_FIRMWARE,
            FirmwareManager.pickDefaultFirmware(bundled, enableTpm = true)?.name,
        )
    }

    @Test
    fun `缺普通版时回退顺序正确`() {
        val noPlain = bundled.filter { it.name != FirmwareManager.PLAIN_FIRMWARE }
        assertEquals(
            FirmwareManager.FALLBACK_FIRMWARE,
            FirmwareManager.pickDefaultFirmware(noPlain, enableTpm = false)?.name,
        )
        val onlyImported = listOf(File("/fw/custom.fd"))
        assertEquals(
            "custom.fd",
            FirmwareManager.pickDefaultFirmware(onlyImported, enableTpm = false)?.name,
        )
        assertNull(FirmwareManager.pickDefaultFirmware(emptyList(), enableTpm = false))
    }

    @Test
    fun `脏区与画布取交集`() {
        assertEquals(Rect(0, 0, 800, 600), Rect(0, 0, 1280, 800).intersect(800, 600))
        assertEquals(Rect(700, 500, 100, 100), Rect(700, 500, 400, 400).intersect(800, 600))
        assertEquals(Rect(0, 0, 50, 50), Rect(-50, -50, 100, 100).intersect(800, 600))
        assertNull(Rect(900, 0, 100, 100).intersect(800, 600))
        assertNull(Rect(0, 0, 0, 100).intersect(800, 600))
    }
}
