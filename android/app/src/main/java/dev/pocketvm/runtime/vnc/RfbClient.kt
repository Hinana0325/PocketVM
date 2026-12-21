package dev.pocketvm.runtime.vnc

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * RFB 客户端连接：握手 + 帧缓冲增量更新循环 + 指针/键盘事件发送。
 *
 * 纯 JVM（java.net.Socket），无 Android 依赖，可用假服务端单测。
 * 只连 127.0.0.1 的自家 QEMU VNC（调用方传端口），不做局域网。
 *
 * 线程模型：[connect] 起一个读线程跑握手与消息循环；回调都在读线程上，
 * UI 层自己切线程。[sendPointer]/[sendKeyTap]/[sendText] 可从任意线程调，
 * 写出加锁串行化。[close] 任意线程可调，幂等。
 *
 * 流控：每处理完一帧 FramebufferUpdate 立即发下一次增量请求，
 * 服务端按自己的节奏回——TCG 下不额外堆积请求。
 */
class RfbClient(
    private val host: String = "127.0.0.1",
    private val port: Int,
    private val password: String? = null,
    private val listener: Listener,
    /**
     * 连接工厂，默认走 TCP socket。单测注入管道流跑假服务端，
     * 不依赖真机 QEMU 与本机 TCP。
     */
    private val connectionFactory: () -> RfbConnection = {
        SocketConnection(host, port)
    },
) {
    interface Listener {
        /** 握手完成，帧缓冲尺寸已知（读线程回调）。 */
        fun onConnected(width: Int, height: Int, name: String)

        /**
         * 一帧更新已解码进 [frameBuffer]，[dirtyRects] 为本帧脏区
         * （读线程回调；frameBuffer 在回调期间不会被改，回调返回后读线程
         * 才继续解下一帧——UI 在回调里把脏区拷走即可）。
         */
        fun onFrame(frameBuffer: FrameBuffer, dirtyRects: List<Rect>)

        /** 客户机分辨率变化，帧缓冲已重建，紧接着会有全量更新。 */
        fun onResize(width: Int, height: Int)

        /** 连接结束（正常关闭时 [error] 为 null）。只回调一次。 */
        fun onDisconnected(error: String?)
    }

    @Volatile
    private var connection: RfbConnection? = null

    @Volatile
    private var closed = false

    private val writeLock = Any()
    private var output: java.io.OutputStream? = null

    @Volatile
    var frameBuffer: FrameBuffer? = null
        private set

    fun connect() {
        val thread = Thread({ runLoop() }, "pocketvm-rfb-$port")
        thread.isDaemon = true
        thread.start()
    }

    /** 已按键跟踪：断开/失焦时释放全部，防 guest 里卡修饰键。 */
    private val keyTracker = KeyStateTracker()

    fun sendKeyDown(keysym: Int) {
        keyTracker.press(keysym)
        writeQuietly(buildKeyEvent(true, keysym))
    }

    fun sendKeyUp(keysym: Int) {
        keyTracker.release(keysym)
        writeQuietly(buildKeyEvent(false, keysym))
    }

    /** 释放全部已按键（失焦/切后台/断开前调用）。 */
    fun releaseAllKeys() {
        for (keysym in keyTracker.releaseAll()) {
            writeQuietly(buildKeyEvent(false, keysym))
        }
    }

    fun close() {
        // 关连接前先释放已按键，否则 guest 里修饰键会一直卡住。
        runCatching { releaseAllKeys() }
        closed = true
        try {
            connection?.close()
        } catch (_: IOException) {
            // 关闭失败无事可做，读线程会以 EOF/异常收尾。
        }
    }

    /** 绝对定位指针事件（客户机坐标）。未连接时静默丢弃。 */
    fun sendPointer(buttonMask: Int, x: Int, y: Int) {
        writeQuietly(buildPointerEvent(buttonMask, x, y))
    }

    /** 一次按键（按下+抬起），keysyms 为按下顺序（如 Shift+基础键）。 */
    fun sendKeyTap(keysyms: List<Int>) {
        if (keysyms.isEmpty()) return
        writeQuietly(buildKeyTap(keysyms))
    }

    /** 逐字发送文本（软键盘提交与 Send text 共用）。 */
    fun sendText(text: String) {
        for (ch in text) {
            sendKeyTap(keysymsForChar(ch))
        }
    }

    private fun writeQuietly(bytes: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: return
            try {
                out.write(bytes)
                out.flush()
            } catch (_: IOException) {
                // 写失败说明连接已断，读线程会走 onDisconnected 收尾。
                close()
            }
        }
    }

    private fun runLoop() {
        var error: String? = null
        var decoders: RfbDecoders? = null
        try {
            val conn = connectionFactory()
            connection = conn
            if (closed) conn.close()
            val input = BufferedInputStream(conn.input, 64 * 1024)
            synchronized(writeLock) { output = conn.output }
            val reader = StreamReader(input)

            val serverInit = handshake(reader)
            val fb = FrameBuffer(serverInit.width, serverInit.height)
            frameBuffer = fb
            decoders = RfbDecoders(PixelFormat.CLIENT_FORMAT)
            listener.onConnected(serverInit.width, serverInit.height, serverInit.name)

            writeOrThrow(buildSetPixelFormat(PixelFormat.CLIENT_FORMAT))
            writeOrThrow(buildSetEncodings(Rfb.SUPPORTED_ENCODINGS))
            writeOrThrow(
                buildFramebufferUpdateRequest(
                    incremental = false, x = 0, y = 0,
                    width = fb.width, height = fb.height,
                ),
            )

            messageLoop(reader, fb, decoders)
        } catch (e: RfbException) {
            error = e.message
        } catch (e: EOFException) {
            error = if (closed) null else "连接被服务端关闭"
        } catch (e: IOException) {
            error = if (closed) null else "连接失败：${e.message}"
        } catch (e: Exception) {
            error = if (closed) null else "画面连接异常：${e.message}"
        } catch (e: Throwable) {
            // Error（OOM 等）也不能穿透读线程杀掉整个 App（issue #4 闪退
            // 嫌疑二）：画面断开可以重连，App 闪退连 QEMU 状态都丢。
            error = if (closed) null else "画面连接异常：${e.message ?: e.javaClass.simpleName}"
        } finally {
            decoders?.close()
            synchronized(writeLock) { output = null }
            try {
                connection?.close()
            } catch (_: IOException) {
            }
            listener.onDisconnected(if (closed) null else error)
        }
    }

    private fun writeOrThrow(bytes: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: throw IOException("连接未建立")
            out.write(bytes)
            out.flush()
        }
    }

    /** RFB 3.8 握手：版本 → 安全类型 →（密码）→ ClientInit → ServerInit。 */
    private fun handshake(reader: ByteReader): ServerInit {
        val versionBytes = ByteArray(12)
        reader.readFully(versionBytes, 0, 12)
        val (major, minor) = parseProtocolVersion(versionBytes)
        if (major != 3 || minor < 8) {
            // 3.7 及更早的安全协商流程不同；QEMU 是 3.8，不兼容旧版。
            throw RfbException("服务端 RFB 版本 $major.$minor 不支持（需要 3.8）")
        }
        writeOrThrow(Rfb.PROTOCOL_VERSION.toByteArray(Charsets.US_ASCII))

        val count = reader.readByte()
        if (count == 0) {
            // 失败：随后是 u32 长度 + 原因串。
            val length = reader.readU32()
            val reason = ByteArray(length.coerceIn(0, 4096))
            reader.readFully(reason, 0, reason.size)
            throw RfbException(
                "服务端拒绝连接：${String(reason, Charsets.UTF_8)}",
            )
        }
        val offered = IntArray(count) { reader.readByte() }
        val chosen = chooseSecurityType(offered, hasPassword = !password.isNullOrEmpty())
        writeOrThrow(byteArrayOf(chosen.toByte()))

        if (chosen == Rfb.SECURITY_VNC_AUTH) {
            val challenge = ByteArray(16)
            reader.readFully(challenge, 0, 16)
            writeOrThrow(vncAuthResponse(password.orEmpty(), challenge))
        }
        // SecurityResult：None 在 3.8 也要读（3.7 的 None 没有这一步）。
        val result = reader.readU32()
        if (result != 0) {
            val length = reader.readU32()
            val reason = ByteArray(length.coerceIn(0, 4096))
            reader.readFully(reason, 0, reason.size)
            throw RfbException(
                "VNC 认证失败：${String(reason, Charsets.UTF_8)}",
            )
        }

        // ClientInit：shared=1，与外部 VNC 客户端共存不互踢。
        writeOrThrow(byteArrayOf(1))

        val header = ByteArray(24)
        reader.readFully(header, 0, 24)
        val nameLength = getU32(header, 20)
        if (nameLength < 0 || nameLength > 65536) {
            throw RfbException("ServerInit 名字长度异常：$nameLength")
        }
        val full = ByteArray(24 + nameLength)
        header.copyInto(full)
        reader.readFully(full, 24, nameLength)
        val init = parseServerInit(full)
        if (init.width <= 0 || init.height <= 0 ||
            init.width > MAX_DIMENSION || init.height > MAX_DIMENSION
        ) {
            throw RfbException("客户机分辨率异常：${init.width}x${init.height}")
        }
        return init
    }

    private fun messageLoop(reader: ByteReader, fb: FrameBuffer, decoders: RfbDecoders) {
        while (!closed) {
            when (val type = reader.readByte()) {
                Rfb.MSG_FRAMEBUFFER_UPDATE -> {
                    reader.readByte() // padding
                    val rectCount = reader.readU16()
                    val dirty = ArrayList<Rect>(rectCount)
                    var resized = false
                    repeat(rectCount) {
                        val x = reader.readU16()
                        val y = reader.readU16()
                        val w = reader.readU16()
                        val h = reader.readU16()
                        val encoding = reader.readU32()
                        if (encoding == Rfb.ENCODING_DESKTOP_SIZE) {
                            if (w in 1..MAX_DIMENSION && h in 1..MAX_DIMENSION) {
                                fb.resize(w, h)
                                resized = true
                                listener.onResize(w, h)
                            }
                        } else {
                            val rect = Rect(x, y, w, h)
                            decoders.decode(reader, fb, rect, encoding)
                            fb.clip(rect)?.let { dirty.add(it) }
                        }
                    }
                    if (dirty.isNotEmpty() || resized) {
                        listener.onFrame(fb, dirty)
                    }
                    // 立即请求下一帧：增量；刚改尺寸则全量补齐新帧缓冲。
                    writeOrThrow(
                        buildFramebufferUpdateRequest(
                            incremental = !resized, x = 0, y = 0,
                            width = fb.width, height = fb.height,
                        ),
                    )
                }
                Rfb.MSG_SET_COLOUR_MAP_ENTRIES -> {
                    reader.readByte() // padding
                    reader.readU16() // first colour
                    val colours = reader.readU16()
                    reader.skipFully(colours * 6)
                }
                Rfb.MSG_BELL -> Unit
                Rfb.MSG_SERVER_CUT_TEXT -> {
                    reader.skipFully(3) // padding
                    val length = reader.readU32()
                    if (length < 0) throw RfbException("剪贴板数据长度异常")
                    // 阶段 1 不做剪贴板同步（阶段 3），只跳过。
                    reader.skipFully(length)
                }
                else -> throw RfbException("服务端消息类型不支持：$type")
            }
        }
    }

    private class StreamReader(private val input: InputStream) : ByteReader {
        override fun readByte(): Int {
            val b = input.read()
            if (b < 0) throw EOFException("连接关闭")
            return b
        }

        override fun readFully(buffer: ByteArray, offset: Int, length: Int) {
            var done = 0
            while (done < length) {
                val n = input.read(buffer, offset + done, length - done)
                if (n < 0) throw EOFException("连接关闭")
                done += n
            }
        }
    }

    private companion object {
        const val MAX_DIMENSION = 8192
    }
}

/** 一条已建立的双向字节流连接（生产为 TCP socket，单测为管道流）。 */
interface RfbConnection {
    val input: InputStream
    val output: java.io.OutputStream
    fun close()
}

private class SocketConnection(host: String, port: Int) : RfbConnection {
    private val socket = Socket().apply {
        tcpNoDelay = true
        connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
    }
    override val input: InputStream get() = socket.getInputStream()
    override val output: java.io.OutputStream get() = socket.getOutputStream()
    override fun close() = socket.close()

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
    }
}
