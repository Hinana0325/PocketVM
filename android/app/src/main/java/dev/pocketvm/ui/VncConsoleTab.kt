package dev.pocketvm.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.runtime.vnc.ClipboardBridge
import dev.pocketvm.runtime.vnc.FitLayout
import dev.pocketvm.runtime.vnc.FrameBuffer
import dev.pocketvm.runtime.vnc.GestureCommand
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbClient
import dev.pocketvm.runtime.vnc.StickyModifiers
import dev.pocketvm.runtime.vnc.TouchGestureMachine
import dev.pocketvm.runtime.vnc.ViewTransform
import dev.pocketvm.runtime.vnc.WheelAccumulator
import dev.pocketvm.runtime.vnc.mapToGuest
import dev.pocketvm.runtime.vnc.panBy
import dev.pocketvm.runtime.vnc.zoomAround
import dev.pocketvm.runtime.vnc.zoomedLayout
import dev.pocketvm.ui.icons.PocketVmIcons
import dev.pocketvm.ui.theme.PocketTokens
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 控制台「画面」Tab：内置 VNC（自研 RFB 客户端，见 docs/vnc-builtin-plan.md）。
 *
 * 阶段 1：等比缩放（黑边）显示、单指左键（点按/拖动）、软键盘逐字 keysym。
 * 阶段 2：粘滞修饰键面板（Ctrl/Alt/Shift/Win）、功能键/方向键、Ctrl+Alt+Del
 *         （走 QMP send-key 通道）、长按/双指点按右键、双指滑动滚轮、
 *         双指捏合缩放（放大后双指平移）、Send text 整段文本逐字发送。
 * 阶段 3：剪贴板双向同步（默认关，用户打开才同步，回路抑制）、
 *         更新请求 30 fps 节流、脏矩形合并（在 RfbClient 层）。
 *
 * 只连本机 127.0.0.1 的 QEMU VNC 端口，与外部 VNC 客户端共存（shared 连接）。
 * 离开 Tab 即断开，不占后台。
 */
@Composable
fun VncConsoleTab(
    vm: VmConfig,
    running: Boolean,
    vncPort: Int,
    onGuestCombo: (List<String>) -> Unit,
    /** 是否处于横屏/竖屏全屏画布模式（隐藏 Tab、按键面板和系统栏）。 */
    fullscreen: Boolean = false,
    /** 全屏时当前是否横屏；进入全屏默认横屏，可在全屏内切换。 */
    landscape: Boolean = true,
    onFullscreenChange: (Boolean) -> Unit = {},
    onLandscapeChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!running) {
        EmptyState(
            icon = PocketVmIcons.Tv,
            title = "虚拟机未运行",
            subtitle = "启动虚拟机后，这里直接显示客户机画面（内置 VNC），" +
                "单指点按/拖动操作鼠标，长按或双指点按是右键。",
            modifier = modifier,
        )
        return
    }

    // 重连计数：点「重新连接」或 VM 重启（端口变化）时新建会话。
    var reconnectKey by remember(vm.id) { mutableIntStateOf(0) }
    val session = remember(vm.id, vncPort, reconnectKey) {
        VncSession(port = vncPort, password = vm.vncPassword)
    }
    DisposableEffect(session) {
        session.start()
        onDispose { session.close() }
    }

    val context = LocalContext.current
    val clipboardManager = remember(context) {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }
    val clipboardBridge = remember(session) { ClipboardBridge() }
    var clipboardSync by remember(vm.id) { mutableStateOf(false) }

    // guest → 宿主：收到的 ServerCutText 记录在 VncSession 里，这里在用户打开
    // 剪贴板同步开关后才写进系统剪贴板；关闭时只记入回路抑制、不写。
    LaunchedEffect(session, session.clipboardSeq) {
        val text = session.serverClipboardText ?: return@LaunchedEffect
        val shouldWrite = clipboardBridge.onGuestText(text)
        if (shouldWrite && clipboardSync) {
            runCatching {
                clipboardManager?.setPrimaryClip(ClipData.newPlainText("PocketVM", text))
            }
        }
    }

    // 宿主 → guest：同步开关打开期间监听系统剪贴板变化，跳过 guest 回传的回路。
    DisposableEffect(clipboardSync, session, clipboardManager) {
        val manager = clipboardManager
        if (!clipboardSync || manager == null) {
            onDispose { }
        } else {
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                val text = runCatching {
                    manager.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                }.getOrNull()
                if (!text.isNullOrEmpty() && clipboardBridge.onHostText(text)) {
                    session.sendClientCutText(text)
                }
            }
            manager.addPrimaryClipChangedListener(listener)
            onDispose { manager.removePrimaryClipChangedListener(listener) }
        }
    }

    var keyboardOn by remember(vm.id) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(keyboardOn) {
        if (keyboardOn) {
            focusRequester.requestFocus()
            keyboardController?.show()
        } else {
            keyboardController?.hide()
        }
    }

    // 缩放/平移视图（每个会话独立）；sticky 粘滞修饰键与 session 同寿命。
    val view = remember(session) { mutableStateOf(ViewTransform()) }
    val sticky = remember(session) { StickyModifiers() }
    var stickyVersion by remember(session) { mutableIntStateOf(0) }
    var showSendText by remember(vm.id) { mutableStateOf(false) }
    // 进入/切换全屏方向时收起软键盘并还原缩放，保证首次看到的画面完整居中。
    LaunchedEffect(fullscreen) {
        if (fullscreen) keyboardOn = false
    }
    LaunchedEffect(fullscreen, landscape) {
        if (fullscreen) view.value = ViewTransform()
    }

    fun sendPanelKey(keysym: Int) {
        session.sendKeyTap(sticky.apply(keysym))
        stickyVersion++
    }

    fun toggleSticky(keysym: Int) {
        sticky.toggle(keysym)
        stickyVersion++
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (!fullscreen) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (val status = session.status) {
                    VncStatus.Connecting -> "连接 127.0.0.1:$vncPort …"
                    is VncStatus.Connected -> "已连接 · ${status.width}x${status.height}"
                    is VncStatus.Disconnected -> status.error ?: "已断开"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (session.status is VncStatus.Disconnected) {
                    OutlinedButton(onClick = { reconnectKey++ }) { Text("重新连接") }
                }
                Button(
                    onClick = { keyboardOn = !keyboardOn },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(if (keyboardOn) "收起键盘" else "键盘")
                }
            }
        }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black),
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .pointerInput(session) {
                        val machine = TouchGestureMachine(
                            touchSlopPx = 12.dp.toPx(),
                            longPressMs = 500L,
                        )
                        val wheel = WheelAccumulator(stepPx = 24.dp.toPx())

                        fun layoutNow(): FitLayout? {
                            val fw = session.fbWidth
                            val fh = session.fbHeight
                            if (fw <= 0 || fh <= 0) return null
                            return zoomedLayout(
                                size.width.toFloat(), size.height.toFloat(),
                                fw, fh, view.value,
                            )
                        }

                        fun toGuest(x: Float, y: Float): Pair<Int, Int>? {
                            val fw = session.fbWidth
                            val fh = session.fbHeight
                            val layout = layoutNow() ?: return null
                            return mapToGuest(x, y, layout, fw, fh)
                        }

                        fun sendPointer(mask: Int, x: Float, y: Float) {
                            val guest = toGuest(x, y) ?: return
                            session.sendPointer(mask, guest.first, guest.second)
                        }

                        fun execute(commands: List<GestureCommand>) {
                            for (cmd in commands) {
                                when (cmd) {
                                    is GestureCommand.Hover ->
                                        sendPointer(0, cmd.x, cmd.y)
                                    is GestureCommand.TapLeft -> {
                                        sendPointer(Rfb.BUTTON_LEFT, cmd.x, cmd.y)
                                        sendPointer(0, cmd.x, cmd.y)
                                    }
                                    is GestureCommand.TapRight -> {
                                        sendPointer(Rfb.BUTTON_RIGHT, cmd.x, cmd.y)
                                        sendPointer(0, cmd.x, cmd.y)
                                    }
                                    is GestureCommand.DragStart -> {
                                        // 先在落点按下，再拖到当前点：手指从黑边
                                        // 滑进画面时按下点也不会偏进画面里。
                                        sendPointer(Rfb.BUTTON_LEFT, cmd.fromX, cmd.fromY)
                                        sendPointer(Rfb.BUTTON_LEFT, cmd.x, cmd.y)
                                    }
                                    is GestureCommand.DragMove ->
                                        sendPointer(Rfb.BUTTON_LEFT, cmd.x, cmd.y)
                                    is GestureCommand.DragEnd ->
                                        sendPointer(0, cmd.x, cmd.y)
                                    is GestureCommand.TwoFingerTransform -> {
                                        val fw = session.fbWidth
                                        val fh = session.fbHeight
                                        if (fw <= 0 || fh <= 0) continue
                                        val cw = size.width.toFloat()
                                        val ch = size.height.toFloat()
                                        val current = view.value
                                        if (abs(cmd.scale - 1f) > 0.01f) {
                                            // 捏合：以两指质心为焦点缩放。
                                            view.value = zoomAround(
                                                current, cmd.scale, cmd.cx, cmd.cy,
                                                cw, ch, fw, fh,
                                            )
                                        } else if (current.zoom > ViewTransform.MIN_ZOOM + 0.001f) {
                                            // 已放大：双指拖动平移画面（边界内）。
                                            view.value = panBy(
                                                current, cmd.dx, cmd.dy,
                                                cw, ch, fw, fh,
                                            )
                                        } else {
                                            // 未放大：双指上下滑动 = 滚轮。
                                            val steps = wheel.onScroll(cmd.dy)
                                            if (steps != 0) {
                                                val guest = toGuest(cmd.cx, cmd.cy)
                                                if (guest != null) {
                                                    session.sendWheel(steps, guest.first, guest.second)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        suspend fun AwaitPointerEventScope.dispatch(event: androidx.compose.ui.input.pointer.PointerEvent) {
                            for (change: PointerInputChange in event.changes) {
                                execute(
                                    machine.onPointer(
                                        id = change.id.value,
                                        x = change.position.x,
                                        y = change.position.y,
                                        pressed = change.pressed,
                                        previousPressed = change.previousPressed,
                                        timeMs = change.uptimeMillis,
                                    ),
                                )
                            }
                            execute(machine.onLongPressTimeout(SystemClock.uptimeMillis()))
                            event.changes.forEach { it.consume() }
                        }

                        awaitPointerEventScope {
                            while (true) {
                                val deadline = machine.pendingLongPressDeadlineMs()
                                val event = if (deadline == null) {
                                    awaitPointerEvent()
                                } else {
                                    val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                                    withTimeoutOrNull(remaining) { awaitPointerEvent() }
                                }
                                if (event == null) {
                                    // 长按计时到点：发右键；之后继续等抬手。
                                    execute(machine.onLongPressTimeout(SystemClock.uptimeMillis()))
                                } else {
                                    dispatch(event)
                                }
                            }
                        }
                    },
            ) {
                // 读 frameTick 让新帧触发重绘（绘制阶段读，只失效绘制）。
                @Suppress("UNUSED_EXPRESSION")
                session.frameTick.intValue
                val image = session.imageBitmap
                val fw = session.fbWidth
                val fh = session.fbHeight
                if (image != null && fw > 0 && fh > 0) {
                    val layout = zoomedLayout(size.width, size.height, fw, fh, view.value)
                    synchronized(session.lock) {
                        drawImage(
                            image = image,
                            dstOffset = IntOffset(
                                layout.offsetX.roundToInt(),
                                layout.offsetY.roundToInt(),
                            ),
                            dstSize = IntSize(
                                layout.drawnWidth.roundToInt().coerceAtLeast(1),
                                layout.drawnHeight.roundToInt().coerceAtLeast(1),
                            ),
                        )
                    }
                }
            }
            if (session.status is VncStatus.Connecting) {
                Text(
                    "正在连接画面…",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            if (fullscreen) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FullscreenOverlayButton(
                        label = if (landscape) "切换竖屏" else "切换横屏",
                        onClick = { onLandscapeChange(!landscape) },
                    )
                }
                val status = session.status
                if (status is VncStatus.Disconnected) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            status.error ?: "已断开",
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        FullscreenOverlayButton(
                            label = "重新连接",
                            onClick = { reconnectKey++ },
                        )
                    }
                }
            }
            // 视频播放器式的画面内悬浮放大/退出按钮：不占顶栏和按键面板的位置，
            // 直接叠在黑色画布右下角，半透明圆底保证亮暗画面都看得清。
            if (fullscreen) {
                IconButton(
                    onClick = { onFullscreenChange(false) },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(10.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                ) {
                    Icon(
                        imageVector = PocketVmIcons.FullscreenExit,
                        contentDescription = "退出全屏",
                        tint = Color.White,
                    )
                }
            } else {
                IconButton(
                    onClick = {
                        keyboardOn = false
                        onFullscreenChange(true)
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                ) {
                    Icon(
                        imageVector = PocketVmIcons.Fullscreen,
                        contentDescription = "全屏放大",
                        tint = Color.White,
                    )
                }
            }
            // 隐藏输入框接软键盘：哨兵空格让退格可感知，组词中不发送，
            // 提交后逐字转 keysym 并重置。非 ASCII 走 Unicode keysym，
            // QEMU usb-kbd 键表大概率丢弃，仍以 ASCII 为准。
            var fieldValue by remember(session) {
                mutableStateOf(TextFieldValue(SENTINEL, selection = TextRange(1)))
            }
            BasicTextField(
                value = fieldValue,
                onValueChange = { newValue ->
                    if (newValue.composition != null) {
                        fieldValue = newValue
                    } else {
                        val text = newValue.text
                        when {
                            text.isEmpty() ->
                                session.sendKeyTap(listOf(Rfb.KEYSYM_BACKSPACE))
                            text.startsWith(SENTINEL) ->
                                session.sendText(text.substring(SENTINEL.length))
                            else -> session.sendText(text)
                        }
                        fieldValue = TextFieldValue(SENTINEL, selection = TextRange(1))
                    }
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0f)
                    .focusRequester(focusRequester),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
        }

        // ---- 阶段 2/3 输入面板 ----
        if (!fullscreen) {
        val latched = remember(stickyVersion) { sticky.latchedKeysyms() }
        val connected = session.status is VncStatus.Connected
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
        ) {
            // 第一行：粘滞修饰键 + Ctrl+Alt+Del + Send text + 剪贴板同步开关。
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    Rfb.KEYSYM_CONTROL_L to "Ctrl",
                    Rfb.KEYSYM_ALT_L to "Alt",
                    Rfb.KEYSYM_SHIFT_L to "Shift",
                    Rfb.KEYSYM_SUPER_L to "Win",
                ).forEach { (keysym, label) ->
                    if (keysym in latched) {
                        Button(
                            onClick = { toggleSticky(keysym) },
                            contentPadding = PaddingValues(
                                horizontal = PocketTokens.Spacing.md,
                                vertical = PocketTokens.Spacing.sm,
                            ),
                        ) { Text(label, style = MaterialTheme.typography.labelSmall) }
                    } else {
                        OutlinedButton(
                            onClick = { toggleSticky(keysym) },
                            contentPadding = PaddingValues(
                                horizontal = PocketTokens.Spacing.md,
                                vertical = PocketTokens.Spacing.sm,
                            ),
                        ) { Text(label, style = MaterialTheme.typography.labelSmall) }
                    }
                }
                OutlinedButton(
                    onClick = {
                        sticky.clear()
                        stickyVersion++
                        onGuestCombo(listOf("ctrl", "alt", "delete"))
                    },
                    enabled = connected,
                    contentPadding = PaddingValues(
                        horizontal = PocketTokens.Spacing.md,
                        vertical = PocketTokens.Spacing.sm,
                    ),
                ) { Text("Ctrl+Alt+Del", style = MaterialTheme.typography.labelSmall) }
                OutlinedButton(
                    onClick = { showSendText = true },
                    enabled = connected,
                    contentPadding = PaddingValues(
                        horizontal = PocketTokens.Spacing.md,
                        vertical = PocketTokens.Spacing.sm,
                    ),
                ) { Text("发送文本", style = MaterialTheme.typography.labelSmall) }
                if (clipboardSync) {
                    Button(
                        onClick = { clipboardSync = false },
                        contentPadding = PaddingValues(
                            horizontal = PocketTokens.Spacing.md,
                            vertical = PocketTokens.Spacing.sm,
                        ),
                    ) { Text("剪贴板同步：开", style = MaterialTheme.typography.labelSmall) }
                } else {
                    OutlinedButton(
                        onClick = { clipboardSync = true },
                        contentPadding = PaddingValues(
                            horizontal = PocketTokens.Spacing.md,
                            vertical = PocketTokens.Spacing.sm,
                        ),
                    ) { Text("剪贴板同步", style = MaterialTheme.typography.labelSmall) }
                }
            }

            if (clipboardSync) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "剪贴板双向同步已开（仅本机回环；敏感内容慎用）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        val text = runCatching {
                            clipboardManager?.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(context)?.toString()
                        }.getOrNull()
                        if (!text.isNullOrEmpty() && clipboardBridge.onHostText(text)) {
                            session.sendClientCutText(text)
                        }
                    }) { Text("发送剪贴板") }
                }
            }

            // 第二行：功能键/方向键（横向滚动）。
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    "Esc" to Rfb.KEYSYM_ESCAPE,
                    "Tab" to Rfb.KEYSYM_TAB,
                    "Enter" to Rfb.KEYSYM_RETURN,
                    "⌫" to Rfb.KEYSYM_BACKSPACE,
                    "Del" to Rfb.KEYSYM_DELETE,
                    "Ins" to Rfb.KEYSYM_INSERT,
                    "Home" to Rfb.KEYSYM_HOME,
                    "End" to Rfb.KEYSYM_END,
                    "PgUp" to Rfb.KEYSYM_PAGE_UP,
                    "PgDn" to Rfb.KEYSYM_PAGE_DOWN,
                    "←" to Rfb.KEYSYM_LEFT,
                    "↑" to Rfb.KEYSYM_UP,
                    "↓" to Rfb.KEYSYM_DOWN,
                    "→" to Rfb.KEYSYM_RIGHT,
                ).forEach { (label, keysym) ->
                    OutlinedButton(
                        onClick = { sendPanelKey(keysym) },
                        enabled = connected,
                        contentPadding = PaddingValues(
                            horizontal = PocketTokens.Spacing.md,
                            vertical = PocketTokens.Spacing.sm,
                        ),
                    ) { Text(label, style = MaterialTheme.typography.labelSmall) }
                }
            }

            // 第三行：F1–F12（横向滚动）。
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until 12) {
                    val keysym = Rfb.KEYSYM_F1 + i
                    OutlinedButton(
                        onClick = { sendPanelKey(keysym) },
                        enabled = connected,
                        contentPadding = PaddingValues(
                            horizontal = PocketTokens.Spacing.md,
                            vertical = PocketTokens.Spacing.sm,
                        ),
                    ) { Text("F${i + 1}", style = MaterialTheme.typography.labelSmall) }
                }
                if (view.value.zoom > ViewTransform.MIN_ZOOM + 0.001f) {
                    val zoomText = "${"%.1f".format(view.value.zoom)}x"
                    TextButton(onClick = { view.value = ViewTransform() }) {
                        Text("适应画面（当前 $zoomText）", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Text(
                if (latched.isEmpty()) {
                    "单指=左键（拖动为拖拽），长按/双指点按=右键，双指滑动=滚轮，双指捏合=缩放；" +
                        "点画面右下角放大按钮可横屏沉浸铺满，全屏内可切换横竖屏或点右下角按钮退出；" +
                        "修饰键点亮后作用于下一次按键。外部 VNC 客户端仍可同时连接。"
                } else {
                    "已粘滞修饰键：下一次按键会带上它，然后自动释放（再点一次取消）。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        }
    }

    if (showSendText) {
        SendTextDialog(
            onDismiss = { showSendText = false },
            onSend = { text ->
                session.sendText(text)
                showSendText = false
            },
        )
    }
}

/** 全屏画面上的半透明操作按钮，不抢走整块黑色画布的视觉焦点。 */
@Composable
private fun FullscreenOverlayButton(
    label: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Black.copy(alpha = 0.62f),
            contentColor = Color.White,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

/** Send text 对话框：整段文本逐字转 keysym 发送（阶段 2）。 */
@Composable
private fun SendTextDialog(
    onDismiss: () -> Unit,
    onSend: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发送文本到虚拟机") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(PocketTokens.Spacing.sm)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MAX_SEND_TEXT_CHARS) },
                    label = { Text("文本") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "整段文本会逐字作为按键发送给客户机；密码等敏感内容建议直接用「键盘」输入。" +
                        "发送后请留意剪贴板残留。中文等非 ASCII 字符在 usb-kbd 键表上大概率被丢弃。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSend(text) },
                enabled = text.isNotEmpty(),
            ) { Text("发送") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private const val SENTINEL = " "
private const val MAX_SEND_TEXT_CHARS = 2000

private sealed interface VncStatus {
    data object Connecting : VncStatus
    data class Connected(val width: Int, val height: Int) : VncStatus
    data class Disconnected(val error: String?) : VncStatus
}

/**
 * 一条内置 VNC 会话：RfbClient + Bitmap 同步。
 * 脏区在读线程回调里直接拷进 Bitmap（[lock] 与绘制互斥），
 * [frameTick] 通知 Canvas 重绘；状态用 snapshot state 跨线程写。
 */
private class VncSession(port: Int, password: String?) {
    var status by mutableStateOf<VncStatus>(VncStatus.Connecting)
        private set
    val frameTick = mutableIntStateOf(0)
    val lock = Any()

    /** guest 剪贴板（ServerCutText）：读线程写，UI 按 [clipboardSeq] 变更消费。 */
    var serverClipboardText by mutableStateOf<String?>(null)
        private set
    val clipboardSeq = mutableIntStateOf(0)

    @Volatile
    var imageBitmap: ImageBitmap? = null
        private set

    @Volatile
    var fbWidth: Int = 0
        private set

    @Volatile
    var fbHeight: Int = 0
        private set

    private var bitmap: Bitmap? = null

    /**
     * RFB 事件必须离开主线程再写。Android 的 StrictMode 会把主线程 socket 写变成
     * [android.os.NetworkOnMainThreadException]：2026-12-23 真机实测，在「画面」里
     * 点一下（Compose 的 pointerInput 跑在 Main）就 FATAL 闪退。
     * 单线程执行器还顺带保证指针/按键事件按调用顺序串行写出。
     */
    private val eventWriter = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pocketvm-vnc-$port-events").apply { isDaemon = true }
    }

    private fun postEvent(block: () -> Unit) {
        try {
            eventWriter.execute { runCatching(block) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 会话已关闭，丢弃即可。
        }
    }

    private val client = RfbClient(
        port = port,
        password = password,
        listener = object : RfbClient.Listener {
            override fun onConnected(width: Int, height: Int, name: String) {
                synchronized(lock) { ensureBitmap(width, height) }
                status = VncStatus.Connected(width, height)
            }

            override fun onFrame(frameBuffer: FrameBuffer, dirtyRects: List<Rect>) {
                synchronized(lock) {
                    ensureBitmap(frameBuffer.width, frameBuffer.height)
                    val target = bitmap ?: return
                    for (dirty in dirtyRects) {
                        // 分辨率切换瞬间的旧尺寸脏区先与画布取交集，
                        // setPixels 越界会抛异常崩 App（issue #4）。
                        val rect = dirty.intersect(target.width, target.height)
                            ?: continue
                        if (rect.right > frameBuffer.width ||
                            rect.bottom > frameBuffer.height
                        ) {
                            continue
                        }
                        target.setPixels(
                            frameBuffer.pixels,
                            rect.y * frameBuffer.width + rect.x,
                            frameBuffer.width,
                            rect.x, rect.y, rect.width, rect.height,
                        )
                    }
                }
                frameTick.intValue++
            }

            override fun onResize(width: Int, height: Int) {
                synchronized(lock) { ensureBitmap(width, height) }
                status = VncStatus.Connected(width, height)
                frameTick.intValue++
            }

            override fun onDisconnected(error: String?) {
                status = VncStatus.Disconnected(error)
            }

            override fun onServerClipboard(text: String) {
                serverClipboardText = text
                clipboardSeq.intValue++
            }
        },
    )

    /** 调用方须持 [lock]。 */
    private fun ensureBitmap(width: Int, height: Int) {
        fbWidth = width
        fbHeight = height
        val current = bitmap
        if (current == null || current.width != width || current.height != height) {
            val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = created
            imageBitmap = created.asImageBitmap()
        }
    }

    fun start() = client.connect()

    /** 关连接放在事件线程上：close 内部先补发按键抬起，不能在主线程写 socket。 */
    fun close() {
        postEvent { client.close() }
        eventWriter.shutdown()
    }

    fun sendPointer(buttonMask: Int, x: Int, y: Int) =
        postEvent { client.sendPointer(buttonMask, x, y) }

    fun sendKeyTap(keysyms: List<Int>) = postEvent { client.sendKeyTap(keysyms) }

    fun sendText(text: String) = postEvent { client.sendText(text) }

    fun sendWheel(steps: Int, x: Int, y: Int) = postEvent { client.sendWheel(steps, x, y) }

    fun sendClientCutText(text: String) = postEvent { client.sendClientCutText(text) }
}