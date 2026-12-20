package dev.pocketvm.runtime

/**
 * 进程监督的身份与代际纪律（借思想不借代码，见 docs/idroid-learnings.md）。
 *
 * - 每次启动发一个单调递增的 generation；迟到回调（旧 boot 的 watcher、
 *   旧连接的断开通知）落状态前必须验代际，旧代际直接丢弃。
 * - 「全部停止」是终端状态：进入后迟到的自启请求被拒，直到用户显式
 *   再次启动（[beginExplicitStart]）才解除。单机停止不进终端状态。
 * - 端点认领先验握手身份（QMP greeting / RFB banner），不认「端口有人
 *   应答」——别的程序占着端口时误认会把别人的进程当自家 VM。
 */
class SessionGeneration {

    private var generation = 0L
    private var terminalStop = false

    /** 显式启动：解除全部停止终端状态，发放新代际。 */
    @Synchronized
    fun beginExplicitStart(): Long {
        terminalStop = false
        return ++generation
    }

    /** 自启/恢复类启动：全部停止后拒绝，返回 null。 */
    @Synchronized
    fun beginAutoStart(): Long? = if (terminalStop) null else ++generation

    @Synchronized
    fun current(): Long = generation

    /** 回调是否仍属于当前代际；旧代际回调不许写新 boot 的状态。 */
    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation && token != 0L

    /** 全部停止：终端化，并让一切在途回调代际失效。重复调用幂等。 */
    @Synchronized
    fun stopAll() {
        terminalStop = true
        generation++
    }

    @Synchronized
    fun isTerminalStopped(): Boolean = terminalStop
}

/** 端点握手身份校验（纯函数，可单测）。 */
object EndpointIdentity {

    /** QMP greeting 必须是带 "QMP" 键的 JSON 行，别的服务应答不认领。 */
    fun isQmpGreeting(line: String?): Boolean {
        if (line.isNullOrBlank() || line.length > 8192) return false
        val trimmed = line.trim()
        return trimmed.startsWith("{") && trimmed.contains("\"QMP\"")
    }

    /** RFB banner 形如 "RFB 003.008\n"，只认这个前缀形态。 */
    fun isRfbBanner(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val head = String(bytes, 0, 12, Charsets.US_ASCII)
        return head.startsWith("RFB ") && head[11] == '\n' &&
            head.substring(4, 7).all { it.isDigit() } &&
            head[7] == '.' && head.substring(8, 11).all { it.isDigit() }
    }
}
