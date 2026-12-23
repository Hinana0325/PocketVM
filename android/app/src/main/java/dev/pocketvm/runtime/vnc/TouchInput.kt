package dev.pocketvm.runtime.vnc

/**
 * 内置 VNC 阶段 2 的触控输入逻辑（纯逻辑，无 Android 依赖，可单测）。
 *
 * - [StickyModifiers]：修饰键粘滞（点一下亮起，下一次按键带上后自动释放）。
 * - [WheelAccumulator]：双指滑动像素 → 滚轮刻度（自然滚动）。
 * - [TouchGestureMachine]：单指/双指/长按手势状态机，输出语义命令，
 *   UI 只负责把容器坐标映射成客户机坐标并发送。
 */

/** 修饰键粘滞状态：可叠加多个（Ctrl+Shift），再点一次取消。 */
class StickyModifiers {
    private val latched = LinkedHashSet<Int>()

    /** @return 切换后的状态：true 表示已粘滞。 */
    fun toggle(keysym: Int): Boolean =
        if (keysym in latched) {
            latched.remove(keysym)
            false
        } else {
            latched.add(keysym)
            true
        }

    fun isLatched(keysym: Int): Boolean = keysym in latched

    /** 按下顺序的已粘滞修饰键快照。 */
    fun latchedKeysyms(): List<Int> = latched.toList()

    /** 取出并清空（一次按键后自动释放）。 */
    fun consume(): List<Int> {
        val out = latched.toList()
        latched.clear()
        return out
    }

    fun clear() = latched.clear()

    /**
     * 给面板按键拼上已粘滞的修饰键（按下顺序：[修饰键..., 基础键]），并清空粘滞。
     * 无修饰键时返回 `[keysym]`。交给 [RfbClient.sendKeyTap] 会依次
     * 按下修饰键 → 按下/抬起基础键 → 逆序抬起修饰键。
     */
    fun apply(keysym: Int): List<Int> {
        val mods = consume()
        return if (mods.isEmpty()) listOf(keysym) else mods + keysym
    }
}

/**
 * 双指纵向滑动 → 滚轮刻度。自然滚动语义：手指往上推（dy < 0）→ 滚轮向下；
 * 手指往下拉（dy > 0）→ 滚轮向上。
 *
 * [onScroll] 返回带符号的刻度数：正数 = 滚轮向下（[Rfb.BUTTON_WHEEL_DOWN]），
 * 负数 = 滚轮向上（[Rfb.BUTTON_WHEEL_UP]）。单次事件最多 20 格，
 * 防一次超大位移把客户机页面滚飞。
 */
class WheelAccumulator(private val stepPx: Float = 24f) {
    private var accumulated = 0f

    fun onScroll(dyPx: Float): Int {
        if (!dyPx.isFinite() || stepPx <= 0f) return 0
        accumulated += dyPx
        var steps = 0
        while (accumulated <= -stepPx) {
            steps += 1
            accumulated += stepPx
        }
        while (accumulated >= stepPx) {
            steps -= 1
            accumulated -= stepPx
        }
        if (steps > MAX_STEPS_PER_EVENT) {
            steps = MAX_STEPS_PER_EVENT
            accumulated = 0f
        } else if (steps < -MAX_STEPS_PER_EVENT) {
            steps = -MAX_STEPS_PER_EVENT
            accumulated = 0f
        }
        return steps
    }

    fun reset() {
        accumulated = 0f
    }

    private companion object {
        const val MAX_STEPS_PER_EVENT = 20
    }
}

/** 触控手势解释出的语义命令；坐标为触发手势的容器像素坐标。 */
sealed interface GestureCommand {
    /** 单指按下/小幅移动（未按鼠标键）：只移动指针显示光标。 */
    data class Hover(val x: Float, val y: Float) : GestureCommand

    /** 单指轻点：左键点击，坐标是**按下**的落点而不是抬手的点。 */
    data class TapLeft(val x: Float, val y: Float) : GestureCommand

    /** 长按或双指点按：右键点击（坐标同样是落点）。 */
    data class TapRight(val x: Float, val y: Float) : GestureCommand

    /**
     * 左键拖动开始：[fromX]/[fromY] 是按下时的落点，[x]/[y] 是越过阈值后的
     * 当前位置。UI 必须先在落点按下再拖到当前位置，否则手指从画面边缘滑进
     * 来时，按下点会偏到画面内（iDroid #2525 的教训：按落点，不按末点）。
     */
    data class DragStart(
        val x: Float,
        val y: Float,
        val fromX: Float = x,
        val fromY: Float = y,
    ) : GestureCommand

    data class DragMove(val x: Float, val y: Float) : GestureCommand

    data class DragEnd(val x: Float, val y: Float) : GestureCommand

    /**
     * 双指变换：scale 为两指当前距离 / 上一拍距离（捏合缩放用），
     * dx/dy 为两指质心位移，(cx, cy) 为质心。UI 按当前缩放状态决定
     * 当作缩放、放大后的平移，还是未放大时的滚轮。
     */
    data class TwoFingerTransform(
        val scale: Float,
        val dx: Float,
        val dy: Float,
        val cx: Float,
        val cy: Float,
    ) : GestureCommand
}

/**
 * 触控手势状态机：
 * - 单指：按下发 [GestureCommand.Hover]；不动就抬起 = 左键轻点；
 *   越过 touchSlop 开始左键拖动；按住超过 longPressMs 不动 = 右键。
 * - 双指：点一下不动 = 右键；滑动/捏合 = [GestureCommand.TwoFingerTransform]。
 * - 拖动中加第二指、或松开一指后剩下的手指，一律忽略到全部抬起（防止误触）。
 *
 * 输入是 App 层把 Compose 的 PointerInputChange 归一化后的 (id, x, y, pressed,
 * previousPressed, timeMs)；纯 JVM 可测，不依赖 Compose。
 */
class TouchGestureMachine(
    private val touchSlopPx: Float = 12f,
    private val longPressMs: Long = 500L,
) {
    private data class Pt(val x: Float, val y: Float)

    private val pointers = LinkedHashMap<Long, Pt>()
    private var mode = Mode.IDLE

    private var singleId = -1L
    private var singleStart = Pt(0f, 0f)
    private var singleDownMs = 0L
    private var singleDragging = false
    private var longPressFired = false

    private var multiId0 = -1L
    private var multiId1 = -1L
    private var multiStart0 = Pt(0f, 0f)
    private var multiStart1 = Pt(0f, 0f)
    private var multiPrev0 = Pt(0f, 0f)
    private var multiPrev1 = Pt(0f, 0f)
    private var multiMoved = false

    private enum class Mode { IDLE, SINGLE, MULTI, SETTLING }

    /** 喂入一个指针状态变化；返回本拍要执行的命令。 */
    fun onPointer(
        id: Long,
        x: Float,
        y: Float,
        pressed: Boolean,
        previousPressed: Boolean,
        timeMs: Long,
    ): List<GestureCommand> {
        val out = ArrayList<GestureCommand>(2)
        when {
            pressed && !previousPressed -> onDown(id, x, y, timeMs, out)
            pressed && previousPressed -> onMove(id, x, y, out)
            !pressed && previousPressed -> onUp(id, x, y, out)
        }
        return out
    }

    /**
     * 长按计时器到点调用：单指静止按住超过 [longPressMs] 时发右键点击。
     * 重复调用是幂等的（只触发一次）。
     */
    fun onLongPressTimeout(nowMs: Long): List<GestureCommand> {
        if (mode != Mode.SINGLE || singleDragging || longPressFired) return emptyList()
        if (nowMs - singleDownMs < longPressMs) return emptyList()
        longPressFired = true
        return listOf(GestureCommand.TapRight(singleStart.x, singleStart.y))
    }

    /** 若当前单指静止、可能需要长按计时，返回到期时间戳；否则 null。 */
    fun pendingLongPressDeadlineMs(): Long? =
        if (mode == Mode.SINGLE && !singleDragging && !longPressFired) {
            singleDownMs + longPressMs
        } else {
            null
        }

    private fun onDown(id: Long, x: Float, y: Float, timeMs: Long, out: MutableList<GestureCommand>) {
        if (mode == Mode.SETTLING) {
            // 已经抬起过手指、还在等其余手指离开：不跟踪新手势。
            pointers[id] = Pt(x, y)
            return
        }
        pointers[id] = Pt(x, y)
        when {
            mode == Mode.IDLE && pointers.size == 1 -> {
                mode = Mode.SINGLE
                singleId = id
                singleStart = Pt(x, y)
                singleDownMs = timeMs
                singleDragging = false
                longPressFired = false
                out += GestureCommand.Hover(x, y)
            }
            mode == Mode.SINGLE && pointers.size == 2 && !singleDragging && !longPressFired -> {
                // 第二指落下：进入双指手势，取消单指轻点。
                mode = Mode.MULTI
                val ids = pointers.keys.toList()
                multiId0 = ids[0]
                multiId1 = ids[1]
                multiStart0 = pointers.getValue(multiId0)
                multiStart1 = pointers.getValue(multiId1)
                multiPrev0 = multiStart0
                multiPrev1 = multiStart1
                multiMoved = false
            }
            // 拖动中加指、第三指、长按后加指：忽略。
            else -> Unit
        }
    }

    private fun onMove(id: Long, x: Float, y: Float, out: MutableList<GestureCommand>) {
        pointers[id] = Pt(x, y)
        when (mode) {
            Mode.SINGLE -> {
                if (id != singleId) return
                if (singleDragging) {
                    out += GestureCommand.DragMove(x, y)
                } else if (!longPressFired) {
                    val dx = x - singleStart.x
                    val dy = y - singleStart.y
                    if (dx * dx + dy * dy > touchSlopPx * touchSlopPx) {
                        singleDragging = true
                        // 按下点在落点，先按下去再拖到现在的位置。
                        out += GestureCommand.DragStart(
                            x, y, fromX = singleStart.x, fromY = singleStart.y,
                        )
                    }
                }
            }
            Mode.MULTI -> {
                val p0 = pointers[multiId0] ?: return
                val p1 = pointers[multiId1] ?: return
                val startDist = distance(multiStart0, multiStart1).coerceAtLeast(1f)
                val curDist = distance(p0, p1)
                val prevDist = distance(multiPrev0, multiPrev1).coerceAtLeast(1f)
                val startCx = (multiStart0.x + multiStart1.x) / 2f
                val startCy = (multiStart0.y + multiStart1.y) / 2f
                val curCx = (p0.x + p1.x) / 2f
                val curCy = (p0.y + p1.y) / 2f
                val prevCx = (multiPrev0.x + multiPrev1.x) / 2f
                val prevCy = (multiPrev0.y + multiPrev1.y) / 2f
                val centroidMoved = distance(
                    Pt(curCx, curCy), Pt(startCx, startCy),
                ) > touchSlopPx
                val pinchMoved = kotlin.math.abs(curDist - startDist) > touchSlopPx
                if (!multiMoved && !centroidMoved && !pinchMoved) {
                    // 还在阈值内的抖动：更新上一拍基准，不算手势。
                    multiPrev0 = p0
                    multiPrev1 = p1
                    return
                }
                multiMoved = true
                val scale = if (prevDist > 1f) curDist / prevDist else 1f
                val dx = curCx - prevCx
                val dy = curCy - prevCy
                multiPrev0 = p0
                multiPrev1 = p1
                if (kotlin.math.abs(scale - 1f) > 1e-4f ||
                    kotlin.math.abs(dx) >= 0.5f ||
                    kotlin.math.abs(dy) >= 0.5f
                ) {
                    out += GestureCommand.TwoFingerTransform(scale, dx, dy, curCx, curCy)
                }
            }
            else -> Unit
        }
    }

    private fun onUp(id: Long, x: Float, y: Float, out: MutableList<GestureCommand>) {
        pointers.remove(id)
        when (mode) {
            Mode.SINGLE -> {
                if (id != singleId) return
                if (singleDragging) {
                    out += GestureCommand.DragEnd(x, y)
                } else if (!longPressFired) {
                    // 轻点按落点发送：抬手前手指抖动不该把点击位置带偏。
                    out += GestureCommand.TapLeft(singleStart.x, singleStart.y)
                }
                pointers.clear()
                mode = Mode.IDLE
                singleId = -1L
            }
            Mode.MULTI -> {
                if (pointers.size <= 1) {
                    if (!multiMoved) {
                        // 两指都基本没动 → 双指点按 = 右键（用两指起点质心）。
                        val cx = (multiStart0.x + multiStart1.x) / 2f
                        val cy = (multiStart0.y + multiStart1.y) / 2f
                        out += GestureCommand.TapRight(cx, cy)
                    }
                    if (pointers.isEmpty()) {
                        mode = Mode.IDLE
                    } else {
                        mode = Mode.SETTLING
                    }
                }
            }
            Mode.SETTLING -> {
                if (pointers.isEmpty()) mode = Mode.IDLE
            }
            Mode.IDLE -> Unit
        }
    }

    private fun distance(a: Pt, b: Pt): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
}