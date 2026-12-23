package dev.pocketvm

import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.core.model.VmPlatform
import dev.pocketvm.runtime.CapabilityProbe
import dev.pocketvm.runtime.ProbeStatus
import dev.pocketvm.runtime.avf.AvfAssetException
import dev.pocketvm.runtime.avf.AvfAssets
import dev.pocketvm.runtime.avf.AvfCapabilities
import dev.pocketvm.runtime.avf.AvfExitReason
import dev.pocketvm.runtime.avf.AvfKernel
import dev.pocketvm.runtime.avf.AvfPlanResult
import dev.pocketvm.runtime.avf.AvfPlanner
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AVF（pKVM）执行层的纯 JVM 测试：能力判定、内核识别/解压、启动规划、
 * 退出原因翻译与环境页能力项。不依赖设备，也不调用任何 Android 隐藏 API。
 */
class AvfLaunchTest {

    private fun tempDir(): File = Files.createTempDirectory("pvm-avf-test").toFile().apply { deleteOnExit() }

    /** 构造一个带 ARM64 Linux Image 魔数（偏移 0x38 = "ARM\x64"）的最小文件。 */
    private fun fakeArm64Image(size: Int = 0x100): ByteArray {
        val bytes = ByteArray(size)
        val magic = byteArrayOf(0x41, 0x52, 0x4d, 0x64) // "ARMd" => 0x644d5241 LE
        System.arraycopy(magic, 0, bytes, 0x38, 4)
        return bytes
    }

    // ---- AvfCapabilities ----

    private fun ready(
        sdk: Int = 34,
        feature: Boolean = true,
        managerPresent: Boolean = true,
        managerAvailable: Boolean = true,
        canManage: Boolean = true,
        canCustom: Boolean = true,
        caps: Int = 3,
    ) = AvfCapabilities.Readiness(
        sdkInt = sdk,
        feature = feature,
        managerPresent = managerPresent,
        managerAvailable = managerAvailable,
        canManage = canManage,
        canCustom = canCustom,
        capabilities = caps,
        packageName = "dev.pocketvm",
    )

    @Test fun `ready device has no blocker`() {
        val r = ready()
        assertNull(r.blocker)
        assertTrue(r.ready)
        assertTrue(r.summary.startsWith("可用"))
    }

    @Test fun `sdk below 34 blocked`() {
        val b = ready(sdk = 33).blocker
        assertNotNull(b)
        assertTrue(b!!.message.contains("Android 14"))
    }

    @Test fun `missing feature blocked`() {
        val b = ready(feature = false).blocker
        assertNotNull(b)
        assertTrue(b!!.message.contains(AvfCapabilities.FEATURE))
    }

    @Test fun `missing manager blocked`() {
        assertNotNull(ready(managerPresent = false).blocker)
        assertNotNull(ready(managerAvailable = false).blocker)
    }

    @Test fun `missing development permission blocked with grant hint`() {
        val b = ready(canManage = false).blocker
        assertNotNull(b)
        assertTrue(b!!.hint.contains("adb shell pm grant dev.pocketvm"))
        assertTrue(b.hint.contains(AvfCapabilities.PERM_MANAGE))
        assertTrue(b.hint.contains(AvfCapabilities.PERM_CUSTOM))
        assertNotNull(ready(canCustom = false).blocker)
    }

    @Test fun `protected-only device blocked for custom kernel`() {
        val b = ready(caps = AvfCapabilities.CAPABILITY_PROTECTED_VM).blocker
        assertNotNull(b)
        assertTrue(b!!.message.contains("受保护"))
    }

    @Test fun `unknown capabilities 0 still allows attempt`() {
        val r = ready(caps = 0)
        assertNull(r.blocker)
        assertTrue(r.nonProtectedSupported)
    }

    @Test fun `decode capability bits`() {
        assertEquals("能力未知", AvfCapabilities.decode(0))
        assertEquals("保护型", AvfCapabilities.decode(1))
        assertEquals("非保护型", AvfCapabilities.decode(2))
        assertEquals("保护型+非保护型", AvfCapabilities.decode(3))
        assertEquals("0x10", AvfCapabilities.decode(0x10))
    }

    // ---- AvfKernel / AvfAssets ----

    @Test fun `raw ARM64 Image is recognized`() {
        val dir = tempDir()
        val file = File(dir, "Image").apply { writeBytes(fakeArm64Image()) }
        assertEquals(AvfKernel.Kind.ARM64_IMAGE, AvfKernel.inspect(file))
        assertNull(AvfAssets.validateKernel(file))
        assertEquals(file.absolutePath, AvfKernel.prepareRaw(file).absolutePath)
    }

    @Test fun `gzip vmlinuz is unpacked to raw image`() {
        val dir = tempDir()
        val raw = fakeArm64Image(512)
        val gz = File(dir, "vmlinuz").apply {
            GZIPOutputStream(outputStream()).use { it.write(raw) }
        }
        assertEquals(AvfKernel.Kind.GZIP, AvfKernel.inspect(gz))
        assertNull(AvfAssets.validateKernel(gz))
        val out = AvfKernel.prepareRaw(gz)
        assertEquals("vmlinuz.raw", out.name)
        assertEquals(AvfKernel.Kind.ARM64_IMAGE, AvfKernel.inspect(out))
        assertTrue(out.length() >= 0x3c)
    }

    @Test fun `missing and unknown kernels rejected`() {
        val dir = tempDir()
        val missing = File(dir, "nope")
        assertEquals(AvfKernel.Kind.MISSING, AvfKernel.inspect(missing))
        assertNotNull(AvfAssets.validateKernel(missing))

        val junk = File(dir, "junk").apply { writeText("not a kernel at all") }
        assertEquals(AvfKernel.Kind.UNKNOWN, AvfKernel.inspect(junk))
        val msg = AvfAssets.validateKernel(junk)
        assertNotNull(msg)
        assertTrue(msg!!.contains("不是 ARM64"))
    }

    @Test fun `gzip that is not ARM64 image fails prepare`() {
        val dir = tempDir()
        val gz = File(dir, "bad.gz").apply {
            GZIPOutputStream(outputStream()).use { it.write(ByteArray(256) { 0x11 }) }
        }
        assertEquals(AvfKernel.Kind.GZIP, AvfKernel.inspect(gz))
        try {
            AvfKernel.prepareRaw(gz)
            throw AssertionError("应当抛出 AvfAssetException")
        } catch (e: AvfAssetException) {
            assertTrue(e.message!!.contains("ARM64"))
        }
    }

    @Test fun `corrupt gzip reports asset exception and leaves no part file`() {
        val dir = tempDir()
        // gzip 魔数正确、内容损坏：准备阶段应转成可读的中文错误，并清理 .part。
        val gz = File(dir, "broken").apply { writeBytes(byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00)) }
        try {
            AvfKernel.prepareRaw(gz)
            throw AssertionError("应当抛出 AvfAssetException")
        } catch (e: AvfAssetException) {
            assertTrue(e.message.orEmpty().contains("解压"))
        }
        assertTrue(File(dir, "broken.raw.part").let { !it.exists() })
    }

    // ---- AvfPlanner ----

    private fun avfConfig(id: String = "vm-1", cpu: Int = 4, mem: Int = 2048) = VmConfig(
        id = id,
        name = "Linux (AVF)",
        platform = VmPlatform.AVF_ARM64,
        cpuCores = cpu,
        memoryMb = mem,
    )

    @Test fun `vm name is sanitized`() {
        assertEquals("pocketvm-vm-1", AvfPlanner.vmNameFor("vm-1"))
        assertEquals("pocketvm-a_b_c", AvfPlanner.vmNameFor("a/b:c"))
        assertTrue(AvfPlanner.vmNameFor("x".repeat(80)).length <= "pocketvm-".length + 40)
    }

    @Test fun `cmdline has hvc0 base and host cpu count`() {
        val base = AvfPlanner.baseCmdline()
        assertTrue(base.contains("console=hvc0"))
        assertTrue(base.contains("earlycon"))
        val multi = AvfPlanner.buildCmdline(avfConfig(cpu = 4))
        assertTrue(multi.startsWith(base))
        assertTrue(multi.contains("nr_cpus=4"))
        val single = AvfPlanner.buildCmdline(avfConfig(cpu = 1))
        assertTrue(!single.contains("nr_cpus="))
        val extra = AvfPlanner.buildCmdline(avfConfig(cpu = 2).copy(avfCmdline = "  root=/dev/vda rw  "))
        assertTrue(extra.endsWith("nr_cpus=2 root=/dev/vda rw"))
    }

    @Test fun `extra cmdline is truncated`() {
        val long = "a".repeat(AvfPlanner.MAX_EXTRA_CMDLINE + 100)
        val cmd = AvfPlanner.buildCmdline(avfConfig(cpu = 1).copy(avfCmdline = long))
        assertTrue(cmd.length <= AvfPlanner.baseCmdline().length + 1 + AvfPlanner.MAX_EXTRA_CMDLINE)
    }

    @Test fun `plan rejects missing kernel`() {
        val res = AvfPlanner.plan(avfConfig(), kernel = null, initrd = null, rootDisk = null)
        assertTrue(res is AvfPlanResult.Rejected)
    }

    @Test fun `plan builds memory cpus disks and defaults`() {
        val dir = tempDir()
        val kernel = File(dir, "kernel.raw").apply { writeBytes(fakeArm64Image()) }
        val initrd = File(dir, "initrd").apply { writeBytes(ByteArray(64) { 1 }) }
        val root = File(dir, "rootfs.img").apply { writeBytes(ByteArray(128) { 2 }) }
        val cfg = avfConfig(cpu = 8, mem = 3072).copy(avfNetwork = true)

        val plan = (AvfPlanner.plan(cfg, kernel, initrd, root) as AvfPlanResult.Ready).plan
        assertEquals("pocketvm-vm-1", plan.vmName)
        assertEquals(kernel.absolutePath, plan.kernelPath)
        assertEquals(initrd.absolutePath, plan.initrdPath)
        assertEquals(root.absolutePath, plan.rootDiskPath)
        assertEquals(3072L * 1024 * 1024, plan.memoryBytes)
        assertEquals(8, plan.cpuCores)
        assertTrue(plan.network)
        assertTrue(plan.headlessGpu)
        assertTrue(!plan.protectedVm)
        assertTrue(plan.cmdline.contains("nr_cpus=8"))

        // 可选盘为空/不存在时传 null，网络关闭时也不声明 GPU。
        val plan2 = (AvfPlanner.plan(
            cfg.copy(cpuCores = 0, memoryMb = 64, avfNetwork = false),
            kernel,
            initrd = null,
            rootDisk = File(dir, "missing.img"),
        ) as AvfPlanResult.Ready).plan
        assertNull(plan2.initrdPath)
        assertNull(plan2.rootDiskPath)
        assertEquals(1, plan2.cpuCores)
        assertEquals(256L * 1024 * 1024, plan2.memoryBytes)
        assertTrue(!plan2.network)
        assertTrue(!plan2.headlessGpu)
    }

    // ---- AvfExitReason ----

    @Test fun `exit reasons are translated to Chinese`() {
        assertTrue(AvfExitReason.stopLabel(3).contains("关机"))
        assertTrue(AvfExitReason.stopLabel(4).contains("启动失败"))
        assertTrue(AvfExitReason.stopLabel(-1).contains("退出"))
        assertTrue(AvfExitReason.stopLabel(6).contains("崩溃"))
        assertTrue(AvfExitReason.stopLabel(999).contains("999"))
        assertTrue(AvfExitReason.errorLabel(1).contains("校验"))
    }

    @Test fun `exit code maps stop to zero and crashes to one`() {
        assertEquals(0, AvfExitReason.exitCode(0, stopRequested = true))
        assertEquals(0, AvfExitReason.exitCode(3, stopRequested = false))
        assertEquals(0, AvfExitReason.exitCode(16, stopRequested = false))
        assertEquals(1, AvfExitReason.exitCode(6, stopRequested = false))
        assertNull(AvfExitReason.hint(1, stopRequested = true))
        assertTrue(AvfExitReason.hint(3, stopRequested = false)!!.contains("正常关机"))
        assertTrue(AvfExitReason.hint(5, stopRequested = false)!!.contains("重启"))
    }

    // ---- CapabilityProbe.avfItem ----

    @Test fun `probe item reflects AVF readiness`() {
        assertEquals(ProbeStatus.PASS, CapabilityProbe.avfItem(ready()).status)
        val missingPerm = CapabilityProbe.avfItem(ready(canCustom = false))
        assertEquals(ProbeStatus.FAIL, missingPerm.status)
        assertTrue(missingPerm.fixHint.contains("adb shell pm grant"))
        val noFeature = CapabilityProbe.avfItem(ready(feature = false))
        assertEquals(ProbeStatus.UNKNOWN, noFeature.status)
        assertEquals("", noFeature.fixHint)
        val onlyProtected = CapabilityProbe.avfItem(ready(caps = 1))
        assertEquals(ProbeStatus.UNKNOWN, onlyProtected.status)
    }
}