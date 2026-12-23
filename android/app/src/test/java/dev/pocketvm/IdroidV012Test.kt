package dev.pocketvm

import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.diagnostics.EnvironmentFacts
import dev.pocketvm.diagnostics.FailureHistory
import dev.pocketvm.runtime.CapabilityProbe
import dev.pocketvm.runtime.MemoryPressure
import dev.pocketvm.runtime.ProbeSeverity
import dev.pocketvm.runtime.ProbeStatus
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.coversFully
import dev.pocketvm.runtime.vnc.mergeDirtyRects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iDroid v0.12.0 增量学习点单测（见 docs/idroid-learnings.md「v0.12 增量」）。 */
class IdroidV012Test {

    // ---- #2 诊断包环境快照 ----

    @Test
    fun `环境快照带温控电池与拓扑并如实标未知`() {
        val facts = EnvironmentFacts(
            generatedAt = "2026-12-23 10:00:00",
            appPackage = "dev.pocketvm.debug",
            appVersion = "0.11.5-qemu11.1.2-edk2026.08",
            appVersionCode = 63,
            androidRelease = "16",
            sdkInt = 36,
            manufacturer = "Xiaomi",
            model = "2405CPX3DC",
            soc = "Qualcomm SM8650",
            abi = "arm64-v8a",
            supportedAbis = "arm64-v8a",
            pageSizeKb = 4,
            totalMemMb = 14800,
            availMemMb = 9000,
            memoryClassMb = 512,
            largeMemoryClassMb = 512,
            cpuCores = 8,
            bigCores = listOf(4, 5, 6, 7),
            littleCores = listOf(0, 1, 2, 3),
            thermalStatus = 2,
            batteryWhitelisted = false,
            memoryPressure = MemoryPressure.advice(900),
            storageRoot = "/storage/emulated/0/Android/data/dev.pocketvm.debug/files",
            storageFreeMb = 42000,
            executorLine = "见 qemu-probe.txt",
            avfLine = "不可用：这台设备没有声明 AVF",
        ).render()

        assertTrue(facts.contains("app=dev.pocketvm.debug version=0.11.5-qemu11.1.2-edk2026.08 (63)"))
        assertTrue(facts.contains("thermalStatus=2 (中度发热)"))
        assertTrue(facts.contains("batteryWhitelisted=false"))
        assertTrue(facts.contains("performanceCores=4,5,6,7"))
        assertTrue(facts.contains("efficiencyCores=0,1,2,3"))
        assertTrue(facts.contains("avf=不可用"))
        // 内存压力等级随包发布：900 MB 落在 SEVERE 档（低于 1024 MB 下限）。
        assertTrue(facts.contains("memoryPressure=SEVERE"))
        assertTrue(facts.contains("可暂停后台虚拟机保前台"))

        // 读不到的事实必须写 unknown/未采集，不能留空或猜值。
        val bare = EnvironmentFacts().render()
        assertTrue(bare.contains("thermalStatus=unknown"))
        assertTrue(bare.contains("batteryWhitelisted=unknown"))
        assertTrue(bare.contains("memoryPressure=unknown"))
        assertTrue(bare.contains("executor=未采集"))
    }

    // ---- #1 能力检查读真实状态 ----

    @Test
    fun `电池白名单项按真实状态分级`() {
        val on = CapabilityProbe.batteryItem(true)
        assertEquals(ProbeStatus.PASS, on.status)
        // 永远只是警告项：不硬拦启动。
        assertEquals(ProbeSeverity.WARNING, on.severity)

        val off = CapabilityProbe.batteryItem(false)
        assertEquals(ProbeStatus.FAIL, off.status)
        assertTrue(off.fixHint.contains("电池"))

        val unknown = CapabilityProbe.batteryItem(null)
        assertEquals(ProbeStatus.UNKNOWN, unknown.status)

        val report = CapabilityProbe.environmentReport(
            deviceMemoryMb = 14800,
            executorReady = true,
            executorDetail = "QEMU 11.1.2",
            vms = listOf("Win11" to 8192),
            batteryWhitelisted = false,
        )
        // 警告不拦启动，但要点名。
        assertFalse(report.blocked)
        assertEquals("battery", report.warnings.single().id)
        assertTrue(report.summary().contains("1 项降级"))
    }

    // ---- #3 最近一次失败要剔旧 ----

    private fun manifest(
        runId: String,
        startedAt: Long,
        outcome: RunManifest.Outcome,
        appVersion: String = "0.11.5",
        hint: String? = null,
    ) = RunManifest(
        runId = runId,
        vmId = "vm1",
        vmName = "Win11",
        appVersion = appVersion,
        startedAtEpochMs = startedAt,
        executablePath = "/data/app/libqemu-system-aarch64.so",
        outcome = outcome,
        profile = "STANDARD",
        exitCode = 132,
        failureHint = hint,
    )

    @Test
    fun `最近一次失败跳过干净关机与旧版本记录`() {
        val runs = listOf(
            // 新版本：先失败一次，再干净关机
            manifest("r3", 3000, RunManifest.Outcome.EXITED_OK),
            manifest("r2", 2000, RunManifest.Outcome.EXITED_ERROR, hint = "SIGILL exit=132"),
            // 旧版本：更新的失败记录，但不能当依据
            manifest("r4", 4000, RunManifest.Outcome.EXITED_ERROR, appVersion = "0.11.4"),
            manifest("r1", 1000, RunManifest.Outcome.STOPPED_BY_USER),
        )
        val latest = FailureHistory.latestFailure(runs, currentAppVersion = "0.11.5")
        assertEquals("r2", latest?.runId)

        // 只有旧版本的失败时，结论是「本次版本没有失败」，不退回旧记录充数。
        val onlyLegacy = listOf(
            manifest("r9", 9000, RunManifest.Outcome.EXITED_ERROR, appVersion = "0.11.4"),
        )
        assertNull(FailureHistory.latestFailure(onlyLegacy, "0.11.5"))
        val text = FailureHistory.render(onlyLegacy, "0.11.5", 10_000L)
        assertTrue(text.contains("result=本次版本没有失败记录"))
        assertTrue(text.contains("legacyFailuresIgnored=1"))

        // 读不到版本时不做版本剔除（null = 不剔旧，而不是全剔）。
        assertEquals("r9", FailureHistory.latestFailure(onlyLegacy, null)?.runId)

        val withLatest = FailureHistory.render(runs, "0.11.5", 10_000L)
        assertTrue(withLatest.contains("result=找到失败记录"))
        assertTrue(withLatest.contains("run=r2"))
        assertTrue(withLatest.contains("cleanEnds=2"))
    }

    // ---- #6 resize 后补齐到整屏 ----

    @Test
    fun `整屏补齐判据`() {
        assertTrue(coversFully(listOf(Rect(0, 0, 800, 600)), 800, 600))
        // 调用方传入的是 mergeDirtyRects 合并后的矩形：两块拼起来由合并步骤负责，
        // 这里只认单块覆盖整屏（宽松判据会让「只补一半」被误判成补齐）。
        assertFalse(coversFully(listOf(Rect(0, 0, 400, 600), Rect(400, 0, 400, 600)), 800, 600))
        assertTrue(
            coversFully(
                mergeDirtyRects(listOf(Rect(0, 0, 400, 600), Rect(400, 0, 400, 600)), 800, 600),
                800, 600,
            ),
        )
        assertFalse(coversFully(listOf(Rect(0, 0, 799, 600)), 800, 600))
        assertFalse(coversFully(listOf(Rect(1, 0, 799, 600)), 800, 600))
        assertFalse(coversFully(emptyList(), 800, 600))
        assertFalse(coversFully(listOf(Rect(0, 0, 0, 0)), 0, 0))
    }
}
