package dev.pocketvm

import dev.pocketvm.runtime.vnc.ByteArrayReader
import dev.pocketvm.runtime.vnc.FrameBuffer
import dev.pocketvm.runtime.vnc.Rect
import dev.pocketvm.runtime.vnc.Rfb
import dev.pocketvm.runtime.vnc.RfbDecoders
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.zip.Deflater

class RfbDecodersTest {

    private val red = 0xFFFF0000.toInt()
    private val green = 0xFF00FF00.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** 32bpp 线上像素 [B,G,R,X]。 */
    private fun px(argb: Int): ByteArray = byteArrayOf(
        (argb and 0xFF).toByte(),
        (argb ushr 8 and 0xFF).toByte(),
        (argb ushr 16 and 0xFF).toByte(),
        0,
    )

    /** ZRLE CPIXEL [B,G,R]。 */
    private fun cp(argb: Int): ByteArray = byteArrayOf(
        (argb and 0xFF).toByte(),
        (argb ushr 8 and 0xFF).toByte(),
        (argb ushr 16 and 0xFF).toByte(),
    )

    private fun zrleRect(tileData: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(tileData)
        deflater.finish()
        val buffer = ByteArray(tileData.size + 64)
        val length = deflater.deflate(buffer)
        deflater.end()
        val out = ByteArray(4 + length)
        out[0] = (length ushr 24).toByte()
        out[1] = (length ushr 16).toByte()
        out[2] = (length ushr 8).toByte()
        out[3] = length.toByte()
        buffer.copyInto(out, 4, 0, length)
        return out
    }

    @Test
    fun `Raw 解码`() {
        val fb = FrameBuffer(2, 2)
        val data = px(red) + px(green) + px(blue) + px(white)
        RfbDecoders().decode(ByteArrayReader(data), fb, Rect(0, 0, 2, 2), Rfb.ENCODING_RAW)
        assertEquals(red, fb.pixels[0])
        assertEquals(green, fb.pixels[1])
        assertEquals(blue, fb.pixels[2])
        assertEquals(white, fb.pixels[3])
    }

    @Test
    fun `CopyRect 含重叠拷贝`() {
        val fb = FrameBuffer(4, 1)
        fb.pixels[0] = red; fb.pixels[1] = green
        fb.pixels[2] = blue; fb.pixels[3] = white
        // 把 (0,0,3,1) 拷到 (1,0)：重叠区必须按拷贝前内容。
        val data = byteArrayOf(0, 0, 0, 0)
        RfbDecoders().decode(ByteArrayReader(data), fb, Rect(1, 0, 3, 1), Rfb.ENCODING_COPY_RECT)
        assertEquals(red, fb.pixels[0])
        assertEquals(red, fb.pixels[1])
        assertEquals(green, fb.pixels[2])
        assertEquals(blue, fb.pixels[3])
    }

    @Test
    fun `Hextile 背景前景与子矩形且背景跨瓦片保持`() {
        val fb = FrameBuffer(20, 10)
        // 瓦片1 (16x10)：bg=红 fg=绿，1 个子矩形 (1,1,3x2)
        // 瓦片2 (4x10)：subencoding=0，沿用红色背景
        val data = byteArrayOf(14) + px(red) + px(green) +
            byteArrayOf(1, 0x11, 0x21) +
            byteArrayOf(0)
        RfbDecoders().decode(ByteArrayReader(data), fb, Rect(0, 0, 20, 10), Rfb.ENCODING_HEXTILE)
        assertEquals(red, fb.pixels[0]) // (0,0) 背景
        assertEquals(green, fb.pixels[1 * 20 + 1]) // 子矩形左上
        assertEquals(green, fb.pixels[2 * 20 + 3]) // 子矩形右下 (3,2)
        assertEquals(red, fb.pixels[3 * 20 + 1]) // 子矩形下方回背景
        assertEquals(red, fb.pixels[19]) // 瓦片2 沿用背景
    }

    @Test
    fun `Hextile Raw 瓦片与彩色子矩形`() {
        val fb = FrameBuffer(2, 2)
        val rawTile = byteArrayOf(1) + px(red) + px(green) + px(blue) + px(white)
        RfbDecoders().decode(ByteArrayReader(rawTile), fb, Rect(0, 0, 2, 2), Rfb.ENCODING_HEXTILE)
        assertEquals(white, fb.pixels[3])

        val fb2 = FrameBuffer(4, 4)
        // bg=蓝，子矩形自带颜色：1 个白色子矩形 (0,0,2x2)
        val coloured = byteArrayOf(26) + px(blue) +
            byteArrayOf(1) + px(white) + byteArrayOf(0x00, 0x11)
        RfbDecoders().decode(ByteArrayReader(coloured), fb2, Rect(0, 0, 4, 4), Rfb.ENCODING_HEXTILE)
        assertEquals(white, fb2.pixels[0])
        assertEquals(white, fb2.pixels[1 * 4 + 1])
        assertEquals(blue, fb2.pixels[3 * 4 + 3])
    }

    @Test
    fun `ZRLE 纯色瓦片`() {
        val fb = FrameBuffer(10, 10)
        val tile = byteArrayOf(1) + cp(blue)
        RfbDecoders().decode(
            ByteArrayReader(zrleRect(tile)), fb, Rect(0, 0, 10, 10), Rfb.ENCODING_ZRLE,
        )
        assertEquals(blue, fb.pixels[0])
        assertEquals(blue, fb.pixels[99])
    }

    @Test
    fun `ZRLE 打包调色板 1bpp 与 2bpp`() {
        // 2 色 8x2：行0 交替，行1 前半绿后半红
        val fb = FrameBuffer(8, 2)
        val tile = byteArrayOf(2) + cp(red) + cp(green) +
            byteArrayOf(0b01010101, 0b11110000.toByte())
        RfbDecoders().decode(
            ByteArrayReader(zrleRect(tile)), fb, Rect(0, 0, 8, 2), Rfb.ENCODING_ZRLE,
        )
        assertEquals(red, fb.pixels[0])
        assertEquals(green, fb.pixels[1])
        assertEquals(green, fb.pixels[8])
        assertEquals(red, fb.pixels[15])

        // 4 色 4x1：索引 0,1,2,3 → 0b00011011
        val fb2 = FrameBuffer(4, 1)
        val tile2 = byteArrayOf(4) + cp(red) + cp(green) + cp(blue) + cp(white) +
            byteArrayOf(0b00011011)
        RfbDecoders().decode(
            ByteArrayReader(zrleRect(tile2)), fb2, Rect(0, 0, 4, 1), Rfb.ENCODING_ZRLE,
        )
        assertEquals(red, fb2.pixels[0])
        assertEquals(green, fb2.pixels[1])
        assertEquals(blue, fb2.pixels[2])
        assertEquals(white, fb2.pixels[3])
    }

    @Test
    fun `ZRLE 纯 RLE 与调色板 RLE`() {
        // 4x2：红 x5（长度字节 4），绿 x3（长度字节 2）
        val fb = FrameBuffer(4, 2)
        val tile = byteArrayOf(128.toByte()) + cp(red) + byteArrayOf(4) +
            cp(green) + byteArrayOf(2)
        RfbDecoders().decode(
            ByteArrayReader(zrleRect(tile)), fb, Rect(0, 0, 4, 2), Rfb.ENCODING_ZRLE,
        )
        assertEquals(red, fb.pixels[4])
        assertEquals(green, fb.pixels[5])
        assertEquals(green, fb.pixels[7])

        // 调色板 RLE 4x2：红 x4、绿 x1、绿 x3
        val fb2 = FrameBuffer(4, 2)
        val tile2 = byteArrayOf(130.toByte()) + cp(red) + cp(green) +
            byteArrayOf(0x80.toByte(), 3, 1, 0x81.toByte(), 2)
        RfbDecoders().decode(
            ByteArrayReader(zrleRect(tile2)), fb2, Rect(0, 0, 4, 2), Rfb.ENCODING_ZRLE,
        )
        assertEquals(red, fb2.pixels[3])
        assertEquals(green, fb2.pixels[4])
        assertEquals(green, fb2.pixels[7])
    }

    @Test
    fun `ZRLE Raw 瓦片与跨矩形连续 zlib 流`() {
        val decoders = RfbDecoders()
        val fb = FrameBuffer(4, 2)
        // 同一条 zlib 流分两块投喂：第一块 SYNC_FLUSH，第二块 finish。
        val tile1 = byteArrayOf(1) + cp(red) // 2x2 纯红
        val tile2 = byteArrayOf(0) + cp(green) + cp(blue) + cp(white) + cp(red) // 2x2 Raw
        val deflater = Deflater()
        deflater.setInput(tile1)
        val buf1 = ByteArray(256)
        var len1 = 0
        while (true) {
            val n = deflater.deflate(buf1, len1, buf1.size - len1, Deflater.SYNC_FLUSH)
            len1 += n
            if (deflater.needsInput()) break
        }
        deflater.setInput(tile2)
        deflater.finish()
        val buf2 = ByteArray(256)
        val len2 = deflater.deflate(buf2)
        deflater.end()

        fun wrap(buf: ByteArray, length: Int): ByteArray {
            val out = ByteArray(4 + length)
            out[3] = length.toByte()
            buf.copyInto(out, 4, 0, length)
            return out
        }
        decoders.decode(
            ByteArrayReader(wrap(buf1, len1)), fb, Rect(0, 0, 2, 2), Rfb.ENCODING_ZRLE,
        )
        decoders.decode(
            ByteArrayReader(wrap(buf2, len2)), fb, Rect(2, 0, 2, 2), Rfb.ENCODING_ZRLE,
        )
        assertEquals(red, fb.pixels[0])
        assertEquals(green, fb.pixels[2])
        assertEquals(blue, fb.pixels[3])
        assertEquals(white, fb.pixels[6])
        assertEquals(red, fb.pixels[7])
        decoders.close()
    }

    @Test
    fun `帧缓冲裁剪与改尺寸`() {
        val fb = FrameBuffer(10, 10)
        assertEquals(Rect(0, 0, 5, 5), fb.clip(Rect(-5, -5, 10, 10)))
        assertEquals(null, fb.clip(Rect(20, 20, 5, 5)))
        fb.resize(4, 3)
        assertEquals(4, fb.width)
        assertEquals(12, fb.pixels.size)
        assertEquals(FrameBuffer.OPAQUE_BLACK, fb.pixels[0])
    }
}
