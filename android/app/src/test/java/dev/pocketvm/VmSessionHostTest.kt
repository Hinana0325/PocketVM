package dev.pocketvm

import dev.pocketvm.runtime.MemoryReservation
import dev.pocketvm.runtime.SessionBudget
import dev.pocketvm.runtime.VncPortAllocator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2.6：多机同跑的启动准入策略。
 *
 * `VmSessionHost` 本身需要 Android Context 与真实 `VmSession`，纯 JVM 单测
 * 无法实例化；它的关键决策已经抽成可测对象：
 * - 内存预留 [MemoryReservation]（锁内完成预算检查与写入，并发只放行一台）；
 * - 端口避让 [VncPortAllocator]（首选端口被占时在 5900..5999 内找空位）。
 */
class VmSessionHostTest {

    private fun freeOnly(vararg busy: Int): (Int) -> Boolean = { port -> port !in busy }

    @Test
    fun `preferred port is kept when free`() {
        assertEquals(5900, VncPortAllocator.pick(5900, freeOnly()))
    }

    @Test
    fun `busy preferred port moves to the next free port`() {
        assertEquals(
            5902,
            VncPortAllocator.pick(5900, freeOnly(5900, 5901)),
        )
    }

    @Test
    fun `scanner wraps back to 5900 after 5999`() {
        // 首选 5999 被占；向上没有空间，回绕到 5900。
        assertEquals(
            5900,
            VncPortAllocator.pick(5999, freeOnly(5999)),
        )
    }

    @Test
    fun `all ports busy keeps the preferred port`() {
        val busy = (5900..5999).toSet()
        assertEquals(5999, VncPortAllocator.pick(5999, { it !in busy }))
    }

    @Test
    fun `second concurrent start is blocked by reserved guest memory`() {
        // 设备 15159 MB（小米 14 Pro 的约 14.8 GB），第一台已预留 8192 MB，
        // 第二台再要 8192 MB：8192 + 8192 + 1024 预留 > 15159。
        val reason = SessionBudget.blockReason(15159, 8192, 8192)
        assertNotNull(reason)
        assertTrue(reason!!.contains("内存不足"))
    }

    @Test
    fun `concurrent reservations allow only one 8 gb vm on a 15 gb device`() {
        val reservation = MemoryReservation { 15159 }
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val accepted = AtomicInteger(0)

        repeat(2) { index ->
            Thread {
                start.await()
                if (reservation.reserve("vm$index", 8192) == null) accepted.incrementAndGet()
                done.countDown()
            }.start()
        }
        start.countDown()
        assertTrue("并发预留应在 5 秒内完成", done.await(5, TimeUnit.SECONDS))

        assertEquals(1, accepted.get())
        assertEquals(8192L, reservation.reservedMb())
    }

    @Test
    fun `reservation rejects a second click on the same vm and releases on stop`() {
        val reservation = MemoryReservation { 15159 }

        assertNull(reservation.reserve("vm-a", 8192))
        assertEquals("这台虚拟机已经在运行。", reservation.reserve("vm-a", 8192))
        assertEquals(8192L, reservation.reservedMb())

        reservation.release("vm-a")
        assertNull(reservation.reserve("vm-a", 8192))
        assertEquals(8192L, reservation.reservedMb())
    }

    @Test
    fun `unknown device memory lets reservations through`() {
        val reservation = MemoryReservation { 0 }

        assertNull(reservation.reserve("vm-a", 8192))
        assertNull(reservation.reserve("vm-b", 8192))
        assertEquals(16384L, reservation.reservedMb())
    }
}
