package dev.pocketvm.storage

import java.io.File
import java.io.FileOutputStream

/**
 * 事务式暂存 → 校验 → 原子发布（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * 半成品不许被当正式文件打开：内容先写 staging 文件，校验通过才 rename
 * 发布；校验失败或中断时正式文件保持原样，staging 由调用方清理或留待
 * LogCleanup 扫。发布时旧版先挪到 .bak，rename 失败回滚旧版。
 */
object AtomicPublish {

    /**
     * 把 [staging] 校验后原子发布为 [target]。
     * @param validate 按消费方规则预检 staging（如大小、魔数、JSON 可解析）；
     *   返回 false 或抛错都不发布。
     * @return true 发布成功；false 校验未过或发布失败（target 未被破坏）。
     */
    fun publish(staging: File, target: File, validate: (File) -> Boolean): Boolean {
        if (!staging.isFile) return false
        val ok = runCatching { validate(staging) }.getOrDefault(false)
        if (!ok) return false
        target.parentFile?.mkdirs()
        // 发布前 fsync staging，宿主 panic 后不留零填充的「版本戳完好」文件。
        runCatching { FileOutputStream(staging, true).use { it.fd.sync() } }
        val backup = File(target.parentFile, target.name + ".bak")
        val hadTarget = target.exists()
        if (hadTarget) {
            backup.delete()
            if (!target.renameTo(backup)) return false
        }
        if (!staging.renameTo(target)) {
            if (hadTarget) backup.renameTo(target)
            return false
        }
        backup.delete()
        return true
    }

    /** staging 文件名：同目录、带 .part 后缀，LogCleanup 已会扫过期 .part。 */
    fun stagingFor(target: File): File =
        File(target.parentFile, "${target.name}.${System.nanoTime()}.part")

    /**
     * 派生缓存自愈：读得出且校验过就用；损坏/缺失静默重建并回写，
     * 不把派生状态损坏报成用户错误。重建产物同样走原子发布。
     */
    fun <T> readOrRebuild(
        cache: File,
        parse: (String) -> T?,
        rebuild: () -> Pair<String, T>,
    ): T {
        if (cache.isFile) {
            val parsed = runCatching { parse(cache.readText()) }.getOrNull()
            if (parsed != null) return parsed
        }
        val (text, value) = rebuild()
        runCatching {
            cache.parentFile?.mkdirs()
            val staging = stagingFor(cache)
            staging.writeText(text)
            if (!publish(staging, cache) { parse(it.readText()) != null }) staging.delete()
        }
        return value
    }
}
