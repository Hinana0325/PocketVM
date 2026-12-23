package dev.pocketvm

import dev.pocketvm.diagnostics.ChildProcess
import dev.pocketvm.diagnostics.EnvironmentFacts
import dev.pocketvm.runtime.ChildProcessLimit
import dev.pocketvm.runtime.ChildProcessLimitFacts
import dev.pocketvm.runtime.ChildProcessLimitState
import dev.pocketvm.runtime.ExitEvidence
import dev.pocketvm.runtime.FailureHints
import dev.pocketvm.runtime.KillEvidence
import dev.pocketvm.runtime.KillSuspect
import dev.pocketvm.runtime.NetworkFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * iDroid 全史落地的那几条（137 归因、子进程上限、网络快照、源码修订）。
 *
 * 全部是纯逻辑，不起 Android 框架：设备事实由调用方注入，读不到必须是 null，
 * 不许拿默认值冒充实测——这几条测试就是在守这条线。
 */
class IdroidFullHistoryTest {

    // ---------- 子进程上限 ----------

    @Test
    fun `flag 按 FeatureFlagUtils 口径解析`() {
        assertTrue(ChildProcessLimit.flagOn(null))
        assertTrue(ChildProcessLimit.flagOn(""))
        assertTrue(ChildProcessLimit.flagOn("true"))
        assertTrue(ChildProcessLimit.flagOn("TRUE"))
        assertFalse(ChildProcessLimit.flagOn("false"))
        assertFalse(ChildProcessLimit.flagOn("0"))
    }

    @Test
    fun `sdk 低于 31 不需要这条限制`() {
        assertEquals(
            ChildProcessLimitState.NOT_NEEDED,
            ChildProcessLimit.state(30, "true", false),
        )
        assertEquals(
            ChildProcessLimitState.MONITOR_OFF,
            ChildProcessLimit.state(31, "false", false),
        )
        assertEquals(
            ChildProcessLimitState.MONITOR_ON,
            ChildProcessLimit.state(31, null, false),
        )
        // 自述 ADB 提升过：仍然记成「监控开、靠 device_config 放宽」，不掩盖风险。
        assertEquals(
            ChildProcessLimitState.ADB_CONFIRMED,
            ChildProcessLimit.state(34, null, true),
        )
    }

    @Test
    fun `summary 带 sdk 状态与标志位原值`() {
        val line = ChildProcessLimit.summary(ChildProcessLimitFacts(34, "0", false))
        assertTrue(line, line.contains("sdk=34"))
        assertTrue(line, line.contains("state=监控已关闭"))
        assertTrue(line, line.contains("flag=0"))
        assertTrue(ChildProcessLimit.summary(ChildProcessLimitFacts(34, null))
            .contains("flag=unset"))
    }

    // ---------- 137 归因 ----------

    @Test
    fun `非 137 不下结论`() {
        val evidence = KillEvidence(lowMemory = true)
        assertNull(ExitEvidence.suspect(1, evidence))
        assertNull(ExitEvidence.suspect(null, evidence))
        assertNull(ExitEvidence.suspect(0, evidence))
    }

    @Test
    fun `监控开着且幸存子进程够多则疑为上限`() {
        val evidence = KillEvidence(
            lowMemory = false,
            availMemMb = 4000,
            totalMemMb = 15500,
            childLimit = ChildProcessLimitState.MONITOR_ON,
            childProcessCount = 20,
        )
        assertEquals(KillSuspect.PHANTOM_CHILD_LIMIT, ExitEvidence.suspect(137, evidence))
        // 只有 2 个幸存子进程时不像撞上限，退回其它证据。
        assertEquals(
            KillSuspect.UNKNOWN,
            ExitEvidence.suspect(137, evidence.copy(childProcessCount = 2)),
        )
        // 告警里的数字要真实出现在文案里，并给 ADB 下一步。
        val hint = ExitEvidence.hint(137, evidence)!!
        assertTrue(hint, hint.contains("${ChildProcessLimit.LIMIT}") && hint.contains("20"))
        assertTrue(hint, hint.contains("max_phantom_processes"))
    }

    @Test
    fun `低内存或可用占比过低归到内存压力`() {
        val low = KillEvidence(lowMemory = true, availMemMb = 900, totalMemMb = 15500)
        assertEquals(KillSuspect.MEMORY_PRESSURE, ExitEvidence.suspect(137, low))
        val tight = KillEvidence(lowMemory = false, availMemMb = 800, totalMemMb = 15500)
        assertEquals(KillSuspect.MEMORY_PRESSURE, ExitEvidence.suspect(137, tight))
        val hint = ExitEvidence.hint(137, tight)!!
        assertTrue(hint, hint.contains("800") && hint.contains("15500"))
        // 占比高于下限就不算内存问题（2000MB / 15500MB ≈ 12%）。
        val enough = KillEvidence(lowMemory = false, availMemMb = 2000, totalMemMb = 15500)
        assertEquals(KillSuspect.UNKNOWN, ExitEvidence.suspect(137, enough))
    }

    @Test
    fun `温控严重且无内存证据才归到热与省电`() {
        val hot = KillEvidence(
            lowMemory = false,
            availMemMb = 6000,
            totalMemMb = 15500,
            thermalStatus = ExitEvidence.THERMAL_SEVERE,
        )
        assertEquals(KillSuspect.THERMAL_OR_POWER, ExitEvidence.suspect(137, hot))
        val hint = ExitEvidence.hint(137, hot.copy(batteryWhitelisted = false))!!
        assertTrue(hint, hint.contains("电池策略") && hint.contains("不在"))
        // 中度温控（2）不归因。
        assertEquals(KillSuspect.UNKNOWN, ExitEvidence.suspect(137, hot.copy(thermalStatus = 2)))
    }

    @Test
    fun `证据不足时给排查顺序而不是假答案`() {
        val hint = ExitEvidence.hint(137, KillEvidence())!!
        assertTrue(hint, hint.contains("旁证") && hint.contains("排查顺序"))
        assertTrue(hint, hint.contains(ChildProcessLimit.FLAG))
    }

    @Test
    fun `FailureHints 无证据时保持旧文案`() {
        assertEquals(
            "进程被系统杀死（SIGKILL），通常是内存压力或省电策略。",
            FailureHints.fromLog("no useful line", 137),
        )
        // 有证据则换成带数字的归因。
        val withEvidence = FailureHints.fromLog(
            "no useful line",
            137,
            KillEvidence(lowMemory = true, availMemMb = 700, totalMemMb = 15500),
        )!!
        assertTrue(withEvidence, withEvidence.contains("700"))
    }

    // ---------- 子进程计数 ----------

    @Test
    fun `countChildren 只数直接子进程`() {
        val stats = mapOf(
            "/proc/100/stat" to "100 (app) S 1 100 100 0",
            "/proc/200/stat" to "200 (qemu) S 100 200 200 0",
            "/proc/201/stat" to "201 (swtpm) S 100 200 200 0",
            "/proc/300/stat" to "300 (other) S 1 300 300 0",
        )
        val count = ChildProcess.countChildren(
            parentPid = 100,
            listDir = { listOf("100", "200", "201", "300", "self") },
            readFile = { path -> stats[path] },
        )
        assertEquals(2, count)
    }

    @Test
    fun `读不到 proc 时返回 null 而不是 0`() {
        assertNull(ChildProcess.countChildren(100, listDir = { emptyList() }, readFile = { null }))
        assertNull(
            ChildProcess.countChildren(
                100,
                listDir = { listOf("200") },
                readFile = { null },
            ),
        )
    }

    // ---------- device txt 新分组 ----------

    @Test
    fun `环境快照渲染出宿主限制与网络分组`() {
        val facts = EnvironmentFacts(
            sourceRevision = "68d206e",
            childProcessLimit = "sdk=34 state=监控开启：子进程超过 32 个会被系统杀 flag=unset",
            network = NetworkFacts(
                transport = "wifi",
                ipv4 = "192.168.1.20",
                gateway = "192.168.1.1",
                dns = listOf("223.5.5.5", "1.1.1.1"),
                privateDns = "dns.alidns.com",
                vpn = false,
            ),
        )
        val text = facts.render()
        assertTrue(text, text.contains("sourceRevision=68d206e"))
        assertTrue(text, text.contains("childProcessLimit=sdk=34"))
        assertTrue(text, text.contains("network=wifi ipv4=192.168.1.20 gateway=192.168.1.1"))
        assertTrue(text, text.contains("dns=223.5.5.5,1.1.1.1"))
        assertTrue(text, text.contains("privateDns=dns.alidns.com"))
        assertTrue(text, text.contains("vpn=false"))
        assertTrue(text, text.contains("logcat=未采集"))
    }

    @Test
    fun `没有网络事实时写 unknown 不猜`() {
        val text = EnvironmentFacts().render()
        assertTrue(text, text.contains("network=unknown"))
        assertTrue(text, text.contains("privateDns=unknown"))
        assertTrue(text, text.contains("vpn=unknown"))
        assertTrue(text, text.contains("sourceRevision=unknown"))
    }
}
