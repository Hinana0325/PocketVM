package dev.pocketvm.runtime.vnc

/**
 * 输入优先与帧路径纪律（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * - 按键状态跟踪：断开/失焦/切后台必须释放全部已按键，卡 Ctrl 是经典灾难。
 * - 鼠标移动合并限频：移动事件只保留最新位置，按键点击优先不合并。
 * - 日志速率预算：热路径日志超预算直接丢弃并计数，不许日志吃帧率。
 * 真机帧率数据决定改哪段，这里只落可测的纪律件。
 */
class KeyStateTracker {
    private val pressed = linkedSetOf<Int>()

    @Synchronized
    fun press(keysym: Int) {
        pressed += keysym
    }

    @Synchronized
    fun release(keysym: Int) {
        pressed -= keysym
    }

    /** 释放全部已按键，返回需要发出的抬起 keysym（按下逆序）。 */
    @Synchronized
    fun releaseAll(): List<Int> {
        val out = pressed.reversed().toList()
        pressed.clear()
        return out
    }

    @Synchronized
    fun pressedCount(): Int = pressed.size
}

/** 指针移动合并：同一帧窗口内只发最新位置；按钮变化立即发。 */
class PointerCoalescer(private val minIntervalMs: Long = 16L) {

    data class Pointer(val buttonMask: Int, val x: Int, val y: Int)

    private var lastSentAtMs = Long.MIN_VALUE
    private var lastButtonMask = 0
    private var pending: Pointer? = null

    /** @return 应立即发出的事件，或 null（已合并进 pending）。 */
    @Synchronized
    fun offer(buttonMask: Int, x: Int, y: Int, nowMs: Long): Pointer? {
        val event = Pointer(buttonMask, x, y)
        val buttonChanged = buttonMask != lastButtonMask
        if (buttonChanged || nowMs - lastSentAtMs >= minIntervalMs) {
            lastSentAtMs = nowMs
            lastButtonMask = buttonMask
            pending = null
            return event
        }
        pending = event
        return null
    }

    /** 窗口到期时取走合并的最新位置。 */
    @Synchronized
    fun flush(nowMs: Long): Pointer? {
        val p = pending ?: return null
        if (nowMs - lastSentAtMs < minIntervalMs) return null
        pending = null
        lastSentAtMs = nowMs
        lastButtonMask = p.buttonMask
        return p
    }
}

/** 日志速率预算：每窗口最多 N 条，超出丢弃并计数。 */
class LogRateBudget(
    private val maxPerWindow: Int = 120,
    private val windowMs: Long = 1_000L,
) {
    private var windowStartMs = Long.MIN_VALUE
    private var countInWindow = 0
    private var dropped = 0L

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        if (nowMs - windowStartMs >= windowMs) {
            windowStartMs = nowMs
            countInWindow = 0
        }
        if (countInWindow >= maxPerWindow) {
            dropped++
            return false
        }
        countInWindow++
        return true
    }

    @Synchronized
    fun droppedCount(): Long = dropped
}

/** 帧路径拷贝计数：数清一帧到玻璃拷了几次，测量先于优化。 */
class FrameCopyCounter {
    private var frames = 0L
    private var copies = 0L
    private var copiedBytes = 0L

    @Synchronized
    fun recordFrame(copiesThisFrame: Int, bytesThisFrame: Long) {
        frames++
        copies += copiesThisFrame
        copiedBytes += bytesThisFrame
    }

    @Synchronized
    fun summary(): String {
        if (frames == 0L) return "尚无帧样本"
        val avgCopies = copies.toDouble() / frames
        val avgKb = copiedBytes.toDouble() / frames / 1024.0
        return "帧 $frames，平均拷贝 ${"%.1f".format(avgCopies)} 次/帧，${"%.0f".format(avgKb)} KB/帧"
    }
}
