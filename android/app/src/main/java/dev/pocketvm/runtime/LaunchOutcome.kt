package dev.pocketvm.runtime

import dev.pocketvm.core.config.ValidationReport
import dev.pocketvm.core.model.CdTransport
import dev.pocketvm.core.model.LaunchProfile

/** 启动结果；UI 与 VmSessionHost 只依赖这个契约，不依赖 QEMU 内部细节。 */
sealed interface LaunchOutcome {
    /**
     * [profile] is the one that actually worked; [failed] lists earlier attempts
     * in the fallback ladder, so the UI can say "标准模式失败，已用兼容模式启动".
     */
    data class Started(
        val profile: LaunchProfile = LaunchProfile.STANDARD,
        val failed: List<String> = emptyList(),
        /** Port actually used; differs from the config when the preferred one was busy. */
        val vncPort: Int = 5900,
        /** Final CD bus used after any AUTO downgrade, so the caller can persist it. */
        val cdTransport: CdTransport = CdTransport.AUTO,
        /**
         * True when the winning attempt was not the first ladder rung — i.e. the
         * acceleration profile actually changed. Without this the notice cannot
         * tell "fell back to 兼容" from "same profile, only the CD bus moved",
         * and the latter rendered as the nonsensical "标准 → 标准".
         */
        val profileChanged: Boolean = false,
    ) : LaunchOutcome

    data class Rejected(val report: ValidationReport) : LaunchOutcome

    data class Failed(
        val message: String,
        val hint: String? = null,
        val cdTransport: CdTransport = CdTransport.AUTO,
    ) : LaunchOutcome
}
