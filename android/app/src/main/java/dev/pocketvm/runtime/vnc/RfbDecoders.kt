package dev.pocketvm.runtime.vnc

import java.io.EOFException
import java.util.zip.Inflater

/**
 * 帧缓冲与编码解码（纯 JVM，无 Android 依赖，可单测）。
 *
 * 解码目标是 [FrameBuffer.pixels]（ARGB Int 数组，行优先），UI 层再把
 * 脏矩形拷进 Bitmap。编码只做 Raw / CopyRect / Hextile / ZRLE，
 * 全部按客户端固定像素格式（[PixelFormat.CLIENT_FORMAT]）解，但解码器
 * 本身接受任意 true-colour 格式，方便单测与将来改格式。
 */

/** 字节流读取抽象：生产走 socket，单测走 ByteArray。读不到抛 [EOFException]。 */
interface ByteReader {
    fun readByte(): Int
    fun readFully(buffer: ByteArray, offset: Int, length: Int)

    fun readU16(): Int = (readByte() shl 8) or readByte()

    fun readU32(): Int =
        (readByte() shl 24) or (readByte() shl 16) or (readByte() shl 8) or readByte()

    fun skipFully(length: Int) {
        val scratch = ByteArray(minOf(length, 8192))
        var remaining = length
        while (remaining > 0) {
            val chunk = minOf(remaining, scratch.size)
            readFully(scratch, 0, chunk)
            remaining -= chunk
        }
    }
}

/** [ByteReader] 的 ByteArray 实现（单测与 ZRLE 解压后数据共用）。 */
class ByteArrayReader(
    private val bytes: ByteArray,
    private var pos: Int = 0,
) : ByteReader {
    override fun readByte(): Int {
        if (pos >= bytes.size) throw EOFException("数据不足")
        return bytes[pos++].toInt() and 0xFF
    }

    override fun readFully(buffer: ByteArray, offset: Int, length: Int) {
        if (pos + length > bytes.size) throw EOFException("数据不足")
        bytes.copyInto(buffer, offset, pos, pos + length)
        pos += length
    }
}

/** 一块待更新的矩形（帧缓冲坐标）。 */
data class Rect(val x: Int, val y: Int, val width: Int, val height: Int) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height

    /**
     * 与 [boundsWidth]x[boundsHeight] 画布取交集，完全在外或退化返回 null。
     * 分辨率切换瞬间旧尺寸脏区可能越界，Bitmap.setPixels 越界直接抛
     * 异常崩 App（issue #4），拷像素前必须先钳到画布内。
     */
    fun intersect(boundsWidth: Int, boundsHeight: Int): Rect? {
        val left = maxOf(x, 0)
        val top = maxOf(y, 0)
        val r = minOf(right, boundsWidth)
        val b = minOf(bottom, boundsHeight)
        if (r <= left || b <= top) return null
        return Rect(left, top, r - left, b - top)
    }
}

/**
 * 脏矩形合并（阶段 3）：先把每块裁剪到帧缓冲内并丢掉空矩形，
 * 再把相交或紧贴的矩形反复合并成外接矩形，直到不再变化。
 *
 * 一帧里常有多个互相重叠的小脏区（光标 + 文字 + 窗口），逐块 setPixels
 * 会重复拷同一片像素；合并后每块只拷一次。脏区数量通常只有个位数，
 * 迭代式 O(n²) 足够快。
 */
fun mergeDirtyRects(rects: List<Rect>, width: Int, height: Int): List<Rect> {
    if (width <= 0 || height <= 0) return emptyList()
    val current = ArrayList<Rect>(rects.size)
    for (r in rects) {
        val x0 = r.x.coerceIn(0, width)
        val y0 = r.y.coerceIn(0, height)
        val x1 = r.right.coerceIn(0, width)
        val y1 = r.bottom.coerceIn(0, height)
        if (x1 > x0 && y1 > y0) current.add(Rect(x0, y0, x1 - x0, y1 - y0))
    }
    var merged = true
    while (merged) {
        merged = false
        outer@ for (i in current.indices) {
            for (j in i + 1 until current.size) {
                val a = current[i]
                val b = current[j]
                val overlapX = a.x <= b.right && b.x <= a.right
                val overlapY = a.y <= b.bottom && b.y <= a.bottom
                if (overlapX && overlapY) {
                    val x0 = minOf(a.x, b.x)
                    val y0 = minOf(a.y, b.y)
                    val x1 = maxOf(a.right, b.right)
                    val y1 = maxOf(a.bottom, b.bottom)
                    current[i] = Rect(x0, y0, x1 - x0, y1 - y0)
                    current.removeAt(j)
                    merged = true
                    break@outer
                }
            }
        }
    }
    return current
}

/** 这批脏区是否已覆盖整块帧缓冲（改尺寸后「补齐到换新」的判据）。 */
fun coversFully(rects: List<Rect>, width: Int, height: Int): Boolean {
    if (width <= 0 || height <= 0) return false
    return rects.any { it.x <= 0 && it.y <= 0 && it.right >= width && it.bottom >= height }
}

/** 客户机帧缓冲：ARGB 像素数组。尺寸变化时整体重建（内容由全量更新补齐）。 */
class FrameBuffer(width: Int, height: Int) {
    var width: Int = width
        private set
    var height: Int = height
        private set
    var pixels: IntArray = IntArray(width * height) { OPAQUE_BLACK }
        private set

    fun resize(newWidth: Int, newHeight: Int) {
        if (newWidth == width && newHeight == height) return
        width = newWidth
        height = newHeight
        pixels = IntArray(newWidth * newHeight) { OPAQUE_BLACK }
    }

    fun fillRect(rect: Rect, argb: Int) {
        val clipped = clip(rect) ?: return
        for (row in clipped.y until clipped.bottom) {
            pixels.fill(argb, row * width + clipped.x, row * width + clipped.right)
        }
    }

    fun setPixel(x: Int, y: Int, argb: Int) {
        if (x in 0 until width && y in 0 until height) {
            pixels[y * width + x] = argb
        }
    }

    /** 把矩形钳制到帧缓冲范围内；完全在外或空矩形返回 null。 */
    fun clip(rect: Rect): Rect? {
        val x0 = maxOf(rect.x, 0)
        val y0 = maxOf(rect.y, 0)
        val x1 = minOf(rect.right, width)
        val y1 = minOf(rect.bottom, height)
        if (x1 <= x0 || y1 <= y0) return null
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }

    companion object {
        const val OPAQUE_BLACK: Int = 0xFF000000.toInt()
    }
}

/**
 * 编码解码器集合。ZRLE 的 zlib 流跨矩形连续，所以解码器是有状态的，
 * 一条连接一个实例；重连必须新建（旧流作废）。
 */
class RfbDecoders(private val format: PixelFormat = PixelFormat.CLIENT_FORMAT) {

    private val inflater = Inflater()
    private var inflateBuffer = ByteArray(64 * 1024)
    private var inflatePos = 0
    private var inflateLen = 0

    // ZRLE 是跨矩形的连续 zlib 流：每块长度前缀只是分段投喂，
    // 上一块没被 inflater 消费完的字节必须留给下一块，不能 setInput 覆盖。
    private val pendingChunks = ArrayDeque<ByteArray>()

    /** 按编码解一个矩形到 [fb]。DesktopSize 伪编码由调用方处理，不进这里。 */
    fun decode(reader: ByteReader, fb: FrameBuffer, rect: Rect, encoding: Int) {
        // 畸形矩形拒绝：负尺寸/溢出尺寸不许进解码器（行缓冲按宽分配）。
        if (rect.width < 0 || rect.height < 0 ||
            rect.width > MAX_RECT_DIMENSION || rect.height > MAX_RECT_DIMENSION
        ) {
            throw RfbException("矩形尺寸异常：${rect.width}x${rect.height}")
        }
        when (encoding) {
            Rfb.ENCODING_RAW -> decodeRaw(reader, fb, rect)
            Rfb.ENCODING_COPY_RECT -> decodeCopyRect(reader, fb, rect)
            Rfb.ENCODING_HEXTILE -> decodeHextile(reader, fb, rect)
            Rfb.ENCODING_ZRLE -> decodeZrle(reader, fb, rect)
            else -> throw RfbException("服务端用了不支持的编码：$encoding")
        }
    }

    fun close() {
        inflater.end()
    }

    // ---- Raw ----

    private fun decodeRaw(reader: ByteReader, fb: FrameBuffer, rect: Rect) {
        val bpp = format.bytesPerPixel
        val rowBytes = ByteArray(rect.width * bpp)
        for (row in 0 until rect.height) {
            reader.readFully(rowBytes, 0, rowBytes.size)
            val y = rect.y + row
            if (y !in 0 until fb.height) continue
            var offset = 0
            val base = y * fb.width
            for (col in 0 until rect.width) {
                val x = rect.x + col
                if (x in 0 until fb.width) {
                    fb.pixels[base + x] = format.pixelToArgb(rowBytes, offset, bpp)
                }
                offset += bpp
            }
        }
    }

    // ---- CopyRect ----

    private fun decodeCopyRect(reader: ByteReader, fb: FrameBuffer, rect: Rect) {
        val srcX = reader.readU16()
        val srcY = reader.readU16()
        // 源/目标都钳制到帧缓冲内；偏移量保持一致，越界部分直接丢弃。
        val dx = rect.x - srcX
        val dy = rect.y - srcY
        val src = fb.clip(Rect(srcX, srcY, rect.width, rect.height)) ?: return
        val dst = fb.clip(Rect(src.x + dx, src.y + dy, src.width, src.height)) ?: return
        // 目标被钳制时源要同步收缩，保持一一对应。
        val shiftX = dst.x - (src.x + dx)
        val shiftY = dst.y - (src.y + dy)
        val w = minOf(src.width - shiftX, dst.width)
        val h = minOf(src.height - shiftY, dst.height)
        if (w <= 0 || h <= 0) return
        val fromX = src.x + shiftX
        val fromY = src.y + shiftY
        // arraycopy 对重叠区按临时拷贝语义处理，行内安全；行序按方向选，
        // 避免源行被先写的目标行覆盖。
        val rows = if (dst.y > fromY) (h - 1 downTo 0) else (0 until h)
        for (row in rows) {
            System.arraycopy(
                fb.pixels, (fromY + row) * fb.width + fromX,
                fb.pixels, (dst.y + row) * fb.width + dst.x,
                w,
            )
        }
    }

    // ---- Hextile ----

    private fun decodeHextile(reader: ByteReader, fb: FrameBuffer, rect: Rect) {
        val bpp = format.bytesPerPixel
        val pixelBytes = ByteArray(bpp)
        var background = FrameBuffer.OPAQUE_BLACK
        var foreground = FrameBuffer.OPAQUE_BLACK
        var ty = rect.y
        while (ty < rect.bottom) {
            val tileHeight = minOf(16, rect.bottom - ty)
            var tx = rect.x
            while (tx < rect.right) {
                val tileWidth = minOf(16, rect.right - tx)
                val subencoding = reader.readByte()
                if (subencoding and HEXTILE_RAW != 0) {
                    // Raw 瓦片：逐像素，bg/fg 状态不更新（规范 §7.7.4）。
                    val rowBytes = ByteArray(tileWidth * bpp)
                    for (row in 0 until tileHeight) {
                        reader.readFully(rowBytes, 0, rowBytes.size)
                        val y = ty + row
                        if (y !in 0 until fb.height) continue
                        var offset = 0
                        val base = y * fb.width
                        for (col in 0 until tileWidth) {
                            val x = tx + col
                            if (x in 0 until fb.width) {
                                fb.pixels[base + x] =
                                    format.pixelToArgb(rowBytes, offset, bpp)
                            }
                            offset += bpp
                        }
                    }
                } else {
                    if (subencoding and HEXTILE_BG_SPECIFIED != 0) {
                        reader.readFully(pixelBytes, 0, bpp)
                        background = format.pixelToArgb(pixelBytes, 0, bpp)
                    }
                    if (subencoding and HEXTILE_FG_SPECIFIED != 0) {
                        reader.readFully(pixelBytes, 0, bpp)
                        foreground = format.pixelToArgb(pixelBytes, 0, bpp)
                    }
                    fb.fillRect(Rect(tx, ty, tileWidth, tileHeight), background)
                    if (subencoding and HEXTILE_ANY_SUBRECTS != 0) {
                        val count = reader.readByte()
                        val coloured = subencoding and HEXTILE_SUBRECTS_COLOURED != 0
                        repeat(count) {
                            val colour = if (coloured) {
                                reader.readFully(pixelBytes, 0, bpp)
                                format.pixelToArgb(pixelBytes, 0, bpp)
                            } else {
                                foreground
                            }
                            val xy = reader.readByte()
                            val wh = reader.readByte()
                            val subX = tx + (xy ushr 4)
                            val subY = ty + (xy and 0x0F)
                            val subW = (wh ushr 4) + 1
                            val subH = (wh and 0x0F) + 1
                            fb.fillRect(Rect(subX, subY, subW, subH), colour)
                        }
                    }
                }
                tx += tileWidth
            }
            ty += tileHeight
        }
    }

    // ---- ZRLE ----

    private fun decodeZrle(reader: ByteReader, fb: FrameBuffer, rect: Rect) {
        val length = reader.readU32()
        // 长度字段先限幅再分配：畸形/恶意长度不许直接变成大数组（OOM）。
        // 上限按最大帧缓冲估：8192x8192 原始像素 256MiB，压缩后只会更小，
        // 64MiB 对单矩形 ZRLE 绰绰有余。
        if (length < 0 || length > MAX_ZRLE_CHUNK) {
            throw RfbException("ZRLE 数据长度异常：$length")
        }
        val compressed = ByteArray(length)
        reader.readFully(compressed, 0, length)
        if (length > 0) pendingChunks.addLast(compressed)
        val stream = InflaterReader()
        var ty = rect.y
        while (ty < rect.bottom) {
            val tileHeight = minOf(64, rect.bottom - ty)
            var tx = rect.x
            while (tx < rect.right) {
                val tileWidth = minOf(64, rect.right - tx)
                decodeZrleTile(stream, fb, tx, ty, tileWidth, tileHeight)
                tx += tileWidth
            }
            ty += tileHeight
        }
    }

    private fun decodeZrleTile(
        stream: ByteReader,
        fb: FrameBuffer,
        tx: Int,
        ty: Int,
        tileWidth: Int,
        tileHeight: Int,
    ) {
        val cpixel = format.cpixelBytes
        val pixelBytes = ByteArray(cpixel)
        fun readCpixel(): Int {
            stream.readFully(pixelBytes, 0, cpixel)
            return format.pixelToArgb(pixelBytes, 0, cpixel)
        }
        val subencoding = stream.readByte()
        when {
            subencoding == 0 -> {
                // Raw 瓦片
                val rowBytes = ByteArray(tileWidth * cpixel)
                for (row in 0 until tileHeight) {
                    stream.readFully(rowBytes, 0, rowBytes.size)
                    val y = ty + row
                    if (y !in 0 until fb.height) continue
                    var offset = 0
                    val base = y * fb.width
                    for (col in 0 until tileWidth) {
                        val x = tx + col
                        if (x in 0 until fb.width) {
                            fb.pixels[base + x] =
                                format.pixelToArgb(rowBytes, offset, cpixel)
                        }
                        offset += cpixel
                    }
                }
            }
            subencoding == 1 -> {
                fb.fillRect(Rect(tx, ty, tileWidth, tileHeight), readCpixel())
            }
            subencoding in 2..16 -> {
                // 打包调色板：每像素 1/2/4 bit，每行字节对齐。
                val palette = IntArray(subencoding) { readCpixel() }
                val bitsPerPixel = when {
                    subencoding == 2 -> 1
                    subencoding <= 4 -> 2
                    else -> 4
                }
                val pixelsPerByte = 8 / bitsPerPixel
                val rowByteCount = (tileWidth + pixelsPerByte - 1) / pixelsPerByte
                val rowBytes = ByteArray(rowByteCount)
                val mask = (1 shl bitsPerPixel) - 1
                for (row in 0 until tileHeight) {
                    stream.readFully(rowBytes, 0, rowByteCount)
                    val y = ty + row
                    if (y !in 0 until fb.height) continue
                    val base = y * fb.width
                    for (col in 0 until tileWidth) {
                        val byte = rowBytes[col / pixelsPerByte].toInt() and 0xFF
                        val shift = 8 - bitsPerPixel * (col % pixelsPerByte + 1)
                        val index = (byte ushr shift) and mask
                        val x = tx + col
                        if (x in 0 until fb.width && index < palette.size) {
                            fb.pixels[base + x] = palette[index]
                        }
                    }
                }
            }
            subencoding == 128 -> {
                // 纯 RLE：CPIXEL + 长度（字节和 + 1，255 表示继续）
                var remaining = tileWidth * tileHeight
                var px = tx
                var py = ty
                while (remaining > 0) {
                    val colour = readCpixel()
                    var runLength = 1
                    var b: Int
                    do {
                        b = stream.readByte()
                        runLength += b
                    } while (b == 255)
                    repeat(minOf(runLength, remaining)) {
                        fb.setPixel(px, py, colour)
                        px++
                        if (px >= tx + tileWidth) {
                            px = tx
                            py++
                        }
                    }
                    remaining -= runLength
                }
            }
            subencoding in 129..255 -> {
                // 调色板 RLE：索引字节高位为 1 时后跟长度。
                val palette = IntArray(subencoding - 128) { readCpixel() }
                var remaining = tileWidth * tileHeight
                var px = tx
                var py = ty
                while (remaining > 0) {
                    val indexByte = stream.readByte()
                    val index = indexByte and 0x7F
                    var runLength = 1
                    if (indexByte and 0x80 != 0) {
                        var b: Int
                        do {
                            b = stream.readByte()
                            runLength += b
                        } while (b == 255)
                    }
                    val colour = if (index < palette.size) palette[index]
                    else FrameBuffer.OPAQUE_BLACK
                    repeat(minOf(runLength, remaining)) {
                        fb.setPixel(px, py, colour)
                        px++
                        if (px >= tx + tileWidth) {
                            px = tx
                            py++
                        }
                    }
                    remaining -= runLength
                }
            }
            else -> throw RfbException("ZRLE 子编码不支持：$subencoding")
        }
    }

    /** 从持续 zlib 流里拉解压字节的 [ByteReader]。 */
    private inner class InflaterReader : ByteReader {
        override fun readByte(): Int {
            ensure(1)
            return inflateBuffer[inflatePos++].toInt() and 0xFF
        }

        override fun readFully(buffer: ByteArray, offset: Int, length: Int) {
            var done = 0
            while (done < length) {
                ensure(1)
                val chunk = minOf(length - done, inflateLen - inflatePos)
                inflateBuffer.copyInto(buffer, offset + done, inflatePos, inflatePos + chunk)
                inflatePos += chunk
                done += chunk
            }
        }

        private fun ensure(minAvailable: Int) {
            while (inflateLen - inflatePos < minAvailable) {
                if (inflatePos > 0) {
                    // 把未消费的尾巴挪到缓冲头，给 inflate 腾地方。
                    inflateBuffer.copyInto(
                        inflateBuffer, 0, inflatePos, inflateLen,
                    )
                    inflateLen -= inflatePos
                    inflatePos = 0
                }
                if (inflateLen == inflateBuffer.size) {
                    inflateBuffer = inflateBuffer.copyOf(inflateBuffer.size * 2)
                }
                if (inflater.needsInput()) {
                    val chunk = pendingChunks.removeFirstOrNull()
                        ?: throw EOFException("ZRLE 数据不足")
                    inflater.setInput(chunk)
                }
                val produced = try {
                    inflater.inflate(
                        inflateBuffer, inflateLen, inflateBuffer.size - inflateLen,
                    )
                } catch (e: Exception) {
                    throw RfbException("ZRLE 解压失败：${e.message}")
                }
                if (produced == 0 && !inflater.needsInput()) {
                    throw EOFException("ZRLE 数据不足")
                }
                inflateLen += produced
            }
        }
    }

    private companion object {
        const val MAX_ZRLE_CHUNK = 64 * 1024 * 1024
        const val MAX_RECT_DIMENSION = 8192
        const val HEXTILE_RAW = 1
        const val HEXTILE_BG_SPECIFIED = 2
        const val HEXTILE_FG_SPECIFIED = 4
        const val HEXTILE_ANY_SUBRECTS = 8
        const val HEXTILE_SUBRECTS_COLOURED = 16
    }
}
