package dev.pocketvm.runtime

/**
 * 多机同跑的启动内存预留（宿主准入）。
 *
 * 预算检查与写入必须在同一把锁里完成。只用 `isRunning` 判断不够：
 * 第二台刚点启动时 QEMU 还没完成 QMP 握手，状态仍是 Preparing，两台
 * 都会看到「当前没人占内存」而同时通过。这里统计的是「已预留」。
 */
internal class MemoryReservation(
    private val deviceMemoryMb: () -> Long,
) {

    private val reserved = mutableMapOf<String, Int>()

    /** @return null 表示预留成功；否则是可展示给用户的拒绝原因。 */
    @Synchronized
    fun reserve(vmId: String, requestedMemoryMb: Int): String? {
        if (reserved.containsKey(vmId)) {
            return "这台虚拟机已经在运行。"
        }
        val reason = SessionBudget.blockReason(
            deviceMemoryMb = deviceMemoryMb(),
            runningMemoryMb = reservedMb(),
            requestedMemoryMb = requestedMemoryMb,
        )
        if (reason == null) reserved[vmId] = requestedMemoryMb
        return reason
    }

    @Synchronized
    fun release(vmId: String) {
        reserved.remove(vmId)
    }

    @Synchronized
    fun reservedMb(): Long = reserved.values.sum().toLong()
}
