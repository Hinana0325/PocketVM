package dev.pocketvm.runtime

/**
 * VNC 端口选择（纯函数）。
 *
 * 多机同跑时两台 VM 可能配置了同一个端口，谁先启动谁占住；后启动的必须
 * 自动换一个，否则 QEMU 会在启动前就退出，用户看到的只是「启动失败」。
 *
 * 顺序与 [dev.pocketvm.runtime.VmSession] 原来的实现一致：
 * 先试首选端口，再从首选 +1 向上扫到 5999，最后回到 5900 回绕。
 * [isFree] 由调用方注入（真机上用 ServerSocket 探测，测试里用固定集合）。
 */
object VncPortAllocator {

    val DEFAULT_RANGE = 5900..5999

    fun pick(
        preferred: Int,
        isFree: (Int) -> Boolean,
        range: IntRange = DEFAULT_RANGE,
    ): Int {
        if (isFree(preferred)) return preferred
        for (port in preferred + 1..range.last) {
            if (isFree(port)) return port
        }
        for (port in range.first until preferred) {
            if (isFree(port)) return port
        }
        // 全部被占用时保持原值：让启动失败的错误信息指向用户配置的端口，
        // 而不是一个同样被占用的随机端口。
        return preferred
    }
}
