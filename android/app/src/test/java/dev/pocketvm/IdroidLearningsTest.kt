package dev.pocketvm

import dev.pocketvm.diagnostics.DeathCause
import dev.pocketvm.diagnostics.DeathClassifier
import dev.pocketvm.diagnostics.DiagnosticsPreview
import dev.pocketvm.diagnostics.MilestoneTimeline
import dev.pocketvm.runtime.CapabilityProbe
import dev.pocketvm.runtime.EndpointIdentity
import dev.pocketvm.runtime.FirmwareFiles
import dev.pocketvm.runtime.LaunchRequest
import dev.pocketvm.runtime.MemoryPressure
import dev.pocketvm.runtime.ProbeStatus
import dev.pocketvm.runtime.PressureAction
import dev.pocketvm.runtime.PressureLevel
import dev.pocketvm.runtime.PressureVm
import dev.pocketvm.runtime.QemuCommandBuilder
import dev.pocketvm.runtime.SessionGeneration
import dev.pocketvm.runtime.UpdateCheck
import dev.pocketvm.runtime.UpdateChecker
import dev.pocketvm.runtime.vnc.FrameCopyCounter
import dev.pocketvm.runtime.vnc.KeyStateTracker
import dev.pocketvm.runtime.vnc.LogRateBudget
import dev.pocketvm.runtime.vnc.PointerCoalescer
import dev.pocketvm.storage.AtomicPublish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** iDroid 全历史 Top 10 学习点落地单测（见 docs/idroid-learnings.md）。 */
class IdroidLearningsTest {

    @get:Rule
    val temp = TemporaryFolder()

    // 1 身份握手 + generation
    @Test
    fun `qmp greeting identity is verified`() {
        assertTrue(EndpointIdentity.isQmpGreeting("""{"QMP": {"version": {"qemu": {"major": 11}}}}"""))
        assertFalse(EndpointIdentity.isQmpGreeting("SSH-2.0-OpenSSH"))
        assertFalse(EndpointIdentity.isQmpGreeting(null))
        assertFalse(EndpointIdentity.isQmpGreeting(""))
    }

    @Test
    fun `rfb banner identity is verified`() {
        assertTrue(EndpointIdentity.isRfbBanner("RFB 003.008\n".toByteArray()))
        assertFalse(EndpointIdentity.isRfbBanner("HTTP/1.1 200\n".toByteArray()))
        assertFalse(EndpointIdentity.isRfbBanner("RFB".toByteArray()))
    }

    @Test
    fun `stale generation callbacks are dropped`() {
        val guard = SessionGeneration()
        val first = guard.beginExplicitStart()
        assertTrue(guard.isCurrent(first))
        val second = guard.beginExplicitStart()
        assertFalse(guard.isCurrent(first))
        assertTrue(guard.isCurrent(second))
    }

    @Test
    fun `stop all is terminal for auto start until explicit start`() {
        val guard = SessionGeneration()
        guard.beginExplicitStart()
        guard.stopAll()
        assertTrue(guard.isTerminalStopped())
        assertNull(guard.beginAutoStart())
        guard.stopAll() // 重复停止幂等
        assertNull(guard.beginAutoStart())
        guard.beginExplicitStart()
        assertFalse(guard.isTerminalStopped())
        assertTrue(guard.beginAutoStart() != null)
    }

    // 2 事务发布 + 自愈
    @Test
    fun `atomic publish validates before replacing`() {
        val target = File(temp.root, "disk.meta")
        target.writeText("old")
        val staging = AtomicPublish.stagingFor(target)
        staging.writeText("half-written")
        assertFalse(AtomicPublish.publish(staging, target) { it.readText() == "complete" })
        assertEquals("old", target.readText())
        staging.writeText("complete")
        assertTrue(AtomicPublish.publish(staging, target) { it.readText() == "complete" })
        assertEquals("complete", target.readText())
        assertFalse(File(temp.root, "disk.meta.bak").exists())
    }

    @Test
    fun `derived cache rebuilds silently when corrupt`() {
        val cache = File(temp.root, "probe-cache.txt")
        cache.writeText("garbage{{{")
        val value = AtomicPublish.readOrRebuild(
            cache,
            parse = { it.toIntOrNull() },
            rebuild = { "42" to 42 },
        )
        assertEquals(42, value)
        assertEquals("42", cache.readText())
        // 第二次走缓存，不重建
        val again = AtomicPublish.readOrRebuild(
            cache,
            parse = { it.toIntOrNull() },
            rebuild = { error("should not rebuild") },
        )
        assertEquals(42, again)
    }

    // 3 探针保真分级
    @Test
    fun `probe required failure blocks, warning does not`() {
        val blocked = CapabilityProbe.report(
            listOf(CapabilityProbe.executorItem(false, "exec 失败 exit=132")),
        )
        assertTrue(blocked.blocked)
        assertTrue(blocked.summary().contains("无法启动"))

        val warned = CapabilityProbe.report(
            listOf(
                CapabilityProbe.executorItem(true, "exec 正常"),
                CapabilityProbe.memoryItem(deviceMemoryMb = 4096, requestedMemoryMb = 6144),
            ),
        )
        assertFalse(warned.blocked)
        assertEquals(1, warned.warnings.size)
        assertTrue(warned.summary().contains("降级"))

        val unknown = CapabilityProbe.report(
            listOf(CapabilityProbe.executorItem(null, "未测")),
        )
        assertFalse(unknown.blocked)
    }

    // 4 内存压力分级
    @Test
    fun `memory pressure uses absolute floors`() {
        assertEquals(PressureLevel.NORMAL, MemoryPressure.level(4096))
        assertEquals(PressureLevel.ELEVATED, MemoryPressure.level(1200))
        assertEquals(PressureLevel.SEVERE, MemoryPressure.level(800))
        assertEquals(PressureLevel.CRITICAL, MemoryPressure.level(300))
        assertEquals(PressureLevel.NORMAL, MemoryPressure.level(-1))
    }

    @Test
    fun `memory pressure pauses only excess background vms`() {
        val now = 1_000_000L
        val vms = listOf(
            PressureVm("fg", 4096, foreground = true),
            PressureVm("bg-big", 2048, foreground = false),
            PressureVm("bg-small", 1024, foreground = false),
            PressureVm("bg-busy", 4096, foreground = false, interacting = true),
        )
        // 可用 800，SEVERE 下限 1024，缺口 224：只暂停最大的后台一台即够
        val decisions = MemoryPressure.decide(800, vms, now)
        assertEquals(1, decisions.size)
        assertEquals("bg-big", decisions[0].vmId)
        assertEquals(PressureAction.PAUSE_BACKGROUND, decisions[0].action)
        // 冷却内不重复处置
        val cooled = MemoryPressure.decide(
            800,
            listOf(PressureVm("bg", 2048, foreground = false, lastActionEpochMs = now - 1000)),
            now,
        )
        assertTrue(cooled.isEmpty())
        // ELEVATED 只停非必需服务
        val elevated = MemoryPressure.decide(1200, vms, now)
        assertEquals(PressureAction.STOP_NONESSENTIAL, elevated[0].action)
    }

    @Test
    fun `memory pressure advice names level and wording`() {
        // 诊断包 device.txt 用的一行：等级 + 实测可用 + 该档口径，且必须自曝实验性。
        val normal = MemoryPressure.advice(4096)
        assertTrue(normal.contains("NORMAL"))
        assertTrue(normal.contains("无需处置"))
        assertTrue(normal.contains("实验性"))

        assertTrue(MemoryPressure.advice(1200).contains("ELEVATED"))
        assertTrue(MemoryPressure.advice(1200).contains("先停非必需服务"))

        val severe = MemoryPressure.advice(800)
        assertTrue(severe.contains("SEVERE"))
        assertTrue(severe.contains("可暂停后台虚拟机"))

        assertTrue(MemoryPressure.advice(300).contains("CRITICAL"))
        // 采样不可用不下结论，也不冒充「内存充足」。
        val unavailable = MemoryPressure.advice(-1)
        assertTrue(unavailable.startsWith("unknown"))
        assertFalse(unavailable.contains("NORMAL"))
    }

    // 6 对照测试：golden argv 快照钉住监听面
    @Test
    fun `golden argv keeps control plane private`() {
        val args = QemuCommandBuilder().build(
            LaunchRequest(
                executable = "/data/app/lib/arm64/libqemu-system-aarch64.so",
                firmware = FirmwareFiles("/firmware/QEMU_EFI.fd", "/vms/1/vars.fd"),
                diskPath = "/vms/1/disk.qcow2",
                isoPath = null,
                cpuCores = 4,
                memoryMb = 3072,
                vncPort = 5900,
                qmpSocketPath = "/vms/1/qmp.sock",
                vmName = "Windows 11 ARM64",
            ),
        )
        val joined = args.joinToString(" ")
        assertTrue(joined.contains("-qmp unix:/vms/1/qmp.sock"))
        assertTrue(joined.contains("-vnc 127.0.0.1:0"))
        assertTrue(joined.contains("-monitor none"))
        assertFalse("argv 不许出现全网卡监听: $joined", joined.contains("0.0.0.0"))
        assertFalse("argv 不许出现 TCP 控制面: $joined", joined.contains("tcp:0.0.0.0"))
    }

    // 7 诊断做产品
    @Test
    fun `death classification names the killer`() {
        assertEquals(
            DeathCause.USER_STOP,
            DeathClassifier.classify(true, false, false, 0),
        )
        assertEquals(
            DeathCause.SUPERVISOR_KILL,
            DeathClassifier.classify(false, true, false, 143),
        )
        assertEquals(
            DeathCause.GUEST_SHUTDOWN,
            DeathClassifier.classify(false, false, true, 0),
        )
        assertEquals(
            DeathCause.HOST_KILL,
            DeathClassifier.classify(false, false, false, 137),
        )
        assertEquals(
            DeathCause.UNKNOWN,
            DeathClassifier.classify(false, false, false, 1),
        )
    }

    @Test
    fun `milestone timeline renders and names failure point`() {
        val timeline = MilestoneTimeline(startedAtEpochMs = 1000)
        timeline.mark("QEMU 拉起", 2200)
        timeline.mark("固件输出", 4000)
        timeline.mark("固件输出", 4100) // 重复不记
        assertEquals(2, timeline.snapshot().size)
        assertTrue(timeline.render().contains("QEMU 拉起 +1.2s"))
        assertTrue(timeline.failureSummary("QMP 超时").contains("固件输出"))
    }

    @Test
    fun `diagnostics preview excludes disks and secrets`() {
        val preview = DiagnosticsPreview.of(
            listOf(
                "run.log" to 2048L,
                "disk.qcow2" to 999999L,
                "tpm/state" to 1024L,
                "config.json" to 512L,
            ),
        )
        assertEquals(listOf("run.log", "config.json"), preview.entries)
        assertTrue(preview.render().contains("不包含虚拟机磁盘"))
    }

    // 8 输入优先
    @Test
    fun `key tracker releases all in reverse order`() {
        val tracker = KeyStateTracker()
        tracker.press(0xFFE3) // Ctrl
        tracker.press(0x0061) // a
        assertEquals(listOf(0x0061, 0xFFE3), tracker.releaseAll())
        assertEquals(0, tracker.pressedCount())
        assertTrue(tracker.releaseAll().isEmpty())
    }

    @Test
    fun `pointer moves coalesce but buttons go immediately`() {
        val coalescer = PointerCoalescer(minIntervalMs = 16)
        assertTrue(coalescer.offer(0, 10, 10, nowMs = 1000) != null)
        assertNull(coalescer.offer(0, 20, 20, nowMs = 1005))
        assertNull(coalescer.offer(0, 30, 30, nowMs = 1010))
        val flushed = coalescer.flush(nowMs = 1020)
        assertEquals(30, flushed?.x)
        // 按钮变化不等窗口
        assertTrue(coalescer.offer(1, 30, 30, nowMs = 1021) != null)
    }

    @Test
    fun `log rate budget drops excess and counts`() {
        val budget = LogRateBudget(maxPerWindow = 3, windowMs = 1000)
        assertTrue(budget.tryAcquire(0))
        assertTrue(budget.tryAcquire(100))
        assertTrue(budget.tryAcquire(200))
        assertFalse(budget.tryAcquire(300))
        assertEquals(1L, budget.droppedCount())
        assertTrue(budget.tryAcquire(1000))
    }

    @Test
    fun `frame copy counter summarizes`() {
        val counter = FrameCopyCounter()
        assertTrue(counter.summary().contains("尚无帧样本"))
        counter.recordFrame(copiesThisFrame = 2, bytesThisFrame = 2048)
        counter.recordFrame(copiesThisFrame = 4, bytesThisFrame = 4096)
        assertTrue(counter.summary().contains("平均拷贝 3.0 次/帧"))
    }

    // 10 社区运营：更新检查避限流
    @Test
    fun `update check parses only own repo redirect`() {
        assertEquals(
            "v0.11.4",
            UpdateCheck.parseLatestTag(
                "https://github.com/Hinana0325/PocketVM/releases/tag/v0.11.4",
            ),
        )
        assertNull(UpdateCheck.parseLatestTag("https://evil.example/Hinana0325/PocketVM/releases/tag/v9.9.9"))
        assertNull(UpdateCheck.parseLatestTag("https://github.com/other/repo/releases/tag/v1.0.0"))
        assertNull(UpdateCheck.parseLatestTag(null))
    }

    @Test
    fun `update check compares versions and etag`() {
        assertTrue(UpdateCheck.isNewer("v0.11.4", "0.11.3-qemu11.1.2-edk2026.08"))
        assertFalse(UpdateCheck.isNewer("v0.11.3", "0.11.3"))
        assertFalse(UpdateCheck.shouldNotify(304, "v0.11.4", "0.11.3"))
        assertTrue(UpdateCheck.shouldNotify(302, "v0.11.4", "0.11.3"))
        assertEquals(
            "https://github.com/Hinana0325/PocketVM/releases/download/v0.11.4/app-perf.apk",
            UpdateCheck.apkUrl("v0.11.4", perf = true),
        )
    }
    @Test
    fun `update checker interprets redirects and not-modified`() {
        val etag = UpdateChecker.parseEtag(mapOf("ETag" to listOf("\"abc123\"")))
        assertEquals("\"abc123\"", etag)
        assertNull(UpdateChecker.parseEtag(emptyMap()))

        val newer = UpdateChecker.interpret(
            status = 302,
            location = "https://github.com/Hinana0325/PocketVM/releases/tag/v0.12.0",
            currentVersion = "0.11.4-qemu11.1.2-edk2026.08",
            etag = etag,
        )
        assertTrue(newer.notify)
        assertEquals("v0.12.0", newer.latestTag)
        assertTrue(newer.message!!.contains("发现新版本 v0.12.0"))

        val same = UpdateChecker.interpret(
            status = 302,
            location = "https://github.com/Hinana0325/PocketVM/releases/tag/v0.11.4",
            currentVersion = "0.11.4",
            etag = etag,
        )
        assertFalse(same.notify)
        assertEquals("已是最新版本", same.message)

        val notModified = UpdateChecker.interpret(304, null, "0.11.4", etag)
        assertFalse(notModified.notify)
        assertEquals("已是最新版本", notModified.message)

        val badHost = UpdateChecker.interpret(
            status = 302,
            location = "https://evil.example/Hinana0325/PocketVM/releases/tag/v9.9.9",
            currentVersion = "0.11.4",
            etag = null,
        )
        assertFalse(badHost.notify)
        assertNull(badHost.latestTag)
        assertTrue(badHost.message!!.contains("不合法"))

        val httpError = UpdateChecker.interpret(500, null, "0.11.4", null)
        assertFalse(httpError.notify)
        assertTrue(httpError.message!!.contains("HTTP 500"))
    }

    @Test
    fun `capability probe report blocks on executor failure and warns on memory`() {
        val blocked = CapabilityProbe.environmentReport(
            deviceMemoryMb = 8192,
            executorReady = false,
            executorDetail = "exec 失败",
            vms = listOf("Windows" to 4096),
        )
        assertTrue(blocked.blocked)
        assertTrue(blocked.summary().startsWith("无法启动：执行层"))

        val ok = CapabilityProbe.environmentReport(
            deviceMemoryMb = 8192,
            executorReady = true,
            executorDetail = "QEMU 11.1.2",
            vms = listOf("Windows" to 4096, "Linux" to 8192),
        )
        assertFalse(ok.blocked)
        assertTrue(ok.summary().contains("1 项降级"))
        assertTrue(ok.warnings.single().label.contains("Linux"))
        assertEquals("memory:Linux", ok.warnings.single().id)

        val unknown = CapabilityProbe.environmentReport(
            deviceMemoryMb = 0,
            executorReady = null,
            executorDetail = "尚未检测",
        )
        assertFalse(unknown.blocked)
        assertFalse(unknown.items.any { it.status == ProbeStatus.FAIL })
    }

}
