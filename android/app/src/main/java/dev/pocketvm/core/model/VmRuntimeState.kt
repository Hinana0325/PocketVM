package dev.pocketvm.core.model

/** Lifecycle of the single active VM session. */
sealed interface VmRuntimeState {

    data object Idle : VmRuntimeState

    /**
     * [vmId] is part of every transient state: without it the list screen would
     * show "准备中" on *every* VM card just because one of them is starting.
     * [step] is user-visible progress text, e.g. "创建虚拟磁盘".
     */
    data class Preparing(val vmId: String, val step: String) : VmRuntimeState

    data class Running(
        val vmId: String,
        val pid: Int,
        val startedAtEpochMs: Long,
        val vncPort: Int,
        val logPath: String,
        /**
         * Progress inferred from the guest's serial console. Defaults to the
         * first stage so a launch that never prints anything is reported as
         * "固件启动中" rather than as nothing at all.
         */
        val stage: BootStage = BootStage.FIRMWARE,
        /**
         * 固件自己说「没东西可引导」时的结论，来自串口尾部的终态句
         * （[dev.pocketvm.runtime.BootDiagnosis]）。为 null 表示固件还在加载，
         * UI 不该把「还在跑」说成「起不来」。
         */
        val bootHint: BootHint? = null,
    ) : VmRuntimeState

    data class Stopping(val vmId: String) : VmRuntimeState

    data class Exited(
        val vmId: String,
        val exitCode: Int,
        val hint: String? = null,
        val logPath: String? = null,
    ) : VmRuntimeState

    data class Failed(
        val vmId: String?,
        val reason: String,
        val hint: String? = null,
    ) : VmRuntimeState
}
