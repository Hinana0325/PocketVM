package dev.pocketvm

import dev.pocketvm.runtime.ModeHysteresis
import dev.pocketvm.runtime.PerfThread
import dev.pocketvm.runtime.PerfThreadClass
import dev.pocketvm.runtime.PerfThreadRoster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfThreadRosterTest {

    @Test
    fun `classify qemu thread names`() {
        assertEquals(PerfThreadClass.VCPU, PerfThread.classify("CPU 0/TCG"))
        assertEquals(PerfThreadClass.IO, PerfThread.classify("IOThread"))
        assertEquals(PerfThreadClass.MAIN, PerfThread.classify("qemu-system-aar"))
        assertEquals(PerfThreadClass.OTHER, PerfThread.classify("worker-1"))
    }

    @Test
    fun `roster ranks vcpu first, drops dead and other, caps size`() {
        val threads = listOf(
            PerfThread(1, "qemu-system-aar"),
            PerfThread(2, "IOThread"),
            PerfThread(3, "CPU 0/TCG", lastActiveMs = 10),
            PerfThread(4, "CPU 1/TCG", lastActiveMs = 20),
            PerfThread(5, "CPU 2/TCG"), // 已死
            PerfThread(6, "random"),
        )
        val roster = PerfThreadRoster.select(threads, alive = { it != 5 }, max = 3)
        assertEquals(listOf(4, 3, 2), roster.map { it.tid })
    }

    @Test
    fun `duplicate tid keeps best class`() {
        val roster = PerfThreadRoster.select(
            listOf(PerfThread(7, "worker"), PerfThread(7, "CPU 0/TCG")),
            alive = { true },
        )
        assertEquals(listOf(7), roster.map { it.tid })
        assertEquals(PerfThreadClass.VCPU, roster[0].threadClass)
    }

    @Test
    fun `hysteresis suppresses flip inside cooldown unless urgent`() {
        val h = ModeHysteresis(cooldownMs = 30_000)
        assertTrue(h.shouldApply(nowMs = 0, urgent = false))
        h.markApplied(0)
        assertFalse(h.shouldApply(nowMs = 10_000, urgent = false))
        assertTrue(h.shouldApply(nowMs = 10_000, urgent = true))
        assertTrue(h.shouldApply(nowMs = 30_000, urgent = false))
        h.reset()
        assertTrue(h.shouldApply(nowMs = 31_000, urgent = false))
    }
}
