package dev.pocketvm.runtime.avf

/**
 * AVF 回调的整数码翻译成中文死因（纯逻辑，可单测）。
 *
 * 常量取自 AOSP VirtualMachineCallback 的 STOP_REASON_* / ERROR_*。
 */
object AvfExitReason {

    /** 对应 VirtualMachineCallback.onStopped/onDied 的 reason。 */
    fun stopLabel(reason: Int): String = when (reason) {
        -1 -> "虚拟化服务已退出"
        0 -> "AVF 基础设施错误"
        1 -> "被系统终止"
        2 -> "未知原因"
        3 -> "客户机关机"
        4 -> "启动失败"
        5 -> "客户机重启"
        6 -> "客户机崩溃"
        7, 8, 9, 10 -> "pVM 固件/引导程序校验失败"
        11 -> "Microdroid 无法连接虚拟化服务"
        12, 13, 14, 15 -> "Microdroid payload 校验/配置失败"
        16 -> "挂断"
        else -> "停止原因码 $reason"
    }

    /** 对应 VirtualMachineCallback.onError 的 errorCode。 */
    fun errorLabel(code: Int): String = when (code) {
        0 -> "未知错误"
        1 -> "payload 校验失败"
        2 -> "payload 已变化"
        3 -> "payload 配置非法"
        else -> "错误码 $code"
    }

    /** 映射成进程式退出码：用户停止/客户机关机算 0，其余非 0。 */
    fun exitCode(reason: Int, stopRequested: Boolean): Int = when {
        stopRequested -> 0
        reason == 3 || reason == 16 -> 0
        else -> 1
    }

    /** 给 UI 的上屏文案；用户主动停止返回 null（状态本身就写「已由用户停止」）。 */
    fun hint(reason: Int, stopRequested: Boolean): String? = when {
        stopRequested -> null
        reason == 3 -> "客户机已正常关机"
        reason == 5 -> "客户机在启动/运行中重启（${stopLabel(reason)}）；若反复出现，可能是 CPU 拓扑或内核命令行不兼容"
        reason == 4 -> "AVF 启动失败：${stopLabel(reason)}"
        else -> stopLabel(reason)
    }
}