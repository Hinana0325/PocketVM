package dev.pocketvm.runtime

import java.net.SocketTimeoutException

/**
 * 串口读循环的异常判读（纯逻辑，可单测）。
 *
 * LocalSocket 的读超时（EAGAIN）抛的是 `IOException("Try again")` 而不是
 * [SocketTimeoutException]。2026-12-24 真机实测（`run-e3f7fe64`）：Windows 阶段
 * 客户机不往串口写，`soTimeout=1500` 每 1.5 秒抛一次，被旧代码当成「连续读失败」
 * 数到 200 次 → 启动 5 分钟整串口 watcher 自己退了（`serial.closed bytes=237`，
 * 22:15:00 之后串口日志断流、也不再有任何救援）。
 *
 * 读超时只说明客户机这段时间没说话，不是故障：不计失败、不退出循环。
 * 真正的坏 socket（EBADF / EPIPE 等）仍按原来的连续失败上限（200 次）退出。
 */
object SerialReadErrors {

    /** 这次读异常是不是「暂时没数据」（读超时），而不是 socket 坏了。 */
    fun isIdleTimeout(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur is SocketTimeoutException) return true
            if (cur.message.equals("Try again", ignoreCase = true)) return true
            cur = cur.cause
            depth++
        }
        return false
    }
}