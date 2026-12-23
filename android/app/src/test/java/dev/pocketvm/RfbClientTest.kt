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
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 用管道流假 RFB 服务端跑完整握手/帧更新/输入事件/改尺寸，
 * 不依赖真机 QEMU 与本机 TCP。真机效果仍需人工验收
 * （见 docs/vnc-builtin-plan.md）。
 */
class RfbClientTest {

    private class RecordingListener : RfbClient.Listener {
        val connected = CountDownLatch(1)
        val frames = CountDownLatch(2)
        val resized = CountDownLatch(1)
        val disconnected = CountDownLatch(1)

        @Volatile var width = 0
        @Volatile var height = 0
        @Volatile var error: String? = null
        @Volatile var lastPixels: IntArray? = null

        override fun onConnected(width: Int, height: Int, name: String) {
            this.width = width
            this.height = height
            connected.countDown()
        }

        override fun onFrame(frameBuffer: FrameBuffer, dirtyRects: List<Rect>) {
            lastPixels = frameBuffer.pixels.copyOf()
            frames.countDown()
        }

        override fun onResize(width: Int, height: Int) {
            resized.countDown()
        }

        override fun onDisconnected(error: String?) {
            this.error = error
            disconnected.countDown()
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
            check(n > 0) { "假服务端读到 EOF（还差 ${length - done} 字节）" }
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

    @Test
    fun `None 握手加帧更新加输入事件加改尺寸`() {
        val pipe = pipe()
        val serverError = arrayOfNulls<Throwable>(1)
        val inputEvents = arrayOfNulls<ByteArray>(1)
        val serverReadFull = CountDownLatch(1)
        val serverThread = Thread {
            try {
                run {
                    val input = pipe.serverInput
                    val output: OutputStream = pipe.serverOutput
                    output.write("RFB 003.008\n".toByteArray())
                    val clientVersion = readFully(input, 12)
                    check(String(clientVersion) == "RFB 003.008\n")
                    output.write(byteArrayOf(1, 1)) // 1 种：None
                    check(input.read() == 1)
                    output.write(byteArrayOf(0, 0, 0, 0)) // SecurityResult OK
                    check(input.read() == 1) // ClientInit shared
                    output.write(serverInit(4, 2, "fake-qemu"))
                    output.flush()
                    // SetPixelFormat(20) + SetEncodings(4+5*4)
                    val spf = readFully(input, 20)
                    check(spf[0].toInt() == 0 && spf[4].toInt() == 32)
                    val enc = readFully(input, 24)
                    check(enc[0].toInt() == 2 && enc[3].toInt() == 5)
                    // 首次全量更新请求
                    val request = readFully(input, 10)
                    check(request[0].toInt() == 3 && request[1].toInt() == 0)
                    // 一帧 Raw 4x2：第一行红绿蓝白，第二行全黑
                    val frame = ArrayList<Byte>()
                    frame.add(0); frame.add(0); frame.add(0); frame.add(1) // 1 个矩形
                    frame.addAll(listOf(0, 0, 0, 0, 0, 4, 0, 2, 0, 0, 0, 0)) // rect+Raw
                    fun px(r: Int, g: Int, b: Int) {
                        frame.add(b.toByte()); frame.add(g.toByte())
                        frame.add(r.toByte()); frame.add(0)
                    }
                    px(255, 0, 0); px(0, 255, 0); px(0, 0, 255); px(255, 255, 255)
                    repeat(4) { px(0, 0, 0) }
                    output.write(frame.toByteArray())
                    output.flush()
                    // 增量请求
                    val incremental = readFully(input, 10)
                    check(incremental[1].toInt() == 1)
                    // 改尺寸到 2x2（DesktopSize 伪编码 -223）
                    output.write(
                        byteArrayOf(
                            0, 0, 0, 1,
                            0, 0, 0, 0, 0, 2, 0, 2,
                            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21,
                        ),
                    )
                    output.flush()
                    // 改尺寸后应是全量请求
                    val fullAgain = readFully(input, 10)
                    check(fullAgain[1].toInt() == 0)
                    serverReadFull.countDown()
                    // 客户端发来的指针 + 按键事件
                    inputEvents[0] = readFully(input, 6 + 8)
                }
            } catch (t: Throwable) {
                serverError[0] = t
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = RecordingListener()
        val client = RfbClient(
            port = 5900, listener = listener,
            connectionFactory = { pipe.connection },
        )
        client.connect()
        assertTrue(listener.connected.await(5, TimeUnit.SECONDS))
        assertEquals(4, listener.width)
        assertEquals(2, listener.height)
        assertTrue(listener.frames.await(5, TimeUnit.SECONDS))
        assertTrue(listener.resized.await(5, TimeUnit.SECONDS))
        // 改尺寸后帧缓冲重建为 2x2 黑
        assertEquals(4, listener.lastPixels?.size)

        // 等假服务端读完全量请求再发输入：帧间隔节流下请求与输入可能乱序。
        assertTrue(serverReadFull.await(5, TimeUnit.SECONDS))
        client.sendPointer(Rfb.BUTTON_LEFT, 3, 1)
        client.sendKeyTap(listOf(Rfb.KEYSYM_RETURN))
        serverThread.join(5_000)
        client.close()
        assertTrue(listener.disconnected.await(5, TimeUnit.SECONDS))
        serverError[0]?.let { throw AssertionError("假服务端失败", it) }
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 3, 0, 1, 4, 1, 0, 0, 0, 0, 0xFF.toByte(), 0x0D),
            inputEvents[0],
        )
    }

    @Test
    fun `改尺寸后未补齐则继续请求全量`() {
        // iDroid 924da7b：resize 后只补一次、客户端还在画旧缓冲。这里钉住
        // 「补齐到整屏为止」：部分帧到达时仍要发非增量请求，整屏帧之后才回增量。
        val pipe = pipe()
        val serverError = arrayOfNulls<Throwable>(1)
        val fullyRequested = CountDownLatch(1)
        val incrementalAfterPatch = CountDownLatch(1)
        val serverThread = Thread {
            try {
                run {
                    val input = pipe.serverInput
                    val output: OutputStream = pipe.serverOutput
                    output.write("RFB 003.008\n".toByteArray())
                    readFully(input, 12)
                    output.write(byteArrayOf(1, 1)) // None
                    check(input.read() == 1)
                    output.write(byteArrayOf(0, 0, 0, 0))
                    check(input.read() == 1)
                    output.write(serverInit(4, 2, "fake"))
                    output.flush()
                    readFully(input, 20 + 24)
                    readFully(input, 10) // 首帧全量请求
                    // 改尺寸到 2x2
                    output.write(
                        byteArrayOf(
                            0, 0, 0, 1,
                            0, 0, 0, 0, 0, 2, 0, 2,
                            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21,
                        ),
                    )
                    output.flush()
                    check(readFully(input, 10)[1].toInt() == 0) { "改尺寸后应发全量请求" }
                    // 只补了一个 1x1 角：不算补齐
                    output.write(
                        byteArrayOf(
                            0, 0, 0, 1,
                            0, 0, 0, 0, 0, 1, 0, 1,
                            0, 0, 0, 0, // Raw
                            0, 0, 0xFF.toByte(), 0,
                        ),
                    )
                    output.flush()
                    val stillFull = readFully(input, 10)
                    check(stillFull[1].toInt() == 0) { "只补一部分时仍应全量" }
                    fullyRequested.countDown()
                    // 整屏 2x2 补齐
                    val frame = ArrayList<Byte>()
                    frame.addAll(listOf<Byte>(0, 0, 0, 1))
                    frame.addAll(listOf<Byte>(0, 0, 0, 0, 0, 2, 0, 2, 0, 0, 0, 0))
                    repeat(4) { frame.addAll(listOf<Byte>(0, 0, 0, 0)) }
                    output.write(frame.toByteArray())
                    output.flush()
                    val backToIncremental = readFully(input, 10)
                    if (backToIncremental[1].toInt() == 1) incrementalAfterPatch.countDown()
                }
            } catch (t: Throwable) {
                serverError[0] = t
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = RecordingListener()
        val client = RfbClient(
            port = 5900, listener = listener,
            connectionFactory = { pipe.connection },
            minFrameIntervalMs = 0L,
        )
        client.connect()
        assertTrue(listener.connected.await(5, TimeUnit.SECONDS))
        assertTrue(fullyRequested.await(5, TimeUnit.SECONDS))
        assertTrue(incrementalAfterPatch.await(5, TimeUnit.SECONDS))
        client.close()
        serverThread.join(5_000)
        serverError[0]?.let { throw AssertionError("假服务端失败", it) }
    }

    @Test
    fun `VNC 密码握手`() {
        val pipe = pipe()
        val serverError = arrayOfNulls<Throwable>(1)
        // onConnected 在客户端发出 SetPixelFormat 等消息之前回调，
        // 测试线程若抢先 close，服务端读那 54 字节会撞 EOF（CI 实测竞态）。
        val serverConsumedInit = CountDownLatch(1)
        val serverThread = Thread {
            try {
                run {
                    val input = pipe.serverInput
                    val output = pipe.serverOutput
                    output.write("RFB 003.008\n".toByteArray())
                    readFully(input, 12)
                    output.write(byteArrayOf(1, 2)) // 1 种：VNC Authentication
                    check(input.read() == 2)
                    output.write(ByteArray(16) { it.toByte() }) // 挑战 00..0f
                    output.flush()
                    val response = readFully(input, 16)
                    // "password" 的 DES 应答（openssl 向量，见 RfbProtocolTest）
                    val expected = byteArrayOf(
                        0xb8.toByte(), 0x66, 0x92.toByte(), 0x41, 0x25,
                        0xc8.toByte(), 0xee.toByte(), 0xbb.toByte(), 0x9d.toByte(),
                        0xeb.toByte(), 0xc1.toByte(), 0xdb.toByte(), 0x61,
                        0xc5.toByte(), 0x38, 0xe2.toByte(),
                    )
                    check(response.contentEquals(expected)) { "密码应答不对" }
                    output.write(byteArrayOf(0, 0, 0, 0))
                    check(input.read() == 1)
                    output.write(serverInit(800, 600, "fake-qemu"))
                    output.flush()
                    readFully(input, 20 + 24 + 10)
                    serverConsumedInit.countDown()
                    // 保持连接直到客户端关闭
                    while (input.read() >= 0) {
                        // 丢弃
                    }
                }
            } catch (t: Throwable) {
                serverError[0] = t
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = RecordingListener()
        val client = RfbClient(
            port = 5900,
            password = "password",
            listener = listener,
            connectionFactory = { pipe.connection },
        )
        client.connect()
        assertTrue(listener.connected.await(5, TimeUnit.SECONDS))
        assertEquals(800, listener.width)
        assertTrue(serverConsumedInit.await(5, TimeUnit.SECONDS))
        client.close()
        assertTrue(listener.disconnected.await(5, TimeUnit.SECONDS))
        serverThread.join(5_000)
        serverError[0]?.let { throw AssertionError("假服务端失败", it) }
    }

    @Test
    fun `认证失败给出中文原因`() {
        val pipe = pipe()
        val serverThread = Thread {
            try {
                run {
                    val input = pipe.serverInput
                    val output = pipe.serverOutput
                    output.write("RFB 003.008\n".toByteArray())
                    readFully(input, 12)
                    output.write(byteArrayOf(1, 2))
                    check(input.read() == 2)
                    output.write(ByteArray(16))
                    output.flush()
                    readFully(input, 16)
                    val reason = "bad password"
                    output.write(byteArrayOf(0, 0, 0, 1)) // SecurityResult 失败
                    output.write(byteArrayOf(0, 0, 0, reason.length.toByte()))
                    output.write(reason.toByteArray())
                    output.flush()
                }
            } catch (_: Throwable) {
                // 客户端断开即可
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val listener = RecordingListener()
        val client = RfbClient(
            port = 5900,
            password = "wrong",
            listener = listener,
            connectionFactory = { pipe.connection },
        )
        client.connect()
        assertTrue(listener.disconnected.await(5, TimeUnit.SECONDS))
        assertTrue(listener.error?.contains("认证失败") == true)
    }
}
