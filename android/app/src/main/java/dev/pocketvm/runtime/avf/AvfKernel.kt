package dev.pocketvm.runtime.avf

import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

class AvfAssetException(message: String) : Exception(message)

/**
 * ARM64 Linux 内核文件识别与预处理（纯 JVM 可单测）。
 *
 * crosvm/AVF 只接受**解压后的 raw ARM64 Image**（偏移 0x38 处为 "ARM\x64"
 * 魔数），发行版给的 `vmlinuz-*` 往往是 gzip 压缩的；这里识别并在启动前
 * 解压到同目录的 `kernel.raw`（带 mtime 缓存），不做无界解压。
 */
object AvfKernel {

    enum class Kind(val label: String) {
        MISSING("未导入"),
        GZIP("gzip 压缩内核（启动时自动解压）"),
        ARM64_IMAGE("ARM64 Image"),
        UNKNOWN("无法识别的文件"),
    }

    /** "ARM\x64" little-endian。 */
    const val ARM64_IMAGE_MAGIC: Long = 0x644d5241L

    fun isGzip(header: ByteArray): Boolean =
        header.size >= 2 &&
            header[0] == 0x1f.toByte() &&
            header[1] == 0x8b.toByte()

    fun isArm64ImageHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 0x3c) return false
        val magic = (bytes[0x38].toLong() and 0xff) or
            ((bytes[0x39].toLong() and 0xff) shl 8) or
            ((bytes[0x3a].toLong() and 0xff) shl 16) or
            ((bytes[0x3b].toLong() and 0xff) shl 24)
        return magic == ARM64_IMAGE_MAGIC
    }

    fun inspect(file: File): Kind {
        if (!file.isFile || file.length() == 0L) return Kind.MISSING
        val header = ByteArray(0x40)
        val read = runCatching {
            file.inputStream().use { input -> input.read(header) }
        }.getOrDefault(-1)
        if (read < 2) return Kind.UNKNOWN
        val actual = if (read < header.size) header.copyOf(read) else header
        return when {
            isGzip(actual) -> Kind.GZIP
            isArm64ImageHeader(actual) -> Kind.ARM64_IMAGE
            else -> Kind.UNKNOWN
        }
    }

    /**
     * 返回可直接交给 AVF 的 raw ARM64 Image：gzip 源解压到同目录的
     * `<name>.raw`（mtime 不旧于源文件则复用），并校验 ARM64 Image 魔数。
     */
    fun prepareRaw(file: File): File {
        if (!file.isFile || file.length() == 0L) {
            throw AvfAssetException("内核文件不存在或为空：${file.name}")
        }
        val kind = inspect(file)
        val raw = when (kind) {
            Kind.ARM64_IMAGE -> file
            Kind.GZIP -> {
                val target = File(file.parentFile, "${file.name}.raw")
                if (!target.isFile || target.lastModified() < file.lastModified()) {
                    // 解压到 .part 再改名；中途失败不留半个内核。
                    val tmp = File(file.parentFile, "${target.name}.part")
                    try {
                        GZIPInputStream(file.inputStream().buffered()).use { gz ->
                            tmp.outputStream().buffered(1 shl 20).use { out ->
                                gz.copyTo(out, 1 shl 20)
                            }
                        }
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                        target.setLastModified(file.lastModified())
                    } catch (e: IOException) {
                        runCatching { tmp.delete() }
                        throw AvfAssetException("解压内核失败：${e.message}")
                    }
                }
                target
            }
            Kind.UNKNOWN, Kind.MISSING -> throw AvfAssetException(
                "不是 ARM64 Linux 内核（既不是 raw Image，也不是 gzip 压缩的 vmlinuz）。",
            )
        }
        if (inspect(raw) != Kind.ARM64_IMAGE) {
            throw AvfAssetException("内核解压后仍不是 ARM64 Linux Image（缺少 ARM64 魔数）。")
        }
        return raw
    }
}