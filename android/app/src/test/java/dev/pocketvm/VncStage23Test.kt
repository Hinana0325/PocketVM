package dev.pocketvm

import dev.pocketvm.runtime.vnc.ClipboardBridge
import dev.pocketvm.runtime.vnc.GestureCommand
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.StickyModifiers
import dev.pocketvm.runtime.vnc.TouchGestureMachine
import dev.pocketvm.runtime.vnc.ViewTransform
import dev.pocketvm.runtime.vnc.WheelAccumulator
import dev.pocketvm.runtime.vnc.buildClientCutText
import dev.pocketvm.runtime.vnc.fitLayout
import dev.pocketvm.runtime.vnc.mapToGuest
import dev.pocketvm.runtime.vnc.mergeDirtyRects
import dev.pocketvm.runtime.vnc.panBy
import dev.pocketvm.runtime.vnc.truncateUtf8
import dev.pocketvm.runtime.vnc.zoomAround
import dev.pocketvm.runtime.vnc.zoomedLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 VNC 阶段 2/3 的纯逻辑单测（见 docs/vnc-builtin-plan.md）：
 * 粘滞修饰键、滚轮累积、触控手势状态机、缩放/平移视图、剪贴板回路抑制、
 * ClientCutText 编码、脏矩形合并。
 */
class VncStage23Test {

    // ---- 粘滞修饰键 ----

    @Test
    fun `粘滞修饰键叠加并一次消费`() {
        val sticky = StickyModifiers()
        assertTrue(sticky.toggle(Rfb.KEYSYM_CONTROL_L))
        assertTrue(sticky.toggle(Rfb.KEYSYM_SHIFT_L))
        assertTrue(sticky.isLatched(Rfb.KEYSYM_CONTROL_L))
        assertEquals(
            listOf(Rfb.KEYSYM_CONTROL_L, Rfb.KEYSYM_SHIFT_L),
            sticky.latchedKeysyms(),
        )
        // 下一次按键带上两个修饰键（按下顺序），随后自动释放。
        assertEquals(
            listOf(Rfb.KEYSYM_CONTROL_L, Rfb.KEYSYM_SHIFT_L, 'c'.code),
            sticky.apply('c'.code),
        )
        assertFalse(sticky.isLatched(Rfb.KEYSYM_CONTROL_L))
        assertEquals(emptyList<Int>(), sticky.latchedKeysyms())
        // 没有修饰键时原样返回。
        assertEquals(listOf(0x41), sticky.apply(0x41))
    }

    @Test
    fun `粘滞修饰键再点一次取消且清空生效`() {
        val sticky = StickyModifiers()
        assertTrue(sticky.toggle(Rfb.KEYSYM_ALT_L))
        assertFalse(sticky.toggle(Rfb.KEYSYM_ALT_L))
        assertFalse(sticky.isLatched(Rfb.KEYSYM_ALT_L))

        sticky.toggle(Rfb.KEYSYM_CONTROL_L)
        sticky.toggle(Rfb.KEYSYM_SUPER_L)
        sticky.clear()
        assertEquals(emptyList<Int>(), sticky.latchedKeysyms())
        // consume 返回并清空。
        sticky.toggle(Rfb.KEYSYM_ALT_L)
        assertEquals(listOf(Rfb.KEYSYM_ALT_L), sticky.consume())
        assertEquals(emptyList<Int>(), sticky.consume())
    }

    // ---- 滚轮累积 ----

    @Test
    fun `滚轮累积按自然滚动方向出刻度`() {
        val wheel = WheelAccumulator(stepPx = 24f)
        assertEquals(0, wheel.onScroll(-10f))
        // 手指上推（dy<0）→ 滚轮向下（正数）。
        assertEquals(1, wheel.onScroll(-14f))
        // 手指下拉（dy>0）→ 滚轮向上（负数），50 像素出两格余 2。
        assertEquals(-2, wheel.onScroll(50f))
        assertEquals(0, wheel.onScroll(-2f))
        // 非法输入不出刻度。
        assertEquals(0, wheel.onScroll(Float.NaN))
        assertEquals(0, wheel.onScroll(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `滚轮单次事件封顶并支持重置`() {
        val wheel = WheelAccumulator(stepPx = 24f)
        assertEquals(20, wheel.onScroll(-100_000f))
        assertEquals(20, wheel.onScroll(-100_000f).let { kotlin.math.abs(it) })
        wheel.onScroll(10f)
        wheel.reset()
        assertEquals(0, wheel.onScroll(23f))
        assertEquals(-1, wheel.onScroll(1f))
    }

    // ---- 触控手势 ----

    @Test
    fun `单指轻点是左键点击`() {
        val m = TouchGestureMachine(touchSlopPx = 10f, longPressMs = 500L)
        assertEquals(
            listOf(GestureCommand.Hover(50f, 60f)),
            m.onPointer(1, 50f, 60f, pressed = true, previousPressed = false, timeMs = 0L),
        )
        assertEquals(500L, m.pendingLongPressDeadlineMs())
        // 阈值内抖动不出拖动。
        assertEquals(
            emptyList<GestureCommand>(),
            m.onPointer(1, 53f, 62f, pressed = true, previousPressed = true, timeMs = 100L),
        )
        assertEquals(
            // 轻点按落点发送（50,60），不是抬手时的（53,62）。
            listOf(GestureCommand.TapLeft(50f, 60f)),
            m.onPointer(1, 53f, 62f, pressed = false, previousPressed = true, timeMs = 200L),
        )
        assertNull(m.pendingLongPressDeadlineMs())
    }

    @Test
    fun `单指越过阈值开始拖动并抬起结束`() {
        val m = TouchGestureMachine(touchSlopPx = 10f)
        m.onPointer(1, 10f, 10f, true, false, 0L)
        assertEquals(
            emptyList<GestureCommand>(),
            m.onPointer(1, 18f, 10f, true, true, 50L),
        )
        assertEquals(
            // 按下点在落点 (10,10)，当前位置 (30,10)。
            listOf(GestureCommand.DragStart(30f, 10f, fromX = 10f, fromY = 10f)),
            m.onPointer(1, 30f, 10f, true, true, 100L),
        )
        assertEquals(
            listOf(GestureCommand.DragMove(40f, 12f)),
            m.onPointer(1, 40f, 12f, true, true, 150L),
        )
        assertEquals(
            listOf(GestureCommand.DragEnd(40f, 12f)),
            m.onPointer(1, 40f, 12f, false, true, 200L),
        )
    }

    @Test
    fun `单指长按发右键且抬起不再发左键`() {
        val m = TouchGestureMachine(touchSlopPx = 10f, longPressMs = 500L)
        m.onPointer(1, 20f, 20f, true, false, 1000L)
        assertEquals(1500L, m.pendingLongPressDeadlineMs())
        assertEquals(emptyList<GestureCommand>(), m.onLongPressTimeout(1499L))
        assertEquals(
            listOf(GestureCommand.TapRight(20f, 20f)),
            m.onLongPressTimeout(1500L),
        )
        // 幂等：再触发一次不重复发。
        assertEquals(emptyList<GestureCommand>(), m.onLongPressTimeout(1600L))
        assertNull(m.pendingLongPressDeadlineMs())
        assertEquals(
            emptyList<GestureCommand>(),
            m.onPointer(1, 20f, 20f, false, true, 1700L),
        )
    }

    @Test
    fun `移动取消长按`() {
        val m = TouchGestureMachine(touchSlopPx = 10f, longPressMs = 500L)
        m.onPointer(1, 10f, 10f, true, false, 0L)
        m.onPointer(1, 40f, 10f, true, true, 100L) // DragStart
        assertNull(m.pendingLongPressDeadlineMs())
        assertEquals(emptyList<GestureCommand>(), m.onLongPressTimeout(900L))
        assertEquals(
            listOf(GestureCommand.DragEnd(40f, 10f)),
            m.onPointer(1, 40f, 10f, false, true, 1000L),
        )
    }

    @Test
    fun `双指轻点是右键`() {
        val m = TouchGestureMachine(touchSlopPx = 10f, longPressMs = 500L)
        m.onPointer(1, 100f, 100f, true, false, 0L)
        m.onPointer(2, 140f, 100f, true, false, 10L)
        // 阈值内的两指抖动不算手势。
        assertEquals(
            emptyList<GestureCommand>(),
            m.onPointer(1, 101f, 101f, true, true, 40L),
        )
        assertEquals(
            listOf(GestureCommand.TapRight(120f, 100f)),
            m.onPointer(1, 101f, 101f, false, true, 80L),
        )
        // 第二指抬起不再产生命令。
        assertEquals(
            emptyList<GestureCommand>(),
            m.onPointer(2, 140f, 100f, false, true, 90L),
        )
    }

    @Test
    fun `双指捏合与滑动输出缩放位移`() {
        val m = TouchGestureMachine(touchSlopPx = 10f)
        m.onPointer(1, 100f, 100f, true, false, 0L)
        m.onPointer(2, 200f, 100f, true, false, 10L)
        // 两指靠近 20px：scale = 80/100 = 0.8，质心右移 10。
        val first = m.onPointer(1, 120f, 100f, true, true, 50L)
        assertEquals(1, first.size)
        val t1 = first.single() as GestureCommand.TwoFingerTransform
        assertEquals(0.8f, t1.scale, 1e-4f)
        assertEquals(10f, t1.dx, 1e-4f)
        assertEquals(0f, t1.dy, 1e-4f)
        assertEquals(160f, t1.cx, 1e-4f)
        assertEquals(100f, t1.cy, 1e-4f)
        // 两指拉开：prevDist=80 → curDist=140，scale=1.75。
        val second = m.onPointer(2, 260f, 100f, true, true, 80L)
        val t2 = second.single() as GestureCommand.TwoFingerTransform
        assertEquals(1.75f, t2.scale, 1e-4f)
        assertEquals(30f, t2.dx, 1e-4f)
        assertEquals(190f, t2.cx, 1e-4f)
        // 手势发生后抬手不产生右键。
        assertEquals(emptyList<GestureCommand>(), m.onPointer(1, 120f, 100f, false, true, 120L))
        // 剩余手指的移动被忽略，抬起结束。
        assertEquals(emptyList<GestureCommand>(), m.onPointer(2, 270f, 100f, true, true, 130L))
        assertEquals(emptyList<GestureCommand>(), m.onPointer(2, 270f, 100f, false, true, 140L))
    }

    @Test
    fun `拖动中加第二指不打断拖动且不误发右键`() {
        val m = TouchGestureMachine(touchSlopPx = 10f)
        m.onPointer(1, 10f, 10f, true, false, 0L)
        m.onPointer(1, 40f, 10f, true, true, 50L) // DragStart
        assertEquals(emptyList<GestureCommand>(), m.onPointer(2, 80f, 80f, true, false, 60L))
        assertEquals(
            listOf(GestureCommand.DragMove(50f, 10f)),
            m.onPointer(1, 50f, 10f, true, true, 70L),
        )
        assertEquals(
            listOf(GestureCommand.DragEnd(50f, 10f)),
            m.onPointer(1, 50f, 10f, false, true, 80L),
        )
        assertEquals(emptyList<GestureCommand>(), m.onPointer(2, 80f, 80f, false, true, 90L))
    }

    // ---- 缩放/平移视图 ----

    @Test
    fun `zoom1 与等比适配布局一致`() {
        val containerW = 400f
        val containerH = 300f
        val fit = fitLayout(containerW, containerH, 800, 600)
        val zoomed = zoomedLayout(containerW, containerH, 800, 600, ViewTransform())
        assertEquals(fit.scale, zoomed.scale, 1e-5f)
        assertEquals(fit.offsetX, zoomed.offsetX, 1e-5f)
        assertEquals(fit.offsetY, zoomed.offsetY, 1e-5f)
        assertEquals(fit.drawnWidth, zoomed.drawnWidth, 1e-5f)
        assertEquals(fit.drawnHeight, zoomed.drawnHeight, 1e-5f)
    }

    @Test
    fun `围绕焦点缩放保持焦点下的客户机点不动`() {
        val containerW = 400f
        val containerH = 300f
        val before = fitLayout(containerW, containerH, 800, 600)
        val focusX = 100f
        val focusY = 75f
        val guestBefore = mapToGuest(focusX, focusY, before, 800, 600)!!
        val zoomed = zoomAround(
            ViewTransform(), 2f, focusX, focusY,
            containerW, containerH, 800, 600,
        )
        assertEquals(2f, zoomed.zoom, 1e-4f)
        val layout = zoomedLayout(containerW, containerH, 800, 600, zoomed)
        val guestAfter = mapToGuest(focusX, focusY, layout, 800, 600)!!
        assertEquals(guestBefore.first, guestAfter.first)
        assertEquals(guestBefore.second, guestAfter.second)
        // 画面放大后允许平移。
        assertTrue(zoomed.panX != 0f || zoomed.panY != 0f)
    }

    @Test
    fun `缩放钳制在 1 到 4 倍且非法输入不改变状态`() {
        val maxed = zoomAround(ViewTransform(), 10f, 200f, 150f, 400f, 300f, 800, 600)
        assertEquals(ViewTransform.MAX_ZOOM, maxed.zoom, 1e-4f)
        val zoomedOut = zoomAround(maxed, 0.01f, 200f, 150f, 400f, 300f, 800, 600)
        assertEquals(ViewTransform(), zoomedOut)
        val unchanged = zoomAround(maxed, Float.NaN, 200f, 150f, 400f, 300f, 800, 600)
        assertEquals(maxed.zoom, unchanged.zoom, 1e-4f)
    }

    @Test
    fun `放大后平移被边界钳制且 1 倍时保持居中`() {
        val zoomed = ViewTransform(zoom = 2f, panX = 0f, panY = 0f)
        // 容器 400x300，画面 800x600 在 2x 下为 800x600：最多各移 (800-400)/2=200、(600-300)/2=150。
        val pannedFar = panBy(zoomed, 10_000f, -10_000f, 400f, 300f, 800, 600)
        assertEquals(200f, pannedFar.panX, 1e-4f)
        assertEquals(-150f, pannedFar.panY, 1e-4f)
        // 再往外推不变。
        val pannedAgain = panBy(pannedFar, 1000f, -1000f, 400f, 300f, 800, 600)
        assertEquals(pannedFar.panX, pannedAgain.panX, 1e-4f)
        assertEquals(pannedFar.panY, pannedAgain.panY, 1e-4f)
        // 未放大时平移无效。
        assertEquals(ViewTransform(), panBy(ViewTransform(), 50f, 50f, 400f, 300f, 800, 600))
    }

    // ---- 剪贴板 ----

    @Test
    fun `剪贴板回路抑制不回敬同一段文本`() {
        val bridge = ClipboardBridge()
        // guest → 宿主。
        assertTrue(bridge.onGuestText("hello"))
        assertFalse(bridge.onGuestText("hello"))
        // 写入宿主剪贴板会触发宿主监听，不能把 hello 回发给 guest。
        assertFalse(bridge.onHostText("hello"))
        // 宿主新复制的文本发往 guest。
        assertTrue(bridge.onHostText("world"))
        assertFalse(bridge.onHostText("world"))
        // guest 回传 world（可能带扩展），不回写宿主。
        assertFalse(bridge.onGuestText("world"))
        // guest 再来新文本照常写回宿主。
        assertTrue(bridge.onGuestText("again"))
        // 空文本一律忽略。
        assertFalse(bridge.onGuestText(""))
        assertFalse(bridge.onHostText(""))
        bridge.reset()
        assertTrue(bridge.onHostText("hello"))
    }

    @Test
    fun `ClientCutText 字节布局与 UTF8 截断`() {
        assertArrayEquals(
            byteArrayOf(6, 0, 0, 0, 0, 0, 0, 2, 'h'.code.toByte(), 'i'.code.toByte()),
            buildClientCutText("hi"),
        )
        val cn = buildClientCutText("中文")
        assertEquals(6, cn[0].toInt())
        assertEquals(0, cn[1].toInt())
        assertEquals(0, cn[2].toInt())
        assertEquals(0, cn[3].toInt())
        // 长度字段 u32 大端 = 6 字节。
        assertEquals(6, ((cn[4].toInt() and 0xFF) shl 24) or ((cn[5].toInt() and 0xFF) shl 16) or
            ((cn[6].toInt() and 0xFF) shl 8) or (cn[7].toInt() and 0xFF))
        assertEquals(8 + 6, cn.size)
        assertArrayEquals("中文".toByteArray(Charsets.UTF_8), cn.copyOfRange(8, cn.size))

        // 只在完整码点边界截断。
        assertArrayEquals("中".toByteArray(Charsets.UTF_8), truncateUtf8("中文", 4))
        assertArrayEquals("a".toByteArray(Charsets.UTF_8), truncateUtf8("a中", 3))
        assertArrayEquals("a中".toByteArray(Charsets.UTF_8), truncateUtf8("a中", 4))
        assertEquals(0, truncateUtf8("", 4).size)
        assertEquals(0, truncateUtf8("abc", 0).size)
        // 4 字节 emoji 不被切半。
        assertArrayEquals("😀".toByteArray(Charsets.UTF_8), truncateUtf8("😀😀", 6))

        // 超上限按字节截断且长度字段与内容一致。
        val huge = buildClientCutText("a".repeat(Rfb.MAX_CUT_TEXT_BYTES + 100))
        assertEquals(8 + Rfb.MAX_CUT_TEXT_BYTES, huge.size)
        val lengthField =
            ((huge[4].toInt() and 0xFF) shl 24) or
                ((huge[5].toInt() and 0xFF) shl 16) or
                ((huge[6].toInt() and 0xFF) shl 8) or
                (huge[7].toInt() and 0xFF)
        assertEquals(Rfb.MAX_CUT_TEXT_BYTES, lengthField)
    }

    // ---- 脏矩形合并 ----

    @Test
    fun `脏矩形相交或紧贴时合并为外接矩形`() {
        // 相交。
        assertEquals(
            listOf(Rect(0, 0, 15, 15)),
            mergeDirtyRects(listOf(Rect(0, 0, 10, 10), Rect(5, 5, 10, 10)), 100, 100),
        )
        // 紧贴（无重叠但边挨边）。
        assertEquals(
            listOf(Rect(0, 0, 20, 10)),
            mergeDirtyRects(listOf(Rect(0, 0, 10, 10), Rect(10, 0, 10, 10)), 100, 100),
        )
        // 链式合并。
        assertEquals(
            listOf(Rect(0, 0, 15, 5)),
            mergeDirtyRects(
                listOf(Rect(0, 0, 5, 5), Rect(10, 0, 5, 5), Rect(5, 0, 5, 5)),
                100, 100,
            ),
        )
    }

    @Test
    fun `脏矩形裁剪到帧缓冲并丢弃空块`() {
        val merged = mergeDirtyRects(
            listOf(
                Rect(-5, -5, 10, 10),   // 裁成 (0,0,5,5)
                Rect(100, 100, 5, 5),   // 完全在外
                Rect(10, 10, 0, 5),     // 空矩形
                Rect(20, 20, -3, 5),    // 负宽
            ),
            width = 50, height = 50,
        )
        assertEquals(listOf(Rect(0, 0, 5, 5)), merged)
        assertEquals(emptyList<Rect>(), mergeDirtyRects(listOf(Rect(0, 0, 5, 5)), 0, 50))
        // 不相交的各自保留。
        val kept = mergeDirtyRects(
            listOf(Rect(0, 0, 5, 5), Rect(20, 20, 5, 5)),
            50, 50,
        )
        assertEquals(2, kept.size)
    }
}