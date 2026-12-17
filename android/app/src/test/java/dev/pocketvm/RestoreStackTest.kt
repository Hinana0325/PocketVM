package dev.pocketvm

import dev.pocketvm.navigation.About
import dev.pocketvm.navigation.ConfigCategory
import dev.pocketvm.navigation.CreateBasic
import dev.pocketvm.navigation.DiagnosticDetail
import dev.pocketvm.navigation.DiagnosticType
import dev.pocketvm.navigation.Environment
import dev.pocketvm.navigation.Home
import dev.pocketvm.navigation.VmConfigDetail
import dev.pocketvm.navigation.VmConfigHome
import dev.pocketvm.navigation.VmConnection
import dev.pocketvm.navigation.VmConsole
import dev.pocketvm.navigation.VmDetail
import dev.pocketvm.navigation.VmDiagnostics
import dev.pocketvm.navigation.VmSnapshots
import dev.pocketvm.navigation.restoreStackFor
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 杀进程恢复的回退栈（issue #4）：深层页恢复时必须垫上 Home 与中间层，
 * 否则回退栈只剩一层，返回键直接退出 App、回不了主页。
 */
class RestoreStackTest {

    @Test
    fun `top level pages restore without padding`() {
        assertEquals(listOf(Home), restoreStackFor(Home))
        assertEquals(listOf(Environment), restoreStackFor(Environment))
        assertEquals(listOf(About), restoreStackFor(About))
    }

    @Test
    fun `detail restores on top of home`() {
        assertEquals(listOf(Home, VmDetail("vm1")), restoreStackFor(VmDetail("vm1")))
    }

    @Test
    fun `console restores with detail and home underneath`() {
        assertEquals(
            listOf(Home, VmDetail("vm1"), VmConsole("vm1")),
            restoreStackFor(VmConsole("vm1")),
        )
    }

    @Test
    fun `second level pages restore with detail and home underneath`() {
        assertEquals(
            listOf(Home, VmDetail("vm1"), VmConnection("vm1")),
            restoreStackFor(VmConnection("vm1")),
        )
        assertEquals(
            listOf(Home, VmDetail("vm1"), VmConfigHome("vm1")),
            restoreStackFor(VmConfigHome("vm1")),
        )
        assertEquals(
            listOf(Home, VmDetail("vm1"), VmDiagnostics("vm1")),
            restoreStackFor(VmDiagnostics("vm1")),
        )
        assertEquals(
            listOf(Home, VmDetail("vm1"), VmSnapshots("vm1")),
            restoreStackFor(VmSnapshots("vm1")),
        )
    }

    @Test
    fun `third level pages restore with their parent page underneath`() {
        assertEquals(
            listOf(
                Home,
                VmDetail("vm1"),
                VmConfigHome("vm1"),
                VmConfigDetail("vm1", ConfigCategory.PROCESSOR),
            ),
            restoreStackFor(VmConfigDetail("vm1", ConfigCategory.PROCESSOR)),
        )
        assertEquals(
            listOf(
                Home,
                VmDetail("vm1"),
                VmDiagnostics("vm1"),
                DiagnosticDetail("vm1", DiagnosticType.WATCHDOG),
            ),
            restoreStackFor(DiagnosticDetail("vm1", DiagnosticType.WATCHDOG)),
        )
    }

    @Test
    fun `null and wizard routes fall back to home`() {
        assertEquals(listOf(Home), restoreStackFor(null))
        assertEquals(listOf(Home), restoreStackFor(CreateBasic))
    }
}
