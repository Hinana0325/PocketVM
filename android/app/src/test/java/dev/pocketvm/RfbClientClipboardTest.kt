package dev.pocketvm

import dev.pocketvm.runtime.vnc.FrameBuffer
import dev.pocketvm.runtime.vnc.PixelFormat
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbClient
import dev.pocketvm.runtime.vnc.RfbConnection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RfbClient 阶段 2/3 的假服务端集成测试：
 * ServerCutText → onServerClipboard、ClientCutText 写出、滚轮事件写出、
 * 超限剪贴板长度直接拒绝。
 */
class RfbClientClipboardTest {

    private class Listener : RfbClient.Listener {
        val connected = CountDownLatch(1)
        val clipboard = CountDownLatch(1)
        val disconnected = CountDownLatch(1)

        @Volatile var clipboardText: String? = null
        @Volatile var error: String? = null

        override fun onConnected(width: Int, height: Int, name: String) {
            connected.countDown()
        }

        override fun onFrame(frameBuffer: FrameBuffer, dirtyRects: List<Rect>) = Unit
        override fun onResize(width: Int, height: Int) = Unit
        override fun onDisconnected(error: String?) {
            this.error = error
            disconnected.countDown()
        }

        override fun onServerClipboard(text: String) {
            clipboardText = text
            clipboard.countDown()
        }
    }

    private class PipeEnd(
        val connection: RfbConnection,
        val serverInput: InputStream,
        val serverOutput: OutputStream,
    )

    private fun pipe(): PipeEnd {
        val clientIn = PipedInputStream(64 * 1024)
        val serverOut = PipedOutputStream(clientIn)
        val serverIn = PipedInputStream(64 * 1024)
        val clientOut = PipedOutputStream(serverIn)
        val connection = object : RfbConnection {
            override val input: InputStream = clientIn
            override val output: OutputStream = clientOut
            override fun close() {
                try { clientIn.close() } catch (_: Exception) {}
                try { clientOut.close() } catch (_: Exception) {}
            }
        }
        return PipeEnd(connection, serverIn, serverOut)
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var done = 0
        while (done < length) {
            val n = input.read(buffer, done, length - done)
            if (n < 0) throw EOFException("还差 ${length - done} 字节")
            done += n
        }
        return buffer
    }

    private fun serverInit(width: Int, height: Int, name: String): ByteArray {
        val out = ByteArray(24 + name.length)
        out[0] = (width ushr 8).toByte(); out[1] = width.toByte()
        out[2] = (height ushr 8).toByte(); out[3] = height.toByte()
        PixelFormat.CLIENT_FORMAT.toBytes().copyInto(out, 4)
        out[23] = name.length.toByte()
        name.toByteArray().copyInto(out, 24)
        return out
    }

    /** 服务端：None 握手 + ServerInit，返回 (input, output)。 */
    private fun acceptHandshake(pipe: PipeEnd): Pair<InputStream, OutputStream> {
        val input = pipe.serverInput
        val output = pipe.serverOutput
        output.write("RFB 003.008\n".toByteArray())
        check(String(readFully(input, 12)) == "RFB 003.008\n")
        output.write(byteArrayOf(1, 1)) // 1 种：None
        check(input.read() == 1)
        output.write(byteArrayOf(0, 0, 0, 0)) // SecurityResult OK
        check(input.read() == 1) // ClientInit shared
        output.write(serverInit(4, 2, "fake-qemu"))
        output.flush()
        return input to output
    }

    @Test
    fun `ServerCutText 回调与 ClientCutText 滚轮写出`() {
        val pipe = pipe()
        val serverError = arrayOfNulls<Throwable>(1)
        val cutTexts = CopyOnWriteArrayList<ByteArray>()
        val wheelMasks = CopyOnWriteArrayList<Int>()
        val serverConsumedInit = CountDownLatch(1)
        val text = "复制 ✓"
        val textBytes = text.toByteArray(Charsets.UTF_8)

        val serverThread = Thread {
            try {
                val (input, output) = acceptHandshake(pipe)
                // SetPixelFormat(20) + SetEncodings(24) + 首次更新请求(10)
                readFully(input, 20 + 24 + 10)
                serverConsumedInit.countDown()
                // ServerCutText：type 3 + 3 pad + u32 长度 + UTF-8 文本
                val cut = ByteArray(8 + textBytes.size)
                cut[0] = 3
                cut[4] = (textBytes.size ushr 24).toByte()
                cut[5] = (textBytes.size ushr 16).toByte()
                cut[6] = (textBytes.size ushr 8).toByte()
                cut[7] = textBytes.size.toByte()
                textBytes.copyInto(cut, 8)
                output.write(cut)
                output.flush()
                // 之后按消息类型读客户端发来的东西，收集 ClientCutText 与滚轮。
                val done = AtomicBoolean(false)
                while (!done.get()) {
                    val type = input.read()
                    if (type < 0) break
                    when (type) {
                        Rfb.MSG_FRAMEBUFFER_UPDATE_REQUEST -> readFully(input, 9)
                        Rfb.MSG_CLIENT_CUT_TEXT -> {
                            val header = readFully(input, 7) // 3 pad + u32 len
                            val len = ((header[3].toInt() and 0xFF) shl 24) or
                                ((header[4].toInt() and 0xFF) shl 16) or
                                ((header[5].toInt() and 0xFF) shl 8) or
                                (header[6].toInt() and 0xFF)
                            cutTexts.add(readFully(input, len))
                            if (cutTexts.isNotEmpty() && wheelMasks.size == 2) done.set(true)
                        }
                        Rfb.MSG_POINTER_EVENT -> {
                            val body = readFully(input, 5)
                            val mask = body[0].toInt() and 0xFF
                            if (mask == Rfb.BUTTON_WHEEL_DOWN || mask == Rfb.BUTTON_WHEEL_UP) {
                                wheelMasks.add(mask)
                            }
                            if (cutTexts.isNotEmpty() && wheelMasks.size == 2) done.set(true)
                        }
                        Rfb.MSG_KEY_EVENT -> readFully(input, 7)
                        else -> throw IllegalStateException("假服务端收到未知客户端消息：$type")
                    }
                }
            } catch (t: Throwable) {
                if (t !is EOFException) serverError[0] = t
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = Listener()
        val client = RfbClient(
            port = 5900, listener = listener,
            minFrameIntervalMs = 0L,
            connectionFactory = { pipe.connection },
        )
        client.connect()
        assertTrue(listener.connected.await(5, TimeUnit.SECONDS))
        assertTrue(serverConsumedInit.await(5, TimeUnit.SECONDS))
        assertTrue(listener.clipboard.await(5, TimeUnit.SECONDS))
        assertEquals(text, listener.clipboardText)

        client.sendClientCutText(text)
        client.sendWheel(2, 5, 6)
        serverThread.join(5_000)
        client.close()
        assertTrue(listener.disconnected.await(5, TimeUnit.SECONDS))
        serverError[0]?.let { throw AssertionError("假服务端失败", it) }
        assertEquals(1, cutTexts.size)
        assertArrayEquals(textBytes, cutTexts[0])
        assertEquals(
            listOf(Rfb.BUTTON_WHEEL_DOWN, Rfb.BUTTON_WHEEL_DOWN),
            wheelMasks.toList(),
        )
    }

    @Test
    fun `ServerCutText 长度超限直接断开`() {
        val pipe = pipe()
        val serverThread = Thread {
            try {
                val (input, output) = acceptHandshake(pipe)
                readFully(input, 20 + 24 + 10)
                val tooLong = Rfb.MAX_CUT_TEXT_BYTES + 1
                // 只发消息头（长度超限），正文一个字节都不发。
                output.write(
                    byteArrayOf(
                        3, 0, 0, 0,
                        (tooLong ushr 24).toByte(), (tooLong ushr 16).toByte(),
                        (tooLong ushr 8).toByte(), tooLong.toByte(),
                    ),
                )
                output.flush()
                // 等客户端断开；期间读到的任何字节丢弃。
                while (input.read() >= 0) {
                    // discard
                }
            } catch (_: Throwable) {
                // 客户端断开即可
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = Listener()
        val client = RfbClient(
            port = 5900, listener = listener,
            minFrameIntervalMs = 0L,
            connectionFactory = { pipe.connection },
        )
        client.connect()
        assertTrue(listener.disconnected.await(5, TimeUnit.SECONDS))
        assertTrue(listener.error?.contains("剪贴板数据长度异常") == true)
        client.close()
    }
}