package dev.pocketvm.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.pocketvm.ui.theme.PocketTokens
import dev.pocketvm.core.model.VmConfig
import dev.pocketvm.runtime.vnc.FrameBuffer
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbClient
import dev.pocketvm.runtime.vnc.fitLayout
import dev.pocketvm.runtime.vnc.mapToGuest
import dev.pocketvm.ui.icons.PocketVmIcons
import kotlin.math.roundToInt

/**
 * 控制台「画面」Tab：内置 VNC（自研 RFB 客户端，见 docs/vnc-builtin-plan.md）。
 *
 * 阶段 1：等比缩放（黑边）显示、绝对定位触控（点按/拖动=左键）、
 * 软键盘逐字 keysym。只连本机 127.0.0.1 的 QEMU VNC 端口，与外部
 * 客户端共存（shared 连接）。离开 Tab 即断开，不占后台。
 */
@Composable
fun VncConsoleTab(
    vm: VmConfig,
    running: Boolean,
    vncPort: Int,
    modifier: Modifier = Modifier,
) {
    if (!running) {
        EmptyState(
            icon = PocketVmIcons.Tv,
            title = "虚拟机未运行",
            subtitle = "启动虚拟机后，这里直接显示客户机画面（内置 VNC），" +
                "点按拖动操作鼠标，键盘按钮唤起软键盘逐字输入。",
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

    Column(modifier = modifier.fillMaxSize()) {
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
            if (session.status is VncStatus.Disconnected) {
                OutlinedButton(onClick = { reconnectKey++ }) { Text("重新连接") }
            }
            Button(onClick = { keyboardOn = !keyboardOn }) {
                Text(if (keyboardOn) "收起键盘" else "键盘")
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
                    .pointerInput(session) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull() ?: continue
                                val layout = fitLayout(
                                    size.width.toFloat(), size.height.toFloat(),
                                    session.fbWidth, session.fbHeight,
                                )
                                val guest = mapToGuest(
                                    change.position.x, change.position.y,
                                    layout, session.fbWidth, session.fbHeight,
                                ) ?: continue
                                when (event.type) {
                                    PointerEventType.Press -> session.sendPointer(
                                        Rfb.BUTTON_LEFT, guest.first, guest.second,
                                    )
                                    PointerEventType.Move -> session.sendPointer(
                                        if (change.pressed) Rfb.BUTTON_LEFT else 0,
                                        guest.first, guest.second,
                                    )
                                    PointerEventType.Release -> session.sendPointer(
                                        0, guest.first, guest.second,
                                    )
                                    else -> Unit
                                }
                                change.consume()
                            }
                        }
                    },
            ) {
                // 读 frameTick 让新帧触发重绘（绘制阶段读，只失效绘制）。
                @Suppress("UNUSED_EXPRESSION")
                session.frameTick.intValue
                val image = session.imageBitmap
                if (image != null && session.fbWidth > 0 && session.fbHeight > 0) {
                    val layout = fitLayout(
                        size.width, size.height, session.fbWidth, session.fbHeight,
                    )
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
            // 隐藏输入框接软键盘：哨兵空格让退格可感知，组词中不发送，
            // 提交后逐字转 keysym 并重置。阶段 1 以 ASCII 为准。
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

        Text(
            "点按/拖动 = 鼠标左键（绝对定位）；键盘逐字发送，Shift 字符自动组合。" +
                "右键、滚轮、修饰键面板在阶段 2。外部 VNC 客户端仍可同时连接。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = PocketTokens.Spacing.lg, vertical = PocketTokens.Spacing.sm),
        )
    }
}

private const val SENTINEL = " "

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

    fun close() = client.close()

    fun sendPointer(buttonMask: Int, x: Int, y: Int) =
        client.sendPointer(buttonMask, x, y)

    fun sendKeyTap(keysyms: List<Int>) = client.sendKeyTap(keysyms)

    fun sendText(text: String) = client.sendText(text)
}
