package dev.pocketvm.runtime

import java.io.File

/**
 * 探测结论的身份键（借 iDroid v0.11 缓存纪律：缓存带身份、失败也缓存）。
 * 任一字段变化（换机、系统更新、内核变化）即身份不符，缓存作废重探——
 * 负缓存最怕把已修复的路径永久关掉，身份键就是失效机制。
 */
data class ProbeIdentity(
    val soc: String,
    val buildFingerprint: String,
    val kernelRelease: String,
) {
    fun encode(): String = listOf(soc, buildFingerprint, kernelRelease)
        .joinToString("|") { it.replace("|", "/").replace("\n", " ") }

    companion object {
        fun decode(text: String): ProbeIdentity? {
            val parts = text.split("|")
            if (parts.size != 3 || parts.any { it.isBlank() }) return null
            return ProbeIdentity(parts[0], parts[1], parts[2])
        }
    }
}

/**
 * 能力探测负缓存：只缓存「明确不可用」的结论（ABSENT /
 * PRESENT_BUT_DENIED），可用与无结论不缓存——可用要每次实测确认，
 * 无结论缓存下来会把偶发失败固化。文件格式两行：身份、结论名；
 * 畸形内容一律当无缓存（拒绝并重探，不猜）。
 */
object ProbeVerdictCache {

    fun encode(identity: ProbeIdentity, verdict: AccelerationVerdict): String? {
        if (verdict == AccelerationVerdict.AVAILABLE) return null
        return identity.encode() + "\n" + verdict.name + "\n"
    }

    fun decode(text: String, current: ProbeIdentity): AccelerationVerdict? {
        val lines = text.trim().lines()
        if (lines.size != 2) return null
        val identity = ProbeIdentity.decode(lines[0]) ?: return null
        if (identity != current) return null
        val verdict = runCatching { AccelerationVerdict.valueOf(lines[1].trim()) }.getOrNull()
            ?: return null
        // 缓存里出现 AVAILABLE 说明文件被改过或旧格式，拒绝。
        if (verdict == AccelerationVerdict.AVAILABLE) return null
        return verdict
    }

    fun read(file: File, current: ProbeIdentity): AccelerationVerdict? =
        runCatching { decode(file.readText(), current) }.getOrNull()

    /** 写缓存；可用结论不写（返回 false），写失败静默（缓存不是功能）。 */
    fun write(file: File, identity: ProbeIdentity, verdict: AccelerationVerdict): Boolean {
        val text = encode(identity, verdict) ?: return false
        return runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text)
            true
        }.getOrDefault(false)
    }

    fun clear(file: File) {
        runCatching { file.delete() }
    }
}
