package dev.pocketvm.runtime

/**
 * 更新检查形态（借思想不借代码，见 docs/idroid-learnings.md 第 10 条）。
 *
 * 不用 GitHub API（共享 IP 60 次/小时限流）：走 releases/latest 重定向
 * 解析版本号 + ETag 条件请求；重定向来源做 URI 校验，只认 github.com
 * 本仓库路径，防中间人把更新指向别处。纯逻辑，网络层调用方负责。
 */
object UpdateCheck {

    private const val REPO_PATH = "/Hinana0325/PocketVM/releases/tag/"

    /** 从 releases/latest 的 Location 头解析 tag，如 v0.11.4。非法返回 null。 */
    fun parseLatestTag(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val uri = runCatching { java.net.URI(location.trim()) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "github.com") return null
        if (!uri.path.startsWith(REPO_PATH)) return null
        val tag = uri.path.removePrefix(REPO_PATH).trim('/')
        return tag.takeIf { it.matches(Regex("v\\d+\\.\\d+\\.\\d+")) }
    }

    /** 版本比较：latest 是否比 current 新（形如 0.11.4 / v0.11.4）。 */
    fun isNewer(latestTag: String, currentVersion: String): Boolean {
        fun parts(v: String): List<Int>? {
            val clean = v.trim().removePrefix("v").substringBefore("-")
            val nums = clean.split(".").map { it.toIntOrNull() ?: return null }
            return if (nums.size == 3) nums else null
        }
        val latest = parts(latestTag) ?: return false
        val current = parts(currentVersion) ?: return false
        for (i in 0..2) {
            if (latest[i] != current[i]) return latest[i] > current[i]
        }
        return false
    }

    /** 按固定命名推导 APK 下载地址（debug/perf 双包命名已固定）。 */
    fun apkUrl(tag: String, perf: Boolean): String? {
        if (!tag.matches(Regex("v\\d+\\.\\d+\\.\\d+"))) return null
        val name = if (perf) "app-perf.apk" else "app-debug.apk"
        return "https://github.com/Hinana0325/PocketVM/releases/download/$tag/$name"
    }

    /** ETag 条件请求决策：304 表示无变化，不重复提示。 */
    fun shouldNotify(httpStatus: Int, latestTag: String?, currentVersion: String): Boolean {
        if (httpStatus == 304 || latestTag == null) return false
        return isNewer(latestTag, currentVersion)
    }
}
