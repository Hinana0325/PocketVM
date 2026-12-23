package dev.pocketvm

import android.app.ApplicationExitInfo
import dev.pocketvm.runtime.AppDeathSignal
import dev.pocketvm.runtime.AppExitFact
import dev.pocketvm.runtime.AppExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「App 自己被谁杀的」判定（issue #4 的闪退取证）。
 *
 * 正常退出必须返回 null——不许把自退 / 用户结束 / 安装更新播报成闪退。
 */
class AppExitRecordTest {

    @Test
    fun `MemoryLimiter 描述优先于原因码`() {
        assertEquals(
            AppDeathSignal.MEMORY_LIMIT,
            AppExitRecord.classify(
                ApplicationExitInfo.REASON_OTHER,
                "MemoryLimiter:AnonSwap",
            ),
        )
        assertTrue(AppExitRecord.looksLikeMemoryLimiter("memorylimiter exceeded"))
        assertTrue(AppExitRecord.looksLikeMemoryLimiter("killed by AnonSwap"))
        assertEquals(
            AppDeathSignal.MEMORY_LIMIT,
            AppExitRecord.classify(ApplicationExitInfo.REASON_LOW_MEMORY, "AnonSwap"),
        )
    }

    @Test
    fun `原因码归类`() {
        assertEquals(
            AppDeathSignal.LOW_MEMORY,
            AppExitRecord.classify(ApplicationExitInfo.REASON_LOW_MEMORY, null),
        )
        assertEquals(
            AppDeathSignal.MEMORY_LIMIT,
            AppExitRecord.classify(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, null),
        )
        assertEquals(
            AppDeathSignal.CRASH,
            AppExitRecord.classify(ApplicationExitInfo.REASON_CRASH_NATIVE, null),
        )
        assertEquals(
            AppDeathSignal.CRASH,
            AppExitRecord.classify(ApplicationExitInfo.REASON_CRASH, ""),
        )
        assertEquals(
            AppDeathSignal.ANR,
            AppExitRecord.classify(ApplicationExitInfo.REASON_ANR, null),
        )
        assertEquals(
            AppDeathSignal.OTHER,
            AppExitRecord.classify(99, null),
        )
    }

    @Test
    fun `正常退出不算闪退`() {
        assertNull(AppExitRecord.classify(ApplicationExitInfo.REASON_EXIT_SELF, null))
        assertNull(AppExitRecord.classify(ApplicationExitInfo.REASON_USER_REQUESTED, null))
        assertNull(AppExitRecord.classify(ApplicationExitInfo.REASON_USER_STOPPED, null))
        assertNull(AppExitRecord.classify(ApplicationExitInfo.REASON_PACKAGE_UPDATED, null))
        assertNull(AppExitRecord.classify(ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE, null))
    }

    @Test
    fun `只播报比基线新的那条`() {
        val old = AppExitFact(1_000, AppDeathSignal.CRASH, 4)
        val newer = AppExitFact(5_000, AppDeathSignal.MEMORY_LIMIT, 13, "MemoryLimiter")
        assertEquals(newer, AppExitRecord.pickNewest(listOf(old, newer), 2_000))
        // 基线已经追平最新记录：不再重复播报。
        assertNull(AppExitRecord.pickNewest(listOf(old, newer), 5_000))
        assertNull(AppExitRecord.pickNewest(emptyList(), 0))
    }

    @Test
    fun `提示语给出可执行的下一步`() {
        val memory = AppExitRecord.hint(
            AppExitFact(0, AppDeathSignal.MEMORY_LIMIT, 13, "MemoryLimiter", rssKb = 6L * 1024 * 1024),
        )
        assertTrue(memory, memory.contains("内存上限"))
        assertTrue(memory, memory.contains("2 GB"))
        assertTrue(memory, memory.contains("6144 MB"))

        val crash = AppExitRecord.hint(AppExitFact(0, AppDeathSignal.CRASH, 4))
        assertTrue(crash, crash.contains("崩溃") && crash.contains("不是被系统杀"))
    }
}
