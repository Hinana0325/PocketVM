package dev.pocketvm.runtime.vnc

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * RFB 3.8 协议层（纯函数，无 Android 依赖，可 JVM 单测）。
 *
 * 自研 MIT 实现，只对接自家 QEMU 的 127.0.0.1 VNC（见 docs/vnc-builtin-plan.md）：
 * 安全类型只做 None + VNC Authentication，编码只做 ZRLE/Hextile/CopyRect/Raw
 * + DesktopSize 伪编码。不引第三方 VNC 库（GPL 冲突）。
 *
 * 像素格式固定请求 32bpp / depth 24 / 小端 / R<<16 G<<8 B<<0，
 * 线上像素小端序列化为 [B, G, R, X]，ZRLE 的 CPIXEL 为 [B, G, R] 三字节，
 * 与 Android Bitmap ARGB_8888 的 Int 布局（0xAARRGGBB）只差 alpha 通道。
 */
object Rfb {
    const val PROTOCOL_VERSION = "RFB 003.008\n"

    // 安全类型
    const val SECURITY_NONE = 1
    const val SECURITY_VNC_AUTH = 2

    // 编码
    const val ENCODING_RAW = 0
    const val ENCODING_COPY_RECT = 1
    const val ENCODING_HEXTILE = 5
    const val ENCODING_ZRLE = 16
    const val ENCODING_DESKTOP_SIZE = -223

    /** 客户端声明支持的编码，顺序即偏好顺序。 */
    val SUPPORTED_ENCODINGS = intArrayOf(
        ENCODING_ZRLE,
        ENCODING_HEXTILE,
        ENCODING_COPY_RECT,
        ENCODING_RAW,
        ENCODING_DESKTOP_SIZE,
    )

    // 客户端消息类型
    const val MSG_SET_PIXEL_FORMAT = 0
    const val MSG_SET_ENCODINGS = 2
    const val MSG_FRAMEBUFFER_UPDATE_REQUEST = 3
    const val MSG_KEY_EVENT = 4
    const val MSG_POINTER_EVENT = 5
    const val MSG_CLIENT_CUT_TEXT = 6

    // 服务端消息类型
    const val MSG_FRAMEBUFFER_UPDATE = 0
    const val MSG_SET_COLOUR_MAP_ENTRIES = 1
    const val MSG_BELL = 2
    const val MSG_SERVER_CUT_TEXT = 3

    // 指针按钮位
    const val BUTTON_LEFT = 1
    const val BUTTON_MIDDLE = 2
    const val BUTTON_RIGHT = 4
    const val BUTTON_WHEEL_UP = 8
    const val BUTTON_WHEEL_DOWN = 16

    // 常用 keysym（X11）
    const val KEYSYM_BACKSPACE = 0xFF08
    const val KEYSYM_TAB = 0xFF09
    const val KEYSYM_RETURN = 0xFF0D
    const val KEYSYM_ESCAPE = 0xFF1B
    const val KEYSYM_HOME = 0xFF50
    const val KEYSYM_LEFT = 0xFF51
    const val KEYSYM_UP = 0xFF52
    const val KEYSYM_RIGHT = 0xFF53
    const val KEYSYM_DOWN = 0xFF54
    const val KEYSYM_PAGE_UP = 0xFF55
    const val KEYSYM_PAGE_DOWN = 0xFF56
    const val KEYSYM_END = 0xFF57
    const val KEYSYM_INSERT = 0xFF63
    const val KEYSYM_F1 = 0xFFBE
    const val KEYSYM_SHIFT_L = 0xFFE1
    const val KEYSYM_CONTROL_L = 0xFFE3
    const val KEYSYM_ALT_L = 0xFFE9
    const val KEYSYM_SUPER_L = 0xFFEB
    const val KEYSYM_DELETE = 0xFFFF

    /** 单次剪贴板文本字节上限（ClientCutText / ServerCutText 共用，畸形输入拒绝）。 */
    const val MAX_CUT_TEXT_BYTES = 64 * 1024
}

/** RFB PixelFormat（16 字节）。 */
data class PixelFormat(
    val bitsPerPixel: Int,
    val depth: Int,
    val bigEndian: Boolean,
    val trueColour: Boolean,
    val redMax: Int,
    val greenMax: Int,
    val blueMax: Int,
    val redShift: Int,
    val greenShift: Int,
    val blueShift: Int,
) {
    val bytesPerPixel: Int get() = bitsPerPixel / 8

    /**
     * ZRLE 的 CPIXEL 字节数：32bpp 且 depth<=24 且 RGB 位全落在最低或最高
     * 三字节内时为 3，否则等于 bytesPerPixel（RFB 规范 §7.7.6）。
     */
    val cpixelBytes: Int
        get() {
            if (bitsPerPixel != 32 || depth > 24) return bytesPerPixel
            val lowMask = 0x00FFFFFF
            val highMask = 0xFF000000.toInt()
            val rgbMask = (redMax shl redShift) or (greenMax shl greenShift) or
                (blueMax shl blueShift)
            return if (rgbMask and lowMask.inv() == 0 || rgbMask and highMask.inv() == 0) {
                3
            } else {
                bytesPerPixel
            }
        }

    fun toBytes(): ByteArray {
        val out = ByteArray(16)
        out[0] = bitsPerPixel.toByte()
        out[1] = depth.toByte()
        out[2] = if (bigEndian) 1 else 0
        out[3] = if (trueColour) 1 else 0
        putU16(out, 4, redMax)
        putU16(out, 6, greenMax)
        putU16(out, 8, blueMax)
        out[10] = redShift.toByte()
        out[11] = greenShift.toByte()
        out[12] = blueShift.toByte()
        // 13..15 padding
        return out
    }

    /**
     * 把线上像素（[bytes] 中 [offset] 起，长度 = bytesPerPixel 或 ZRLE 的
     * cpixelBytes）解成 ARGB Int（alpha 恒 0xFF）。
     *
     * CPIXEL=3 时三字节是像素值的最低（或最高）三字节，按本格式的端序排列：
     * 小端 + RGB 在低三字节时线序为 [B,G,R]；大端 + RGB 在高三字节时为
     * [R,G,B]。本客户端固定请求前一种，这里按规范把四种组合都处理对，
     * 免得将来改格式时静默错色。
     */
    fun pixelToArgb(bytes: ByteArray, offset: Int, length: Int): Int {
        var value = 0
        if (length == 3 && bytesPerPixel == 4) {
            // 还原成完整 32 位像素值再抽通道。
            val rgbInLowBytes = ((redMax shl redShift) or (greenMax shl greenShift) or
                (blueMax shl blueShift)) and 0xFF000000.toInt() == 0
            value = if (bigEndian) {
                val top = (bytes[offset].toInt() and 0xFF shl 16) or
                    (bytes[offset + 1].toInt() and 0xFF shl 8) or
                    (bytes[offset + 2].toInt() and 0xFF)
                if (rgbInLowBytes) top else top shl 8
            } else {
                val low = (bytes[offset].toInt() and 0xFF) or
                    (bytes[offset + 1].toInt() and 0xFF shl 8) or
                    (bytes[offset + 2].toInt() and 0xFF shl 16)
                if (rgbInLowBytes) low else low shl 8
            }
        } else if (bigEndian) {
            for (i in 0 until length) {
                value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF)
            }
        } else {
            for (i in length - 1 downTo 0) {
                value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF)
            }
        }
        val r = scaleChannel((value ushr redShift) and redMax, redMax)
        val g = scaleChannel((value ushr greenShift) and greenMax, greenMax)
        val b = scaleChannel((value ushr blueShift) and blueMax, blueMax)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun scaleChannel(v: Int, max: Int): Int =
        if (max == 255) v else if (max == 0) 0 else v * 255 / max

    companion object {
        /** 本客户端固定请求的格式：32bpp depth24 小端，线序 [B,G,R,X]。 */
        val CLIENT_FORMAT = PixelFormat(
            bitsPerPixel = 32,
            depth = 24,
            bigEndian = false,
            trueColour = true,
            redMax = 255,
            greenMax = 255,
            blueMax = 255,
            redShift = 16,
            greenShift = 8,
            blueShift = 0,
        )

        fun fromBytes(bytes: ByteArray, offset: Int): PixelFormat = PixelFormat(
            bitsPerPixel = bytes[offset].toInt() and 0xFF,
            depth = bytes[offset + 1].toInt() and 0xFF,
            bigEndian = bytes[offset + 2].toInt() != 0,
            trueColour = bytes[offset + 3].toInt() != 0,
            redMax = getU16(bytes, offset + 4),
            greenMax = getU16(bytes, offset + 6),
            blueMax = getU16(bytes, offset + 8),
            redShift = bytes[offset + 10].toInt() and 0xFF,
            greenShift = bytes[offset + 11].toInt() and 0xFF,
            blueShift = bytes[offset + 12].toInt() and 0xFF,
        )
    }
}

internal fun putU16(out: ByteArray, offset: Int, value: Int) {
    out[offset] = (value ushr 8).toByte()
    out[offset + 1] = value.toByte()
}

internal fun putU32(out: ByteArray, offset: Int, value: Int) {
    out[offset] = (value ushr 24).toByte()
    out[offset + 1] = (value ushr 16).toByte()
    out[offset + 2] = (value ushr 8).toByte()
    out[offset + 3] = value.toByte()
}

internal fun getU16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

internal fun getU32(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

/** 协议错误（握手失败、服务端发了不支持的东西等），消息直接给用户看。 */
class RfbException(message: String) : Exception(message)

/** 解析服务端 12 字节协议版本串，如 "RFB 003.008\n"。返回 (major, minor)。 */
fun parseProtocolVersion(bytes: ByteArray): Pair<Int, Int> {
    if (bytes.size < 12) throw RfbException("服务端协议版本不完整")
    val text = String(bytes, 0, 12, Charsets.US_ASCII)
    val match = Regex("""RFB (\d{3})\.(\d{3})\n""").matchEntire(text)
        ?: throw RfbException("不是 RFB 服务端：${text.trim()}")
    return match.groupValues[1].toInt() to match.groupValues[2].toInt()
}

/**
 * 从服务端提供的安全类型里选一个：
 * - 有密码且服务端提供 VNC Authentication → 用密码（QEMU password=on 时
 *   只提供这一种）；
 * - 否则提供 None → 用 None（本机回环，QEMU 默认无密码）；
 * - 只提供 VNC Authentication 但本地没配密码 → 报错让用户去配；
 * - 其余组合不支持。
 */
fun chooseSecurityType(offered: IntArray, hasPassword: Boolean): Int {
    if (hasPassword && Rfb.SECURITY_VNC_AUTH in offered) return Rfb.SECURITY_VNC_AUTH
    if (Rfb.SECURITY_NONE in offered) return Rfb.SECURITY_NONE
    if (Rfb.SECURITY_VNC_AUTH in offered) {
        throw RfbException("VNC 需要密码，但这台虚拟机没有配置 VNC 密码")
    }
    throw RfbException("服务端安全类型不支持：${offered.joinToString()}")
}

/**
 * VNC Authentication 应答：密码截断/补零到 8 字节，每字节位序翻转后作
 * DES 密钥，ECB 加密 16 字节挑战（RFB 规范 §7.2.2）。弱加密，只在本机
 * 回环用，与现有 password 选项一致，不新增暴露面。
 */
fun vncAuthResponse(password: String, challenge: ByteArray): ByteArray {
    require(challenge.size == 16) { "VNC 挑战必须是 16 字节" }
    val key = ByteArray(8)
    val pw = password.toByteArray(Charsets.ISO_8859_1)
    for (i in 0 until minOf(8, pw.size)) {
        key[i] = reverseBits(pw[i])
    }
    val cipher = Cipher.getInstance("DES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
    return cipher.doFinal(challenge)
}

private fun reverseBits(b: Byte): Byte {
    var v = b.toInt() and 0xFF
    var r = 0
    repeat(8) {
        r = (r shl 1) or (v and 1)
        v = v ushr 1
    }
    return r.toByte()
}

/** ServerInit 解析结果（不含名字串本体之外的尾巴）。 */
data class ServerInit(
    val width: Int,
    val height: Int,
    val pixelFormat: PixelFormat,
    val name: String,
)

/** [bytes] 为 ServerInit 固定 24 字节 + 名字串。 */
fun parseServerInit(bytes: ByteArray): ServerInit {
    if (bytes.size < 24) throw RfbException("ServerInit 不完整")
    val nameLength = getU32(bytes, 20)
    if (nameLength < 0 || bytes.size < 24 + nameLength) {
        throw RfbException("ServerInit 名字长度异常：$nameLength")
    }
    return ServerInit(
        width = getU16(bytes, 0),
        height = getU16(bytes, 2),
        pixelFormat = PixelFormat.fromBytes(bytes, 4),
        name = String(bytes, 24, nameLength, Charsets.UTF_8),
    )
}

fun buildSetPixelFormat(format: PixelFormat): ByteArray {
    val out = ByteArray(20)
    out[0] = Rfb.MSG_SET_PIXEL_FORMAT.toByte()
    // 1..3 padding
    format.toBytes().copyInto(out, 4)
    return out
}

fun buildSetEncodings(encodings: IntArray): ByteArray {
    val out = ByteArray(4 + encodings.size * 4)
    out[0] = Rfb.MSG_SET_ENCODINGS.toByte()
    putU16(out, 2, encodings.size)
    encodings.forEachIndexed { i, enc -> putU32(out, 4 + i * 4, enc) }
    return out
}

fun buildFramebufferUpdateRequest(
    incremental: Boolean,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
): ByteArray {
    val out = ByteArray(10)
    out[0] = Rfb.MSG_FRAMEBUFFER_UPDATE_REQUEST.toByte()
    out[1] = if (incremental) 1 else 0
    putU16(out, 2, x)
    putU16(out, 4, y)
    putU16(out, 6, width)
    putU16(out, 8, height)
    return out
}

fun buildPointerEvent(buttonMask: Int, x: Int, y: Int): ByteArray {
    val out = ByteArray(6)
    out[0] = Rfb.MSG_POINTER_EVENT.toByte()
    out[1] = buttonMask.toByte()
    putU16(out, 2, x.coerceIn(0, 0xFFFF))
    putU16(out, 4, y.coerceIn(0, 0xFFFF))
    return out
}

fun buildKeyEvent(down: Boolean, keysym: Int): ByteArray {
    val out = ByteArray(8)
    out[0] = Rfb.MSG_KEY_EVENT.toByte()
    out[1] = if (down) 1 else 0
    putU32(out, 4, keysym)
    return out
}

/** 一次按键（按下+抬起）的完整字节序列；带 Shift 的字符含修饰键包裹。 */
fun buildKeyTap(keysyms: List<Int>): ByteArray {
    val out = ByteArray(keysyms.size * 16)
    var offset = 0
    for (keysym in keysyms) {
        buildKeyEvent(true, keysym).copyInto(out, offset)
        offset += 8
    }
    for (keysym in keysyms.asReversed()) {
        buildKeyEvent(false, keysym).copyInto(out, offset)
        offset += 8
    }
    return out
}

/**
 * ClientCutText（客户端 → 服务端剪贴板，RFB 消息类型 6）。
 *
 * RFB 规范写 ISO 8859-1，但自家 QEMU 与主流实现走 UTF-8，这里统一 UTF-8；
 * 超过 [Rfb.MAX_CUT_TEXT_BYTES] 按 UTF-8 字符边界截断，不切断多字节字符。
 * 默认关闭剪贴板同步，只在用户打开开关后由 UI 调用。
 */
fun buildClientCutText(text: String): ByteArray {
    val body = truncateUtf8(text, Rfb.MAX_CUT_TEXT_BYTES)
    val out = ByteArray(8 + body.size)
    out[0] = Rfb.MSG_CLIENT_CUT_TEXT.toByte()
    // 1..3 padding
    putU32(out, 4, body.size)
    body.copyInto(out, 8)
    return out
}

/** 按 UTF-8 字节上限截断字符串，只在完整码点边界截断。 */
fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
    if (maxBytes <= 0 || text.isEmpty()) return ByteArray(0)
    val out = java.io.ByteArrayOutputStream(minOf(maxBytes, text.length))
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val encoded = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
        if (out.size() + encoded.size > maxBytes) break
        out.write(encoded)
        i += Character.charCount(cp)
    }
    return out.toByteArray()
}

/**
 * 字符 → keysym 序列（按下顺序）。ASCII 可打印字符直映射，Shift 字符
 * （大写字母与 !@# 等）发 Shift_L + 基础键；控制字符单独映射；非 ASCII
 * 用 X11 Unicode keysym（0x01000000 + 码点）——QEMU 的 usb-kbd 键表大概率
 * 没有对应项会被丢弃，阶段 1 以 ASCII 为准，中文输入不在承诺内。
 */
fun keysymsForChar(ch: Char): List<Int> = when (ch) {
    '\n', '\r' -> listOf(Rfb.KEYSYM_RETURN)
    '\t' -> listOf(Rfb.KEYSYM_TAB)
    '\u0008' -> listOf(Rfb.KEYSYM_BACKSPACE)
    '\u001B' -> listOf(Rfb.KEYSYM_ESCAPE)
    ' ' -> listOf(0x20)
    in 'a'..'z', in '0'..'9' -> listOf(ch.code)
    in 'A'..'Z' -> listOf(Rfb.KEYSYM_SHIFT_L, ch.lowercaseChar().code)
    else -> SHIFTED_PUNCT[ch]?.let { listOf(Rfb.KEYSYM_SHIFT_L, it.code) }
        ?: if (ch.code in 0x21..0x7E) listOf(ch.code)
        else listOf(0x01000000 + ch.code)
}

/** 美式键盘 Shift 标点 → 基础键字符。 */
private val SHIFTED_PUNCT: Map<Char, Char> = mapOf(
    '!' to '1', '@' to '2', '#' to '3', '$' to '4', '%' to '5',
    '^' to '6', '&' to '7', '*' to '8', '(' to '9', ')' to '0',
    '_' to '-', '+' to '=', '{' to '[', '}' to ']', '|' to '\\',
    ':' to ';', '"' to '\'', '<' to ',', '>' to '.', '?' to '/',
    '~' to '`',
)

/** 等比缩放（黑边）布局：画面在容器内的缩放与偏移。 */
data class FitLayout(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
    val drawnWidth: Float,
    val drawnHeight: Float,
)

/** 客户机画面等比放进容器，居中，余量为黑边（方案 §5 定死：等比+黑边）。 */
fun fitLayout(containerWidth: Float, containerHeight: Float, fbWidth: Int, fbHeight: Int): FitLayout {
    if (containerWidth <= 0f || containerHeight <= 0f || fbWidth <= 0 || fbHeight <= 0) {
        return FitLayout(0f, 0f, 0f, 0f, 0f)
    }
    val scale = minOf(containerWidth / fbWidth, containerHeight / fbHeight)
    val drawnWidth = fbWidth * scale
    val drawnHeight = fbHeight * scale
    return FitLayout(
        scale = scale,
        offsetX = (containerWidth - drawnWidth) / 2f,
        offsetY = (containerHeight - drawnHeight) / 2f,
        drawnWidth = drawnWidth,
        drawnHeight = drawnHeight,
    )
}

/**
 * 容器坐标 → 客户机坐标（绝对定位触控）。落在黑边上时钳制到画面边缘，
 * 拖动滑出画面不丢指针。布局无效时返回 null。
 */
fun mapToGuest(
    containerX: Float,
    containerY: Float,
    layout: FitLayout,
    fbWidth: Int,
    fbHeight: Int,
): Pair<Int, Int>? {
    if (layout.scale <= 0f || fbWidth <= 0 || fbHeight <= 0) return null
    val gx = ((containerX - layout.offsetX) / layout.scale).toInt()
        .coerceIn(0, fbWidth - 1)
    val gy = ((containerY - layout.offsetY) / layout.scale).toInt()
        .coerceIn(0, fbHeight - 1)
    return gx to gy
}
