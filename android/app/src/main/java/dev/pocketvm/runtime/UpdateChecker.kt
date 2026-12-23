package dev.pocketvm.runtime

import java.net.HttpURLConnection
import java.net.URL

/**
 * 更新检查的网络层（docs/idroid-learnings.md 第 10 条，0.11.4 已有纯逻辑
 * [UpdateCheck]，这里补上实际请求与 UI 可消费的结果）。
 *
 * 只访问 `github.com/<repo>/releases/latest`：不携带 token、不走 API（避免
 * 共享 IP 60 次/小时限流）。手动关闭自动跳转，自己校验 Location 来源；
 * 用 ETag 条件请求，304 视为无变化、不打扰。
 */
object UpdateChecker {

    const val LATEST_URL = "https://github.com/Hinana0325/PocketVM/releases/latest"

    data class CheckResult(
        val latestTag: String? = null,
        val notify: Boolean = false,
        val etag: String? = null,
        val message: String? = null,
    )

    /** 从响应头里取 ETag（大小写不敏感；测试可注入）。 */
    fun parseEtag(headers: Map<String, List<String>>): String? =
        headers.entries.firstOrNull { it.key.equals("etag", ignoreCase = true) }
            ?.value?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 纯决策：给定 HTTP 状态码 / Location / 当前版本，产出 UI 结果。
     * 3xx 必须指向本仓库的 tag 页面（[UpdateCheck.parseLatestTag] 已校验来源）。
     */
    fun interpret(
        status: Int,
        location: String?,
        currentVersion: String,
        etag: String?,
    ): CheckResult {
        if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
            return CheckResult(etag = etag, message = "已是最新版本")
        }
        if (status in 300..399) {
            val tag = UpdateCheck.parseLatestTag(location)
                ?: return CheckResult(etag = etag, message = "更新地址不合法，已拒绝")
            val newer = UpdateCheck.shouldNotify(status, tag, currentVersion)
            return CheckResult(
                latestTag = tag,
                notify = newer,
                etag = etag,
                message = if (newer) "发现新版本 $tag（当前 v$currentVersion）" else "已是最新版本",
            )
        }
        return CheckResult(etag = etag, message = "检查更新失败（HTTP $status）")
    }

    /**
     * 实际发一次检查请求。阻塞调用，UI 侧放在 IO 调度器上。
     * 网络异常/超时以 [CheckResult.message] 返回，不向调用方抛。
     */
    fun fetch(
        currentVersion: String,
        etag: String?,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 10_000,
    ): CheckResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(LATEST_URL).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "PocketVM-Android")
                if (!etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
            }
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            val nextEtag = parseEtag(connection.headerFields.filterKeys { it != null })
            interpret(status, location, currentVersion, nextEtag ?: etag)
        } catch (t: Throwable) {
            CheckResult(etag = etag, message = "检查更新失败：${t.javaClass.simpleName}")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}