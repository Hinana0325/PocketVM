package dev.pocketvm

import dev.pocketvm.runtime.vnc.PixelFormat
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbException
import dev.pocketvm.runtime.vnc.buildFramebufferUpdateRequest
import dev.pocketvm.runtime.vnc.buildKeyEvent
import dev.pocketvm.runtime.vnc.buildKeyTap
import dev.pocketvm.runtime.vnc.buildPointerEvent
import dev.pocketvm.runtime.vnc.buildSetEncodings
import dev.pocketvm.runtime.vnc.buildSetPixelFormat
import dev.pocketvm.runtime.vnc.chooseSecurityType
import dev.pocketvm.runtime.vnc.fitLayout
import dev.pocketvm.runtime.vnc.keysymsForChar
import dev.pocketvm.runtime.vnc.mapToGuest
import dev.pocketvm.runtime.vnc.parseProtocolVersion
import dev.pocketvm.runtime.vnc.parseServerInit
import dev.pocketvm.runtime.vnc.vncAuthResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RfbProtocolTest {

    @Test
    fun `解析协议版本`() {
        assertEquals(3 to 8, parseProtocolVersion("RFB 003.008\n".toByteArray()))
        assertThrows(RfbException::class.java) {
            parseProtocolVersion("HTTP/1.1 200".toByteArray())
        }
    }

    @Test
    fun `安全类型选择`() {
        // QEMU 无密码：只提供 None。
        assertEquals(Rfb.SECURITY_NONE, chooseSecurityType(intArrayOf(1), hasPassword = false))
        // QEMU password=on：只提供 VNC Authentication。
        assertEquals(Rfb.SECURITY_VNC_AUTH, chooseSecurityType(intArrayOf(2), hasPassword = true))
        // 两者都提供且配了密码：优先密码。
        assertEquals(Rfb.SECURITY_VNC_AUTH, chooseSecurityType(intArrayOf(1, 2), hasPassword = true))
        // 两者都提供但没配密码：走 None。
        assertEquals(Rfb.SECURITY_NONE, chooseSecurityType(intArrayOf(1, 2), hasPassword = false))
        // 需要密码但没配：报错。
        assertThrows(RfbException::class.java) {
            chooseSecurityType(intArrayOf(2), hasPassword = false)
        }
        // 不认识的类型：报错。
        assertThrows(RfbException::class.java) {
            chooseSecurityType(intArrayOf(19), hasPassword = true)
        }
    }

    @Test
    fun `VNC 密码应答与 openssl DES 向量一致`() {
        // 密钥 = "password" 每字节位序翻转 = 0e86ceceeef64e26，
        // openssl enc -des-ecb -provider legacy 加密 00..0f 的结果。
        val challenge = ByteArray(16) { it.toByte() }
        val expected = byteArrayOf(
            0xb8.toByte(), 0x66, 0x92.toByte(), 0x41, 0x25, 0xc8.toByte(),
            0xee.toByte(), 0xbb.toByte(), 0x9d.toByte(), 0xeb.toByte(),
            0xc1.toByte(), 0xdb.toByte(), 0x61, 0xc5.toByte(), 0x38,
            0xe2.toByte(),
        )
        assertArrayEquals(expected, vncAuthResponse("password", challenge))
        // 超过 8 字符截断，与 8 字符等价。
        assertArrayEquals(expected, vncAuthResponse("passwordXYZ", challenge))
    }

    @Test
    fun `解析 ServerInit`() {
        val name = "QEMU (PocketVM)"
        val bytes = ByteArray(24 + name.length)
        bytes[0] = 0x03; bytes[1] = 0x20.toByte() // 800
        bytes[2] = 0x02; bytes[3] = 0x58 // 600
        PixelFormat.CLIENT_FORMAT.toBytes().copyInto(bytes, 4)
        bytes[23] = name.length.toByte()
        name.toByteArray().copyInto(bytes, 24)
        val init = parseServerInit(bytes)
        assertEquals(800, init.width)
        assertEquals(600, init.height)
        assertEquals(PixelFormat.CLIENT_FORMAT, init.pixelFormat)
        assertEquals(name, init.name)
    }

    @Test
    fun `客户端固定像素格式的线序是 BGRX 且 CPIXEL 三字节`() {
        val format = PixelFormat.CLIENT_FORMAT
        assertEquals(4, format.bytesPerPixel)
        assertEquals(3, format.cpixelBytes)
        // 线上 [B=0x30, G=0x20, R=0x10, X=0] → ARGB 0xFF102030
        val wire = byteArrayOf(0x30, 0x20, 0x10, 0x00)
        assertEquals(0xFF102030.toInt(), format.pixelToArgb(wire, 0, 4))
        // CPIXEL [B,G,R] 同结果
        assertEquals(0xFF102030.toInt(), format.pixelToArgb(wire, 0, 3))
    }

    @Test
    fun `SetPixelFormat 与 SetEncodings 字节布局`() {
        val spf = buildSetPixelFormat(PixelFormat.CLIENT_FORMAT)
        assertEquals(20, spf.size)
        assertEquals(0, spf[0].toInt())
        assertEquals(32, spf[4].toInt()) // bitsPerPixel
        assertEquals(24, spf[5].toInt()) // depth
        assertEquals(0, spf[6].toInt()) // little endian
        assertEquals(16, spf[14].toInt()) // redShift
        assertEquals(8, spf[15].toInt()) // greenShift
        assertEquals(0, spf[16].toInt()) // blueShift

        val enc = buildSetEncodings(Rfb.SUPPORTED_ENCODINGS)
        assertEquals(4 + 5 * 4, enc.size)
        assertEquals(2, enc[0].toInt())
        assertEquals(5, enc[3].toInt()) // 编码个数
        // 最后一个是 DesktopSize -223 = 0xFFFFFF21
        assertEquals(0xFF.toByte(), enc[20])
        assertEquals(0x21.toByte(), enc[23])
    }

    @Test
    fun `更新请求与指针键盘事件字节布局`() {
        val req = buildFramebufferUpdateRequest(true, 0, 0, 800, 600)
        assertArrayEquals(
            byteArrayOf(3, 1, 0, 0, 0, 0, 0x03, 0x20, 0x02, 0x58),
            req,
        )
        val pointer = buildPointerEvent(Rfb.BUTTON_LEFT, 100, 50)
        assertArrayEquals(byteArrayOf(5, 1, 0, 100, 0, 50), pointer)
        // 坐标钳制到 u16
        val clamped = buildPointerEvent(0, -5, 70000)
        assertArrayEquals(
            byteArrayOf(5, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte()),
            clamped,
        )
        val key = buildKeyEvent(true, Rfb.KEYSYM_RETURN)
        assertArrayEquals(
            byteArrayOf(4, 1, 0, 0, 0, 0, 0xFF.toByte(), 0x0D),
            key,
        )
        // Shift+A：按下 Shift、按下 a、抬起 a、抬起 Shift
        val tap = buildKeyTap(listOf(Rfb.KEYSYM_SHIFT_L, 'a'.code))
        assertEquals(32, tap.size)
        assertEquals(1, tap[1].toInt()) // Shift 按下
        assertEquals(1, tap[9].toInt()) // a 按下
        assertEquals(0, tap[17].toInt()) // a 抬起
        assertEquals(0, tap[25].toInt()) // Shift 抬起
    }

    @Test
    fun `字符到 keysym 映射`() {
        assertEquals(listOf('a'.code), keysymsForChar('a'))
        assertEquals(listOf('5'.code), keysymsForChar('5'))
        assertEquals(listOf(Rfb.KEYSYM_SHIFT_L, 'a'.code), keysymsForChar('A'))
        assertEquals(listOf(Rfb.KEYSYM_SHIFT_L, '1'.code), keysymsForChar('!'))
        assertEquals(listOf(Rfb.KEYSYM_SHIFT_L, '/'.code), keysymsForChar('?'))
        assertEquals(listOf('-'.code), keysymsForChar('-'))
        assertEquals(listOf(' '.code), keysymsForChar(' '))
        assertEquals(listOf(Rfb.KEYSYM_RETURN), keysymsForChar('\n'))
        assertEquals(listOf(Rfb.KEYSYM_TAB), keysymsForChar('\t'))
        assertEquals(listOf(Rfb.KEYSYM_BACKSPACE), keysymsForChar('\u0008'))
        // 非 ASCII 走 Unicode keysym
        assertEquals(listOf(0x01000000 + '中'.code), keysymsForChar('中'))
    }

    @Test
    fun `等比缩放布局与触控坐标映射`() {
        // 800x600 画面进 1000x1000 容器：scale=1.25，上下黑边各 125
        val layout = fitLayout(1000f, 1000f, 800, 600)
        assertEquals(1.25f, layout.scale, 0.001f)
        assertEquals(0f, layout.offsetX, 0.001f)
        assertEquals(125f, layout.offsetY, 0.001f)
        assertEquals(0 to 0, mapToGuest(0f, 125f, layout, 800, 600))
        assertEquals(400 to 300, mapToGuest(500f, 500f, layout, 800, 600))
        // 黑边上钳制到边缘
        assertEquals(0 to 0, mapToGuest(-50f, 0f, layout, 800, 600))
        assertEquals(799 to 599, mapToGuest(2000f, 2000f, layout, 800, 600))
        // 无效布局
        assertNull(mapToGuest(0f, 0f, fitLayout(0f, 0f, 800, 600), 800, 600))
    }
}
